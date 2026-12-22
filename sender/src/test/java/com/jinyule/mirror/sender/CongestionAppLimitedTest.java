package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Protocol;

import org.junit.Test;

/**
 * 真机统一验证发现（12-17 19:12:47）：手机停在桌面（静止画面，实发约 2.8Mbps），quality 模式 18Mbps，
 * 一次 296ms 的短暂积压把码率一步砍到 1Mbps（"链路容量估计 229kbps"，实测链路约 44Mbps）。
 */
public class CongestionAppLimitedTest {
    static final int Q_DEFAULT = 18_000_000;
    static final int LL_DEFAULT = 12_000_000;

    /** 直接驱动 CongestionController 的小模拟：每 10ms 发一块，电视每 100ms 报告一次已读字节。 */
    static final class Link {
        final CongestionControllerTest.Recorder rec = new CongestionControllerTest.Recorder();
        final CongestionController cc;
        long t;
        long sent;
        double acked;
        /** 发送速率（bps）：静止画面时只有音频 + 很少的视频。 */
        double sendBps = 2_800_000;
        /** 电视读走的速率上限（bps）。 */
        double readBps = 44_000_000;

        Link(String mode) {
            cc = new CongestionController(rec, mode, 20_000_000 + CongestionController.AUDIO_BPS, LL_DEFAULT,
                    Q_DEFAULT, true, 0, 0);
            cc.onRttSample(8_000);
        }

        void run(long ms) {
            long end = t + ms * 1000;
            while (t < end) {
                t += 10_000;
                int chunk = (int) (sendBps / 8 / 100);
                cc.onSent(chunk, t);
                sent += chunk;
                acked = Math.min(sent, acked + readBps / 8 / 100);
                if (t % 100_000 == 0) cc.onReport((long) acked, t);
                cc.tick(t);
            }
        }

        /** 时断时续地读（Wi-Fi 省电、电视读线程卡顿那类）：每 100ms 在 readA / readB 之间切换。 */
        void runIntermittent(long ms, double readA, double readB) {
            for (long i = 0; i < ms / 100; i++) {
                readBps = i % 2 == 0 ? readA : readB;
                run(100);
            }
        }
    }

    @Test
    public void appLimitedShortStallDoesNotCollapseBitrate() {
        Link l = new Link(Protocol.MODE_QUALITY);
        l.run(10_000);
        assertEquals(Q_DEFAULT, l.cc.bitrate());
        // 电视（或 Wi-Fi 省电）短暂卡住约 300ms：只读走约 240kbps，然后一下子追上
        l.readBps = 240_000;
        l.run(300);
        l.readBps = 44_000_000;
        l.run(300);
        assertTrue("一次 300ms 的短暂积压不该一步砍到底: " + l.rec.history, l.cc.bitrate() >= Q_DEFAULT * 0.7);
    }

    @Test
    public void qualityTransientSpikeDoesNotDecrease() {
        // quality 允许约 1s 在途（DESIGN 第 6 节）：一次 ~300ms 的尖峰（很快消退）不该触发下调
        Link l = new Link(Protocol.MODE_QUALITY);
        l.run(10_000);
        l.readBps = 240_000;
        l.run(300);
        l.readBps = 44_000_000;
        l.run(2_000);
        assertEquals("短暂尖峰不应下调: " + l.rec.history, Q_DEFAULT, l.cc.bitrate());
    }

    @Test
    public void appLimitedCutIsRestoredWithoutMotion() {
        // 静止画面期间 Wi-Fi 时断时续 1.5 秒（积压一直在涨，但对端读得不稳定，不像容量真的降了）：可以下调，
        // 但链路好了以后要能回到原码率，不能因为"应用受限不上调"而一直停在低码率，等画面动起来再按 5%/2s 慢慢爬。
        // （对端稳定接收、积压持续上涨的情况是容量真的降了，按测得的容量下调，见 CongestionCapacityDropTest）
        Link l = new Link(Protocol.MODE_QUALITY);
        l.run(10_000);
        l.runIntermittent(1_500, 0, 3_000_000);
        int cut = l.cc.bitrate();
        assertTrue("持续积压应该下调: " + l.rec.history, cut < Q_DEFAULT);
        assertTrue("应用受限时不按接收速率估容量: " + l.rec.history, cut >= Q_DEFAULT * 0.5);
        l.readBps = 44_000_000;
        l.run(12_000);
        assertEquals("链路恢复后（仍是静止画面）应回到下调前的码率: " + l.rec.history, Q_DEFAULT, l.cc.bitrate());
    }

