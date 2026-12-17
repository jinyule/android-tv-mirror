package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.local.mirror.proto.Protocol;

import org.junit.Test;

/**
 * Fable 第三次复检 C1：quality 模式下链路容量骤降（44Mbps → 实际发送码率以下）时，第十轮版本要先等 500ms
 * 持续期、再按 0.8 倍一级级降，积压冲过 1 秒，停发视频约 1.3–2 秒。积压持续上涨、对端稳定接收时应立即按
 * 测得的容量下调。
 *
 * <p>模拟沿用检视者的 CcSim（/tmp/mirror-review/exp3）：编码器实际码率 = min(目标, 内容码率)，50fps，
 * 开头和每次请求后发一个 4 倍大小的关键帧；音频每 10ms 一块；电视每 100ms 报告一次已读字节。
 * 链路容量在 5s 时从 44Mbps 降到给定值，持续到 badToMs。
 */
public class CongestionCapacityDropTest {

    static final class Result {
        long maxDelayMs;
        long over1sMs;
        long droppedVideoFrames;
        long frozenMs;
        long congestions;
        long droppedAudio;
        int endBitrate;

        @Override
        public String toString() {
            return "最大积压 " + maxDelayMs + "ms，积压>1s 共 " + over1sMs + "ms，丢视频帧 " + droppedVideoFrames
                    + "（约 " + frozenMs + "ms 画面停住），拥塞 " + congestions + " 次，丢音频 " + droppedAudio
                    + "，结束码率 " + endBitrate;
        }
    }

    static Result simulate(String mode, double contentBps, double badCapBps, long badFromMs, long badToMs,
                           long totalMs) {
        final boolean[] key = {true};
        final int[] br = {0};
        CongestionController cc = new CongestionController(new CongestionController.Actions() {
            @Override
            public void setVideoBitrate(int bps) {
                br[0] = bps;
            }

            @Override
            public void requestKeyFrame() {
                key[0] = true;
            }

            @Override
            public void onEvent(String msg) {
            }
        }, mode, 0, 12_000_000, 18_000_000, true, 0, 0);
        cc.onRttSample(8000);
        br[0] = cc.bitrate();
        Result r = new Result();
        long sent = 0;
        double acked = 0;
        for (long t = 10_000; t <= totalMs * 1000; t += 10_000) {
            boolean bad = t >= badFromMs * 1000 && t < badToMs * 1000;
            double cap = bad ? badCapBps : 44e6;
            if (cc.shouldSendAudio(t, t)) {
                int n = CongestionController.AUDIO_BPS / 8 / 100;
                cc.onSent(n, t);
                sent += n;
            }
            if (t % 20_000 == 0) {
                double v = Math.min(br[0], contentBps);
                int n = (int) (v / 8 / 50);
                boolean k = key[0];
                if (k) n *= 4;
                if (cc.shouldSendVideo(k, false, t, t)) {
                    if (k) key[0] = false;
                    cc.onSent(n, t);
                    sent += n;
                } else {
                    r.droppedVideoFrames++;
                    r.frozenMs += 20;
                }
            }
            acked = Math.min(sent, acked + cap / 8 / 100);
            if (t % 100_000 == 0) cc.onReport((long) acked, t);
            cc.tick(t);
            long d = cc.netDelayMs();
            r.maxDelayMs = Math.max(r.maxDelayMs, d);
            if (d > 1000) r.over1sMs += 10;
        }
        CongestionController.Snapshot s = cc.snapshot();
        r.congestions = s.congestionEvents;
        r.droppedAudio = s.droppedAudio;
        r.endBitrate = cc.bitrate();
        return r;
    }

    /** quality 下容量骤降：不停发视频、不丢音频，积压不超过这个上限（第九轮版本 310–620ms，第十轮 1200–1900ms）。 */
    static final long QUALITY_MAX_DELAY_MS = 600;

    private static void assertQualityNoStall(double content, double cap) {
        Result r = simulate(Protocol.MODE_QUALITY, content, cap, 5_000, 40_000, 50_000);
        String msg = "内容 " + content / 1e6 + "M，容量降到 " + cap / 1e6 + "M：" + r;
        assertEquals(msg, 0, r.droppedVideoFrames);
        assertEquals(msg, 0, r.congestions);
        assertEquals(msg, 0, r.droppedAudio);
        assertEquals(msg, 0, r.over1sMs);
        assertTrue(msg, r.maxDelayMs <= QUALITY_MAX_DELAY_MS);
        // 链路一直差下去：码率要稳定在容量以下（留出音频），不能失控
        Result held = simulate(Protocol.MODE_QUALITY, content, cap, 5_000, 40_000, 40_000);
        assertTrue("容量一直不恢复：" + held, held.endBitrate + CongestionController.AUDIO_BPS < cap);
        assertEquals("容量一直不恢复：" + held, 0, held.droppedVideoFrames);
    }

    @Test
    public void quality8MContentCapacityDropsTo5M() {
        assertQualityNoStall(8e6, 5e6);
    }

    @Test
    public void quality4MContentCapacityDropsTo3M() {
        assertQualityNoStall(4e6, 3e6);
    }

    @Test
    public void qualityStatic2MContentCapacityDropsTo3M() {
        // 应用受限（目标 18M、实发约 3.5M）也要按测得的容量下调，否则按 0.8 倍一级级降要 4 秒以上
        assertQualityNoStall(2e6, 3e6);
    }

    @Test
    public void quality16MContentCapacityDropsTo8M() {
        assertQualityNoStall(16e6, 8e6);
    }

    @Test
    public void lowLatencyCapacityDropNoWorseThanRound9() {
        // 第九轮版本：拥塞 2 次、画面停住约 900ms、积压上限 340ms（第十轮退化为 4 次、1900ms）
        Result r = simulate(Protocol.MODE_LOW_LATENCY, 6e6, 4e6, 5_000, 35_000, 45_000);
        String msg = "low_latency 内容 6M，容量降到 4M：" + r;
        assertTrue(msg, r.congestions <= 2);
        assertTrue(msg, r.frozenMs <= 900);
        assertTrue(msg, r.maxDelayMs <= 340);
        assertEquals(msg, 0, r.droppedAudio);
    }

    @Test
    public void capacityRecoversAfterDrop() {
        // 容量恢复后能回升（不卡在低码率）：16M 内容，容量 8M 持续 10 秒后恢复 44M，再跑 60 秒
        Result r = simulate(Protocol.MODE_QUALITY, 16e6, 8e6, 5_000, 15_000, 75_000);
        assertTrue("容量恢复后应回升：" + r, r.endBitrate >= 12_000_000);
        assertEquals(r.toString(), 0, r.droppedVideoFrames);
    }
}
