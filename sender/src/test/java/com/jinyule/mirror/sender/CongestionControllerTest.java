package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Protocol;

import org.junit.Test;

import java.util.ArrayDeque;

public class CongestionControllerTest {

    /** 记录拥塞控制发出的动作。 */
    static final class Recorder implements CongestionController.Actions {
        int bitrate = -1;
        int keyRequests;
        final java.util.List<Integer> history = new java.util.ArrayList<>();

        @Override
        public void setVideoBitrate(int bps) {
            bitrate = bps;
            history.add(bps);
        }

        @Override
        public void requestKeyFrame() {
            keyRequests++;
        }

        @Override
        public void onEvent(String msg) {
            System.out.println(msg);
        }
    }

    /**
     * 简单链路模拟：发送端按当前码率每 16.67ms 出一帧（每 2s 一个 8 倍大小的关键帧），
     * 链路以 capacityBps 速率把字节交给接收端，单程 5ms；接收端每 100ms 回报一次 bytes。
     */
    static final class Sim {
        final Recorder rec = new Recorder();
        final CongestionController cc;
        double capacityBps;
        long nowUs = 1_000_000;
        long sent;
        double delivered;
        /** 已经走完单程时延、可以被交付的累计字节。 */
        long eligible;
        /** {时刻, 累计已发送字节}，用于实现单程时延。 */
        final ArrayDeque<long[]> sentHistory = new ArrayDeque<>();
        long nextFrameUs = nowUs;
        long nextReportUs = nowUs + 100_000;
        int frameIndex;
        int sentFrames;
        int droppedFrames;
        boolean reportsEnabled = true;
        boolean staticFrames;
        long maxDelayMsSeen;

        Sim(String mode, double capacityBps) {
            this.capacityBps = capacityBps;
            cc = new CongestionController(rec, mode, 20_000_000, false, 0, nowUs);
            cc.onRttSample(10_000);
        }

        void run(long durationMs) {
            long end = nowUs + durationMs * 1000;
            while (nowUs < end) {
                nowUs += 1000;
                // 链路搬运：只能交付 5ms 前已经发出的字节
                while (!sentHistory.isEmpty() && sentHistory.peekFirst()[0] <= nowUs - 5_000) {
                    eligible = sentHistory.pollFirst()[1];
                }
                delivered = Math.min(eligible, delivered + capacityBps / 8 / 1000);
                if (nowUs >= nextFrameUs) {
                    nextFrameUs += 16_667;
                    boolean key = frameIndex % 120 == 0;
                    frameIndex++;
                    int size = staticFrames ? 200 : (int) (cc.bitrate() / 8 / 60) * (key ? 8 : 1);
                    if (cc.shouldSendVideo(key, false, nowUs, nowUs)) {
                        cc.onSent(size + Protocol.HEADER_SIZE, nowUs);
                        sent += size + Protocol.HEADER_SIZE;
                        sentHistory.addLast(new long[] {nowUs, sent});
                        sentFrames++;
                    } else {
                        droppedFrames++;
                    }
                }
                if (reportsEnabled && nowUs >= nextReportUs) {
                    nextReportUs += 100_000;
                    // 报告在 5ms 后到达
                    cc.onReport((long) delivered, nowUs + 5_000);
                    maxDelayMsSeen = Math.max(maxDelayMsSeen, cc.netDelayMs());
                }
                cc.tick(nowUs);
            }
        }
    }

    @Test
    public void lowLatencyNoCongestionKeepsBitrate() {
        Sim s = new Sim(Protocol.MODE_LOW_LATENCY, 40_000_000);
        s.run(5000);
        assertFalse(s.cc.isCongested());
        assertEquals(CongestionController.LOW_LATENCY_DEFAULT_BPS, s.cc.bitrate());
        // 只丢掉第一个关键帧之前的帧（开始时等关键帧），之后不丢
        assertEquals(0, s.droppedFrames);
        assertTrue(s.maxDelayMsSeen < 60);
    }

