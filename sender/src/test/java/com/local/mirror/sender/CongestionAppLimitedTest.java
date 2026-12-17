package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.local.mirror.proto.Protocol;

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
        // 静止画面期间 Wi-Fi 持续变差 1.5 秒（积压一直在涨）：可以下调，但链路好了以后要能回到原码率，
        // 不能因为"应用受限不上调"而一直停在低码率，等画面动起来再按 5%/2s 慢慢爬
        Link l = new Link(Protocol.MODE_QUALITY);
        l.run(10_000);
        l.readBps = 1_500_000;
        l.run(1_500);
        int cut = l.cc.bitrate();
        assertTrue("持续积压应该下调: " + l.rec.history, cut < Q_DEFAULT);
        assertTrue("应用受限时不按接收速率估容量: " + l.rec.history, cut >= Q_DEFAULT * 0.5);
        l.readBps = 44_000_000;
        l.run(12_000);
        assertEquals("链路恢复后（仍是静止画面）应回到下调前的码率: " + l.rec.history, Q_DEFAULT, l.cc.bitrate());
    }

    @Test
    public void singleDecreaseIsBounded() {
        // 链路真的跑满（非应用受限）：容量估计可信，单次最多降到一半；降到容量以下后不再降过头
        CongestionControllerTest.Sim s = new CongestionControllerTest.Sim(Protocol.MODE_QUALITY, 3_000_000);
        s.run(15_000);
        int prev = CongestionController.QUALITY_DEFAULT_BPS;
        for (int b : s.rec.history) {
            if (b < prev) assertTrue("单次下调过猛 " + prev + " → " + b + " " + s.rec.history, b >= prev * 0.5 - 1);
            prev = b;
        }
        assertTrue("最终应降到链路容量以下: " + s.cc.bitrate(), s.cc.bitrate() < 3_000_000);
        assertTrue("不应降过头: " + s.rec.history, s.cc.bitrate() >= 1_800_000);
        s.maxDelayMsSeen = 0;
        s.droppedFrames = 0;
        s.run(10_000);
        assertEquals("稳定后不再丢帧", 0, s.droppedFrames);
        assertTrue("稳定后积压有界: " + s.maxDelayMsSeen, s.maxDelayMsSeen < 1000);
    }

    @Test
    public void lowLatencySingleDecreaseBoundedAtHalf() {
        // low_latency 拥塞时视频停发，收敛要快：单次最多降到一半
        CongestionControllerTest.Sim s = new CongestionControllerTest.Sim(Protocol.MODE_LOW_LATENCY, 2_000_000);
        s.run(10_000);
        int prev = CongestionController.LOW_LATENCY_DEFAULT_BPS;
        for (int b : s.rec.history) {
            assertTrue("单次下调过猛 " + prev + " → " + b + " " + s.rec.history, b >= prev * 0.5 - 1);
            prev = b;
        }
        assertTrue("最终应降到链路容量以下: " + s.cc.bitrate(), s.cc.bitrate() < 2_000_000);
    }
}