    @Test
    public void saturatedLinkConvergesWithoutOvershoot() {
        // 链路真的跑满（积压持续上涨、对端稳定接收）：直接按测得的容量下调（不受单次下限约束）；
        // 降到容量以下后不再降过头。这个模拟一开始就以 12M 冲 3M 的链路，第一次判断前积压已超过
        // 1 秒的链路容量，开头的停发免不了；容量骤降过程中的停发见 CongestionCapacityDropTest
        CongestionControllerTest.Sim s = new CongestionControllerTest.Sim(Protocol.MODE_QUALITY, 3_000_000);
        s.run(15_000);
        assertTrue("最终应降到链路容量以下: " + s.cc.bitrate(), s.cc.bitrate() < 3_000_000);
        assertTrue("不应降过头: " + s.rec.history, s.cc.bitrate() >= 1_800_000);
        s.maxDelayMsSeen = 0;
        s.droppedFrames = 0;
        s.run(10_000);
        assertEquals("稳定后不再丢帧", 0, s.droppedFrames);
        assertTrue("稳定后积压有界: " + s.maxDelayMsSeen, s.maxDelayMsSeen < 1000);
    }

    @Test
    public void qualitySingleDecreaseBoundedWhenDeliveryUnsteady() {
        // 对端时断时续地读（平均 3Mbps）：不是"积压持续上涨、稳定接收"，容量估计可能偏低，单次最多降到一半
        Link l = new Link(Protocol.MODE_QUALITY);
        l.sendBps = 20_000_000;
        l.run(2_000);
        l.runIntermittent(6_000, 0, 6_000_000);
        assertBoundedSteps(l, Q_DEFAULT);
        assertTrue("应该下调: " + l.rec.history, l.cc.bitrate() < Q_DEFAULT);
    }

    @Test
    public void lowLatencySingleDecreaseBoundedAtHalf() {
        // low_latency 拥塞时视频停发，收敛要快：单次最多降到一半（对端读得不稳定时）
        Link l = new Link(Protocol.MODE_LOW_LATENCY);
        l.sendBps = 14_000_000;
        l.run(2_000);
        l.runIntermittent(6_000, 0, 4_000_000);
        assertBoundedSteps(l, LL_DEFAULT);
        assertTrue("应该下调: " + l.rec.history, l.cc.bitrate() < LL_DEFAULT / 2);
    }

    private static void assertBoundedSteps(Link l, int start) {
        int prev = start;
        for (int b : l.rec.history) {
            if (b < prev) assertTrue("单次下调过猛 " + prev + " → " + b + " " + l.rec.history, b >= prev * 0.5 - 1);
            prev = b;
        }
    }

    @Test
    public void provisionalClearedWhenTrustedCheckFindsBitrateBelowCapacity() {
        // Fable 复检 C2：应用受限时下调过（记下待恢复码率），之后一次可信判断发现码率已在容量以下（提前返回），
        // 待恢复值要作废：链路已证明扛不住更高码率，不能等平稳后一步回到很久以前的值
        Link l = new Link(Protocol.MODE_QUALITY);
        l.run(10_000);
        l.runIntermittent(1_500, 0, 3_000_000);
        int cut = l.cc.bitrate();
        assertTrue("应用受限期间应下调: " + l.rec.history, cut < Q_DEFAULT);
        l.readBps = 44_000_000;
        l.run(2_000);
        // 画面动起来（突发），链路容量约 20Mbps：积压快速持续上涨，测得容量对应的码率高于当前码率 → 不再降（提前返回）
        l.sendBps = 40_000_000;
        l.readBps = 20_000_000;
        l.run(800);
        assertEquals("码率已在容量以下，不应再降: " + l.rec.history, cut, l.cc.bitrate());
        // 回到静止画面，链路平稳
        l.sendBps = 2_800_000;
        l.readBps = 44_000_000;
        l.run(12_000);
        assertEquals("待恢复值应已作废: " + l.rec.history, cut, l.cc.bitrate());
    }

    @Test
    public void provisionalExpiresAfterTenSeconds() {
        // Fable 复检 C2：待恢复码率有效期 10 秒，过期后不再一步恢复
        Link l = new Link(Protocol.MODE_QUALITY);
        l.run(10_000);
        l.runIntermittent(1_500, 0, 3_000_000);
        int cut = l.cc.bitrate();
        assertTrue("应用受限期间应下调: " + l.rec.history, cut < Q_DEFAULT);
        // 链路一直不够平稳（积压稳定在约 150ms：不涨、不到下调阈值、也不算平稳），持续 11 秒
        l.readBps = 44_000_000;
        l.run(1_000);
        l.readBps = 0;
        l.run(150);
        l.readBps = l.sendBps;
        l.run(11_000);
        assertEquals("这期间不应再调: " + l.rec.history, cut, l.cc.bitrate());
        l.readBps = 44_000_000;
        l.run(8_000);
        assertEquals("待恢复值过期后不应一步恢复: " + l.rec.history, cut, l.cc.bitrate());
    }