    @Test
    public void lowLatencySlowLinkDropsAndBoundsDelay() {
        Sim s = new Sim(Protocol.MODE_LOW_LATENCY, 3_000_000);
        s.run(10_000);
        // 码率被压到链路容量以下
        assertTrue("码率应下调: " + s.cc.bitrate(), s.cc.bitrate() < 3_000_000);
        assertTrue(s.droppedFrames > 0);
        // 后 5 秒积压时延有界
        s.maxDelayMsSeen = 0;
        s.run(5000);
        assertTrue("积压时延应有界: " + s.maxDelayMsSeen, s.maxDelayMsSeen < 400);

        // 解除限速后恢复：不再拥塞，码率逐步回升
        s.capacityBps = 40_000_000;
        int before = s.cc.bitrate();
        s.run(10_000);
        assertFalse(s.cc.isCongested());
        assertTrue("码率应回升: " + before + " → " + s.cc.bitrate(), s.cc.bitrate() > before);
        assertTrue(s.rec.keyRequests > 0);
    }

    @Test
    public void lowLatencyReportGapIsCongestion() {
        Sim s = new Sim(Protocol.MODE_LOW_LATENCY, 40_000_000);
        s.run(2000);
        s.reportsEnabled = false;
        s.run(700);
        assertTrue(s.cc.isCongested());
        int dropped = s.droppedFrames;
        s.run(200);
        assertTrue(s.droppedFrames > dropped);
        s.reportsEnabled = true;
        s.nextReportUs = s.nowUs;
        s.run(500);
        assertFalse(s.cc.isCongested());
    }

    @Test
    public void qualityPrefersBitrateReduction() {
        Sim s = new Sim(Protocol.MODE_QUALITY, 9_000_000);
        s.run(15_000);
        // 12Mbps 跑在 9Mbps 链路上：应该靠降码率解决，不该进入停发状态太多
        assertTrue("码率应下调: " + s.cc.bitrate(), s.cc.bitrate() < 9_000_000);
        s.droppedFrames = 0;
        s.maxDelayMsSeen = 0;
        s.run(10_000);
        assertEquals(0, s.droppedFrames);
        assertTrue(s.maxDelayMsSeen < 1000);
    }

    @Test
    public void jitterOnUnsaturatedLinkOnlyMildDecrease() {
        Recorder r = new Recorder();
        CongestionController cc = new CongestionController(r, Protocol.MODE_LOW_LATENCY, 0, true, 0, 0);
        long t = 0;
        long sent = 0;
        // 2Mbps 的实际流量，链路很快，每 100ms 报告全部收到
        for (int i = 0; i < 20; i++) {
            t += 100_000;
            cc.onSent(25_000, t - 50_000);
            sent += 25_000;
            cc.onReport(sent, t);
        }
        // 一次 300ms 的 Wi-Fi 抖动
        cc.onSent(25_000, t + 10_000);
        t += 310_000;
        cc.onReport(sent, t);
        assertTrue(cc.isCongested());
        assertTrue("不该被压到最低: " + cc.bitrate(), cc.bitrate() >= CongestionController.LOW_LATENCY_DEFAULT_BPS * 0.7 - 1);
    }

    @Test
    public void inflatedRttSamplesDoNotWidenThreshold() {
        Sim s = new Sim(Protocol.MODE_LOW_LATENCY, 40_000_000);
        s.run(2000);
        // 拥塞时 PING 排在积压后面，测出的 RTT 很大；阈值应仍按最小 RTT 算
        s.cc.onRttSample(600_000);
        s.capacityBps = 3_000_000;
        s.run(1500);
        assertTrue("应在 1.5 秒内进入拥塞处理", s.droppedFrames > 0);
        assertTrue(s.cc.bitrate() < CongestionController.LOW_LATENCY_DEFAULT_BPS);
    }

    @Test
    public void keyFrameBurstOnIdleLinkDoesNotCollapseBitrate() {
        // 链路 4Mbps，但画面静止只发很少的数据；一个大关键帧造成短暂积压
        Recorder r = new Recorder();
        CongestionController cc = new CongestionController(r, Protocol.MODE_LOW_LATENCY, 0, true, 0, 0);
        long t = 0;
        long sent = 0;
        for (int i = 0; i < 20; i++) {
            t += 100_000;
            cc.onSent(2_000, t - 50_000);
            sent += 2_000;
            cc.onReport(sent, t);
        }
        cc.onSent(80_000, t + 10_000);
        sent += 80_000;
        t += 100_000;
        cc.onReport(sent - 30_000, t); // 关键帧还剩 30KB 没送到（约 60ms）
        t += 100_000;
        cc.onReport(sent - 10_000, t);
        assertTrue("一次关键帧突发不该把码率压到最低: " + cc.bitrate(), cc.bitrate() > 4_000_000);
    }

