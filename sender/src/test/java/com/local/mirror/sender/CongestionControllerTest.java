package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.local.mirror.proto.Protocol;

import org.junit.Test;

import java.util.ArrayDeque;

public class CongestionControllerTest {

    /** 记录拥塞控制发出的动作。 */
    static final class Recorder implements CongestionController.Actions {
        int bitrate = -1;
        int keyRequests;

        @Override
        public void setVideoBitrate(int bps) {
            bitrate = bps;
        }

        @Override
        public void requestKeyFrame() {
            keyRequests++;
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
                    int size = (int) (cc.bitrate() / 8 / 60) * (key ? 8 : 1);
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
    public void audioDroppedOnlyWhenBacklogOverOneSecond() {
        Recorder r = new Recorder();
        CongestionController cc = new CongestionController(r, Protocol.MODE_LOW_LATENCY, 0, true, 0, 0);
        assertTrue(cc.shouldSendAudio(0, 500_000));
        assertFalse(cc.shouldSendAudio(0, 1_200_000));
    }
}
