package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Protocol;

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
        /** 码率变化记录：{时刻 ms, 码率}。 */
        final java.util.List<long[]> history = new java.util.ArrayList<>();

        String changes() {
            StringBuilder sb = new StringBuilder("[");
            for (long[] h : history) sb.append(h[0] / 100 / 10.0).append("s ").append(h[1] / 100_000 / 10.0).append("M, ");
            return sb.append("]").toString();
        }

        /** fromMs 之后码率第一次达到 bps 的时刻（ms），没达到返回 -1。 */
        long firstReach(long fromMs, int bps) {
            for (long[] h : history) {
                if (h[0] >= fromMs && h[1] >= bps) return h[0];
            }
            return -1;
        }

        int bitrateAt(long ms) {
            int b = 18_000_000;
            for (long[] h : history) {
                if (h[0] <= ms) b = (int) h[1];
            }
            return b;
        }

        /** [fromMs, toMs) 的时间加权平均码率。 */
        double averageBitrate(long fromMs, long toMs) {
            double sum = 0;
            for (long ms = fromMs; ms < toMs; ms += 100) sum += bitrateAt(ms);
            return sum / ((toMs - fromMs) / 100);
        }

        long decreasesBetween(long fromMs, long toMs) {
            long n = 0;
            long prev = 18_000_000;
            for (long[] h : history) {
                if (h[0] >= fromMs && h[0] < toMs && h[1] < prev) n++;
                prev = h[1];
            }
            return n;
        }

        @Override
        public String toString() {
            return "最大积压 " + maxDelayMs + "ms，积压>1s 共 " + over1sMs + "ms，丢视频帧 " + droppedVideoFrames
                    + "（约 " + frozenMs + "ms 画面停住），拥塞 " + congestions + " 次，丢音频 " + droppedAudio
                    + "，结束码率 " + endBitrate;
        }
    }

    static Result simulate(String mode, double contentBps, double badCapBps, long badFromMs, long badToMs,
                           long totalMs) {
        return simulate(mode, contentBps, badCapBps, badFromMs, badToMs, totalMs, Long.MAX_VALUE, contentBps);
    }

    /** contentSwitchMs 之后内容码率变为 content2Bps（例如静止画面开始动）。 */
    static Result simulate(String mode, double contentBps, double badCapBps, long badFromMs, long badToMs,
                           long totalMs, long contentSwitchMs, double content2Bps) {
        return simulate(mode, ms -> ms >= contentSwitchMs ? content2Bps : contentBps, badCapBps, badFromMs, badToMs,
                totalMs);
    }

    /** contentAtMs：各时刻（ms）内容需要的视频码率。 */
    static Result simulate(String mode, java.util.function.LongToDoubleFunction contentAtMs, double badCapBps,
                           long badFromMs, long badToMs, long totalMs) {
        final boolean[] key = {true};
        final int[] br = {0};
        final long[] now = {0};
        Result r = new Result();
        CongestionController cc = new CongestionController(new CongestionController.Actions() {
            @Override
            public void setVideoBitrate(int bps) {
                br[0] = bps;
                r.history.add(new long[] {now[0] / 1000, bps});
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
        long sent = 0;
        double acked = 0;
        for (long t = 10_000; t <= totalMs * 1000; t += 10_000) {
            now[0] = t;
            boolean bad = t >= badFromMs * 1000 && t < badToMs * 1000;
            double cap = bad ? badCapBps : 44e6;
            double content = contentAtMs.applyAsDouble(t / 1000);
            if (cc.shouldSendAudio(t, t)) {
                int n = CongestionController.AUDIO_BPS / 8 / 100;
                cc.onSent(n, t);
                sent += n;
            }
            if (t % 20_000 == 0) {
                double v = Math.min(br[0], content);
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
        // 链路一直差下去：码率平均要在容量以下（留出音频），不能失控；天花板到期后的试探会短暂超过一点，
        // 所以看 10s–40s 的平均而不是某一时刻
        Result held = simulate(Protocol.MODE_QUALITY, content, cap, 5_000, 40_000, 40_000);
        assertTrue("容量一直不恢复：" + held + " " + held.changes(),
                held.averageBitrate(10_000, 40_000) + CongestionController.AUDIO_BPS < cap);
        assertEquals("容量一直不恢复：" + held, 0, held.droppedVideoFrames);
        // 快速回升撞上拥塞后只慢速试探，不能每次天花板到期都冲一次：35 秒里最多下调 3 次
        assertTrue("容量一直不恢复时反复下调：" + held.changes(), held.decreasesBetween(0, 40_000) <= 3);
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

    // ---------------- 第十一轮追加：静止画面 + 短时、略低的稳定接收 ----------------

    /** 静止画面：视频实际约 1.26Mbps，加音频实发约 2.8Mbps（应用受限，目标码率 18M）。 */
    static final double STATIC_CONTENT = 1.26e6;

    @Test
    public void staticScreenShortSlightlySlowLinkDoesNotCut() {
        // 协调者核对 c7a0be5：2.4G Wi-Fi 短暂变慢，对端稳定读约 2.3M（比实发略低），积压每次报告都在涨但涨得慢。
        // 这不该触发"立即按接收速率下调"（会把码率砍到 1M，画面动起来后要一分钟以上才回来）。
        // c7a0be5：300/500ms 不触发，1000ms、1500ms 都在 5.8s 砍到 1M
        for (long dur : new long[] {300, 500, 1000, 1500}) {
            Result r = simulate(Protocol.MODE_QUALITY, STATIC_CONTENT, 2.3e6, 5_000, 5_000 + dur, 30_000);
            assertEquals("读 2.3M 持续 " + dur + "ms 不应下调：" + r.changes(), 18_000_000, r.endBitrate);
            assertEquals("读 2.3M 持续 " + dur + "ms：" + r.changes(), 0, r.decreasesBetween(0, 30_000));
        }
        // 读 2.0M 持续 1 秒（c7a0be5 在 5.6s 砍到 1M）
        Result r = simulate(Protocol.MODE_QUALITY, STATIC_CONTENT, 2.0e6, 5_000, 6_000, 30_000);
        assertEquals("读 2.0M 持续 1000ms 不应下调：" + r.changes(), 0, r.decreasesBetween(0, 30_000));
    }

    @Test
    public void fastRecoveryAfterTrustedCutWhenMotionStarts() {
        // 静止画面时链路短时降到 1.5M（低于实发，下调到 1M 是对的），之后链路恢复；30s 画面开始动。
        // 改前 quality 只按每 2 秒 +5% 回升：回到 12M 要 58 秒；改后先每秒 +15% 回到下调前码率的 80%
        Result r = simulate(Protocol.MODE_QUALITY, STATIC_CONTENT, 1.5e6, 5_000, 6_000, 90_000, 30_000, 18e6);
        assertEquals("链路降到 1.5M 时应下调到 1M：" + r.changes(), CongestionController.MIN_BPS, r.bitrateAt(7_000));
        long t12 = r.firstReach(30_000, 12_000_000);
        assertTrue("画面动起来后回到 12M 太慢：" + (t12 - 30_000) + "ms " + r.changes(), t12 > 0 && t12 - 30_000 <= 15_000);
        assertEquals("回升过程中不应停发：" + r, 0, r.droppedVideoFrames);
        assertEquals(r.toString(), 0, r.congestions);
    }

    @Test
    public void fastRecoveryStillRespectsCapacityCeiling() {
        // 容量天花板照样约束快速回升：5.5s 按"积压持续上涨"砍到 1M（天花板 5 秒，第十二轮从 15 秒缩短），
        // 7s 画面就动起来，天花板到期（约 10.5s）前不超过 1M
        Result r = simulate(Protocol.MODE_QUALITY, STATIC_CONTENT, 1.5e6, 5_000, 6_000, 60_000, 7_000, 18e6);
        assertEquals("天花板到期前不应回升：" + r.changes(), CongestionController.MIN_BPS, r.bitrateAt(10_400));
        long t12 = r.firstReach(7_000, 12_000_000);
        // 天花板到期后从 1M 每秒 +15%，约 18 秒到 12M（a8fec96 的 15 秒天花板要到 37s，c7a0be5 之前要到 88s）
        assertTrue("天花板到期后应较快回到 12M：" + r.changes(), t12 > 0 && t12 <= 11_000 + 18_000);
    }

    // ---------------- 第十二轮（Fable 第四次复检） ----------------

    /**
     * L1：low_latency 骤降不落在报告时刻时（错开 0/20/40/60/80ms），a8fec96 比第九轮多 1–3 次拥塞。
     * 每行：内容 M、容量 M，然后是第九轮（f731570）在 5 个时刻的 {拥塞次数, 画面停住 ms}（CcSim 实测）。
     */
    static final double[][] LL_DROPS = {
            {6, 4, 2, 900, 2, 900, 2, 900, 2, 800, 2, 800},
            {4, 3, 2, 1000, 2, 1000, 2, 1000, 2, 900, 2, 1100},
            {10, 6, 2, 900, 2, 800, 2, 800, 2, 800, 2, 800},
            {3, 2.5, 5, 2500, 5, 2400, 5, 2400, 5, 2300, 5, 2500},
    };

    @Test
    public void lowLatencyDropAtAnyPhaseNoWorseThanRound9() {
        StringBuilder bad = new StringBuilder();
        for (double[] row : LL_DROPS) {
            for (int i = 0; i < 5; i++) {
                long offset = i * 20L;
                Result r = simulate(Protocol.MODE_LOW_LATENCY, row[0] * 1e6, row[1] * 1e6, 5_000 + offset, 35_000,
                        45_000);
                long r9Congestions = (long) row[2 + i * 2];
                long r9Frozen = (long) row[3 + i * 2];
                if (r.congestions > r9Congestions || r.frozenMs > r9Frozen || r.droppedAudio > 0) {
                    bad.append("\n内容 ").append(row[0]).append("M→容量 ").append(row[1]).append("M 错开 ")
                            .append(offset).append("ms：").append(r).append("（第九轮 ").append(r9Congestions)
                            .append(" 次 / ").append(r9Frozen).append("ms）");
                }
            }
        }
        assertEquals("low_latency 比第九轮差：" + bad, "", bad.toString());
    }

    @Test
    public void qualityDropAtAnyPhaseStillNoStall() {
        // 四个 quality 骤降场景错开骤降时刻也不停发
        double[][] cases = {{8, 5}, {4, 3}, {2, 3}, {16, 8}};
        for (double[] c : cases) {
            for (long offset = 0; offset < 100; offset += 20) {
                Result r = simulate(Protocol.MODE_QUALITY, c[0] * 1e6, c[1] * 1e6, 5_000 + offset, 40_000, 50_000);
                String msg = "内容 " + c[0] + "M→容量 " + c[1] + "M 错开 " + offset + "ms：" + r;
                assertEquals(msg, 0, r.droppedVideoFrames);
                assertEquals(msg, 0, r.droppedAudio);
                assertTrue(msg, r.maxDelayMs <= QUALITY_MAX_DELAY_MS);
            }
        }
    }

    @Test
    public void fastRecoveryTargetExpiresAfterLongStaticPeriod() {
        // L2：可信下调记下的快速回升目标有效期约 60 秒。内容 16M、容量 8M 持续 3 秒（下调到约 5.7M），
        // 9s 起画面静止 81 秒（应用受限不上调），90s 画面再动：不应再按每秒 +15% 冲向很久以前的码率
        Result r = simulate(Protocol.MODE_QUALITY, ms -> ms < 9_000 || ms >= 90_000 ? 16e6 : 0.3e6, 8e6, 5_000,
                8_000, 110_000);
        int cut = r.bitrateAt(8_900);
        assertTrue("应先可信下调：" + r.changes(), cut < 8_000_000);
        assertEquals("静止期间不上调：" + r.changes(), cut, r.bitrateAt(89_900));
        // 慢速回升：每 2 秒 +5%，10 秒约 +28%；快速回升 10 秒会到下调前码率的 80%（14.4M）
        assertTrue("过期后应只慢速回升：" + r.changes(), r.bitrateAt(100_000) <= cut * 1.35);
    }

    @Test
    public void fastRecoveryTargetStillUsedWithinValidity() {
        // 对照：静止 30 秒后画面再动（有效期内），仍快速回升
        Result r = simulate(Protocol.MODE_QUALITY, ms -> ms < 9_000 || ms >= 40_000 ? 16e6 : 0.3e6, 8e6, 5_000,
                8_000, 60_000);
        int cut = r.bitrateAt(8_900);
        assertTrue("有效期内应快速回升：" + r.changes(), r.bitrateAt(50_000) >= 12_000_000 && cut < 8_000_000);
    }

    @Test
    public void risingCeilingLastsFiveSeconds() {
        // 第三节：由"积压持续上涨"估出的容量天花板只压 5 秒。静止时链路降到 1.5M 持续 1 秒（5.5s 砍到 1M），
        // 6s 画面就开始动（链路已恢复）：天花板 10.5s 左右到期，之后每秒 +15%（15 秒天花板时要停在 1M 到 20.5s）
        Result r = simulate(Protocol.MODE_QUALITY, STATIC_CONTENT, 1.5e6, 5_000, 6_000, 60_000, 6_000, 18e6);
        assertEquals("应按测得的容量砍到 1M：" + r.changes(), CongestionController.MIN_BPS, r.bitrateAt(6_000));
        assertTrue("天花板 5 秒后应开始回升：" + r.changes(), r.bitrateAt(13_000) > CongestionController.MIN_BPS);
        long t12 = r.firstReach(6_000, 12_000_000);
        assertTrue("回到 12M 太慢：" + r.changes(), t12 > 0 && t12 <= 6_000 + 25_000);
        assertEquals(r.toString(), 0, r.droppedVideoFrames);
    }
}