    @Test
    public void noIncreaseWhenApplicationLimited() {
        Sim s = new Sim(Protocol.MODE_LOW_LATENCY, 3_000_000);
        s.run(5000);
        int low = s.cc.bitrate();
        assertTrue(low < 3_000_000);
        // 解除限速，但画面静止：每帧只有 200 字节，远用不满码率
        s.capacityBps = 40_000_000;
        s.staticFrames = true;
        s.run(20_000);
        assertEquals("应用受限时不应上调码率", low, s.cc.bitrate());
        s.staticFrames = false;
        s.run(10_000);
        assertTrue("画面动起来后应回升", s.cc.bitrate() > low);
    }

    @Test
    public void waitsForKeyFrameAfterDrop() {
        Recorder r = new Recorder();
        CongestionController cc = new CongestionController(r, Protocol.MODE_LOW_LATENCY, 0, false, 0, 0);
        long t = 1_000_000;
        assertFalse("开始时要等关键帧", cc.shouldSendVideo(false, false, t, t));
        assertTrue(cc.shouldSendVideo(true, false, t, t));
        assertTrue(cc.shouldSendVideo(false, false, t, t));
        cc.onLocalVideoDrop();
        assertFalse(cc.shouldSendVideo(false, false, t, t));
        assertTrue("CODEC_CONFIG 永远发送", cc.shouldSendVideo(false, true, t, t));
        assertTrue(cc.shouldSendVideo(true, false, t, t));
        // 本地队列排队过久的帧丢弃并请求关键帧
        int req = r.keyRequests;
        assertFalse(cc.shouldSendVideo(false, false, t, t + 200_000));
        assertEquals(req + 1, r.keyRequests);
    }

    @Test
    public void modeSwitchChangesTargetBitrate() {
        Recorder r = new Recorder();
        CongestionController cc = new CongestionController(r, Protocol.MODE_LOW_LATENCY, 0, true, 0, 0);
        assertEquals(CongestionController.LOW_LATENCY_DEFAULT_BPS, cc.bitrate());
        cc.setMode(Protocol.MODE_QUALITY, 0);
        assertEquals(CongestionController.QUALITY_DEFAULT_BPS, cc.bitrate());
        assertEquals(CongestionController.QUALITY_DEFAULT_BPS, r.bitrate);
        // maxBitrate 限制总码率（扣掉音频）
        CongestionController capped = new CongestionController(r, Protocol.MODE_QUALITY, 6_000_000, true, 0, 0);
        assertEquals(6_000_000 - CongestionController.AUDIO_BPS, capped.bitrate());
    }

    @Test
    public void defaultBitrateScalesWithFpsAndSize() {
        // 基准 1080 框 @30fps 不变
        assertEquals(8_000_000, CongestionController.defaultVideoBps(true, 30, 1920, 1080));
        assertEquals(12_000_000, CongestionController.defaultVideoBps(false, 30, 1920, 1080));
        assertEquals(12_000_000, CongestionController.defaultVideoBps(true, 60, 1920, 1080));
        assertEquals(18_000_000, CongestionController.defaultVideoBps(false, 60, 1920, 1080));
        assertEquals(7_500_000, CongestionController.defaultVideoBps(true, 60, 1280, 720));
        assertEquals(11_000_000, CongestionController.defaultVideoBps(false, 60, 1280, 720));
        assertEquals(5_000_000, CongestionController.defaultVideoBps(true, 30, 1280, 720));
        Recorder r = new Recorder();
        CongestionController cc = new CongestionController(r, Protocol.MODE_LOW_LATENCY, 20_000_000,
                12_000_000, 18_000_000, true, 0, 0);
        assertEquals(12_000_000, cc.bitrate());
        cc.setMode(Protocol.MODE_QUALITY, 0);
        assertEquals(18_000_000, cc.bitrate());
        // 18M + 音频超过 maxBitrate=19M 时按总码率上限截断
        CongestionController capped = new CongestionController(r, Protocol.MODE_QUALITY, 19_000_000,
                12_000_000, 18_000_000, true, 0, 0);
        assertEquals(19_000_000 - CongestionController.AUDIO_BPS, capped.bitrate());
    }

    @Test
    public void audioDroppedOnlyWhenBacklogOverOneSecond() {
        Recorder r = new Recorder();
        CongestionController cc = new CongestionController(r, Protocol.MODE_LOW_LATENCY, 0, true, 0, 0);
        assertTrue(cc.shouldSendAudio(0, 500_000));
        assertFalse(cc.shouldSendAudio(0, 1_200_000));
    }