    @Test
    public void otherCeilingsStillLastFifteenSeconds() {
        // 第十二轮只缩短"积压持续上涨"估出的天花板；对端时断时续时由"链路全程忙"区间估出的天花板仍压 15 秒
        Link l = new Link(Protocol.MODE_QUALITY);
        l.sendBps = 20_000_000;
        l.run(2_000);
        l.runIntermittent(2_000, 0, 6_000_000);
        l.readBps = 44_000_000;
        l.run(1_000);
        int cut = l.cc.bitrate();
        assertTrue("应该下调: " + l.rec.history, cut < Q_DEFAULT);
        int changes = l.rec.history.size();
        // 最后一次下调在 2 秒内；再过 11 秒仍在 15 秒天花板内（5 秒的话早已到期、平稳 4 秒后就会回升）
        l.run(11_000);
        assertEquals("15 秒天花板内不应回升: " + l.rec.history, cut, l.cc.bitrate());
        assertEquals(changes, l.rec.history.size());
        l.run(10_000);
        assertTrue("天花板到期后应回升: " + l.rec.history, l.cc.bitrate() > cut);
    }

    /** 静止画面时码率只是临时压低（链路没问题）：这时换 720p 按压低之前的码率比，直接到 720p 的上限。 */
    @Test
    public void switchingTo720IgnoresAProvisionalCut() {
        int ll720 = CongestionController.defaultVideoBps(true, 60, 1280, 720);
        int q720 = CongestionController.defaultVideoBps(false, 60, 1280, 720);
        Link l = new Link(Protocol.MODE_QUALITY);
        l.run(10_000);
        l.runIntermittent(1_500, 0, 3_000_000);
        l.readBps = 44_000_000;
        l.run(500);
        // 真机上连着几次短暂停顿会压得更低，这里直接再来一轮
        l.runIntermittent(2_000, 0, 3_000_000);
        l.readBps = 44_000_000;
        l.run(500);
        int cut = l.cc.bitrate();
        assertTrue("前提：临时压到了 720p 上限以下 " + l.rec.history, cut < q720);
        l.cc.setCaps(20_000_000 + CongestionController.AUDIO_BPS, ll720, q720, l.t);
        assertEquals(l.rec.history.toString(), q720, l.cc.bitrate());
    }

    private static final long CAP = 20_000_000 + CongestionController.AUDIO_BPS;
    private static final int LL_720 = CongestionController.defaultVideoBps(true, 60, 1280, 720);
    private static final int Q_720 = CongestionController.defaultVideoBps(false, 60, 1280, 720);

    /** 720p 时画面静止、码率只是临时压低：换回 1080p 照旧直接到 1080p 的上限。 */
    @Test
    public void switchingBackTo1080IgnoresAProvisionalCut() {
        Link l = new Link(Protocol.MODE_QUALITY);
        l.cc.setCaps(CAP, LL_720, Q_720, l.t);
        l.run(10_000);
        l.runIntermittent(1_500, 0, 3_000_000);
        l.readBps = 44_000_000;
        l.run(500);
        assertTrue("前提：临时压低了 " + l.rec.history, l.cc.bitrate() < Q_720);
        l.cc.setCaps(CAP, LL_DEFAULT, Q_DEFAULT, l.t);
        assertEquals(l.rec.history.toString(), Q_DEFAULT, l.cc.bitrate());
    }

    /** 临时压低、积压还没退的那一刻换清晰度（往低、往高都算）：先不往上抬，平稳以后再恢复。 */
    @Test
    public void provisionalCutIsNotUndoneWhileBacklogged() {
        for (boolean up : new boolean[] {false, true}) {
            Link l = new Link(Protocol.MODE_QUALITY);
            if (up) l.cc.setCaps(CAP, LL_720, Q_720, l.t);
            l.run(10_000);
            l.runIntermittent(1_500, 0, 3_000_000);
            l.readBps = 44_000_000;
            l.run(500);
            l.runIntermittent(2_000, 0, 3_000_000);
            int cut = l.cc.bitrate();
            assertTrue("前提：压到了 720p 上限以下 " + l.rec.history, cut < Q_720);
            assertTrue("前提：积压没退 " + l.cc.netDelayMs(), l.cc.netDelayMs() > 200);
            if (up) l.cc.setCaps(CAP, LL_DEFAULT, Q_DEFAULT, l.t);
            else l.cc.setCaps(CAP, LL_720, Q_720, l.t);
            assertEquals("换的那一刻 " + up, cut, l.cc.bitrate());
            l.readBps = 44_000_000;
            l.run(8_000);
            // 往高换时也先回到压低之前的码率，之后有流量了再往上试
            assertEquals("平稳以后 " + up + l.rec.history, Q_720, l.cc.bitrate());
        }
    }
}