    /** A28 c / A20.4 硬约束 3：中途打开声音时给音频预留码率，超过新上限的码率立即降下来。 */
    @Test
    public void setAudioOnReservesAudioBitrate() {
        Recorder r = new Recorder();
        // 总上限 10Mbps，low_latency 默认 12Mbps → 无声音时视频上限 10Mbps
        CongestionController cc = new CongestionController(r, Protocol.MODE_LOW_LATENCY, 10_000_000, 12_000_000,
                16_000_000, false, 0, 0);
        assertEquals(10_000_000, cc.bitrate());
        cc.setAudioOn(true);
        assertTrue(cc.audioOn());
        assertEquals(10_000_000 - CongestionController.AUDIO_BPS, cc.bitrate());
        assertEquals(10_000_000 - CongestionController.AUDIO_BPS, r.bitrate);
        int calls = r.history.size();
        cc.setAudioOn(true);
        assertEquals("重复设置不再下发", calls, r.history.size());
        cc.setAudioOn(false);
        assertEquals("关掉声音不主动上调", 10_000_000 - CongestionController.AUDIO_BPS, cc.bitrate());
        assertEquals(10_000_000, cc.modeMaxBps());
    }

    // ---------------- 换清晰度（第 53 节「改用 720p」、画面设置） ----------------

    private static final int LL_720 = CongestionController.defaultVideoBps(true, 30, 1280, 720);
    private static final int Q_720 = CongestionController.defaultVideoBps(false, 30, 1280, 720);

    /** 网络真慢、已经稳定下来（没在拥塞、积压不大）时换 720p：码率不往上跳，也不因此卡一下。 */
    @Test
    public void switchingTo720OnASlowLinkDoesNotRaiseBitrate() {
        for (double capacity : new double[] {2_000_000, 3_500_000, 5_000_000}) {
            Sim s = new Sim(Protocol.MODE_QUALITY, 40_000_000);
            s.run(10_000);
            s.capacityBps = capacity;
            s.run(20_000);
            int before = s.cc.bitrate();
            assertFalse(s.cc.isCongested());
            assertTrue("前提：码率早就低于 720p 的上限 " + before, before < Q_720);
            s.cc.setCaps(20_000_000, LL_720, Q_720, s.nowUs);
            assertEquals(before, s.cc.bitrate());
            s.maxDelayMsSeen = 0;
            s.droppedFrames = 0;
            s.run(8_000);
            assertEquals(0, s.droppedFrames);
            assertTrue("链路 " + capacity + " 最大积压 " + s.maxDelayMsSeen, s.maxDelayMsSeen < 400);
        }
    }

    /** 好网络上从 1080p 顶格换 720p：直接到 720p 的上限。 */
    @Test
    public void switchingTo720OnAGoodLinkGoesStraightToItsMax() {
        for (String mode : new String[] {Protocol.MODE_QUALITY, Protocol.MODE_LOW_LATENCY}) {
            Sim s = new Sim(mode, 40_000_000);
            s.run(5_000);
            s.cc.setCaps(20_000_000, LL_720, Q_720, s.nowUs);
            assertEquals(Protocol.MODE_QUALITY.equals(mode) ? Q_720 : LL_720, s.cc.bitrate());
        }
    }

    /** 720p 换回 1080p：和原来一样，不拥塞就直接到 1080p 的上限。 */
    @Test
    public void switchingBackTo1080StillJumpsToTheMax() {
        Sim s = new Sim(Protocol.MODE_QUALITY, 40_000_000);
        s.run(5_000);
        s.cc.setCaps(20_000_000, LL_720, Q_720, s.nowUs);
        s.run(5_000);
        s.cc.setCaps(20_000_000, CongestionController.LOW_LATENCY_DEFAULT_BPS, CongestionController.QUALITY_DEFAULT_BPS,
                s.nowUs);
        assertEquals(CongestionController.QUALITY_DEFAULT_BPS, s.cc.bitrate());
    }

    private static void to720(Sim s) {
        s.cc.setCaps(20_000_000, LL_720, Q_720, s.nowUs);
    }

    private static void to1080(Sim s) {
        s.cc.setCaps(20_000_000, CongestionController.LOW_LATENCY_DEFAULT_BPS, CongestionController.QUALITY_DEFAULT_BPS,
                s.nowUs);
    }

    /** 网络慢、码率被压到旧上限以下：换回 1080p、上限没变又设一次、0.3 秒后又换 720p，码率都不往上跳，也不卡。 */
    @Test
    public void raisingOrRepeatingTheCapOnASlowLinkDoesNotRaiseBitrate() {
        for (String mode : new String[] {Protocol.MODE_QUALITY, Protocol.MODE_LOW_LATENCY}) {
            for (double capacity : new double[] {2_000_000, 3_500_000, 5_000_000}) {
                String at = mode + " 链路 " + capacity;
                Sim s = new Sim(mode, 40_000_000);
                s.run(10_000);
                s.capacityBps = capacity;
                s.run(20_000);
                to720(s);
                s.run(3_000);
                int before = s.cc.bitrate();
                assertFalse(at, s.cc.isCongested());
                assertTrue(at + "，前提：低于 720p 的上限 " + before,
                        before < (Protocol.MODE_QUALITY.equals(mode) ? Q_720 : LL_720));
                s.maxDelayMsSeen = 0;
                s.droppedFrames = 0;
                to720(s);
                assertEquals(at + "，上限没变", before, s.cc.bitrate());
                to1080(s);
                assertEquals(at + "，换回 1080p", before, s.cc.bitrate());
                s.run(300);
                to720(s);
                assertEquals(at + "，又换 720p", before, s.cc.bitrate());
                to1080(s);
                s.run(3_000);
                assertEquals(at, 0, s.droppedFrames);
                assertTrue(at + " 最大积压 " + s.maxDelayMsSeen, s.maxDelayMsSeen < 400);
            }
        }
    }

    /** 好网络上来回换：每次都直接到那个清晰度的上限，不积压、不丢帧。 */
    @Test
    public void togglingOnAGoodLinkAlwaysGoesStraightToTheMax() {
        for (String mode : new String[] {Protocol.MODE_QUALITY, Protocol.MODE_LOW_LATENCY}) {
            boolean q = Protocol.MODE_QUALITY.equals(mode);
            Sim s = new Sim(mode, 40_000_000);
            s.run(5_000);
            s.maxDelayMsSeen = 0;
            for (int i = 0; i < 3; i++) {
                to720(s);
                assertEquals(q ? Q_720 : LL_720, s.cc.bitrate());
                s.run(i * 1_000);
                to1080(s);
                assertEquals(q ? CongestionController.QUALITY_DEFAULT_BPS : CongestionController.LOW_LATENCY_DEFAULT_BPS,
                        s.cc.bitrate());
                s.run(i * 1_000);
            }
            assertEquals(0, s.droppedFrames);
            assertTrue(mode + " 最大积压 " + s.maxDelayMsSeen, s.maxDelayMsSeen < 60);
        }
    }

    /** 网络慢过一阵、刚好了就换回 1080p：码率当时不动，之后照样快速回升，不变成慢慢试探。 */
    @Test
    public void fastRecoverySurvivesSwitchingBackTo1080() {
        Sim s = new Sim(Protocol.MODE_QUALITY, 40_000_000);
        to720(s);
        s.run(10_000);
        s.capacityBps = 3_000_000;
        s.run(4_000);
        s.capacityBps = 40_000_000;
        s.run(1_000);
        int low = s.cc.bitrate();
        assertTrue("前提：压下来了 " + low, low < Q_720 / 2);
        to1080(s);
        assertEquals(low, s.cc.bitrate());
        s.run(15_000);
        assertTrue("15 秒内回到压低之前的八成 " + s.rec.history, s.cc.bitrate() >= Q_720 * 0.8);
    }

    /** 网络慢过一阵、刚好了就换 720p：照样按快速回升走，不因为换了清晰度变成慢慢试探。 */
    @Test
    public void fastRecoverySurvivesSwitchingTo720() {
        Sim kept = new Sim(Protocol.MODE_QUALITY, 40_000_000);
        kept.run(10_000);
        kept.capacityBps = 5_000_000;
        kept.run(4_000);
        kept.capacityBps = 40_000_000;
        kept.run(1_000);
        int low = kept.cc.bitrate();
        assertTrue("前提：压下来了 " + low, low < Q_720);
        kept.cc.setCaps(20_000_000, LL_720, Q_720, kept.nowUs);
        assertEquals(low, kept.cc.bitrate());
        kept.run(20_000);
        assertEquals("20 秒内回到 720p 的上限 " + kept.rec.history, Q_720, kept.cc.bitrate());
    }
}
