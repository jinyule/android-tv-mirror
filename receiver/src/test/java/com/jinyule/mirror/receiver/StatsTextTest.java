package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Protocol;

import java.net.InetAddress;
import java.net.Socket;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

public class StatsTextTest {
    @Test
    public void takeoverBeforeFirstFrameReplacesBothPanelsWithNewSessionValues() {
        Session old = session("手机甲");
        old.stats.videoWidth = 1920;
        old.stats.videoHeight = 1080;
        old.stats.codec = Protocol.CODEC_AVC;
        old.stats.latencyMs = 85;
        old.stats.renderFps = 60;
        old.stats.recvBitrate = 6_000_000;
        old.stats.audioLatencyMs = 175;
        old.stats.audioTargetMs = 160;
        old.stats.decodeDelayMs = 20;
        old.stats.decodeDepth = 2;
        old.clock.addPong(1_000, 2_000, 2_000, 3_000);
        Map<String, String> brief = new HashMap<>();
        Map<String, String> detail = new HashMap<>();
        StatsText.brief(old, brief::put);
        StatsText.detail(old, detail::put);
        assertEquals("6.0 Mbps · 往返 2 ms", brief.get(TvText.TV_STATS_K_NET));
        assertEquals("175 ms（目标 160）", detail.get(TvText.TV_STATS_KD_AUDIO));
        old.stats.audioDeepMs = 60;
        StatsText.detail(old, detail::put);
        assertEquals("175 ms（目标 160，加深 60）", detail.get(TvText.TV_STATS_KD_AUDIO));
        assertEquals("20 ms · 2.0 帧", detail.get(TvText.TV_STATS_KD_DECODE));

        Session next = session("手机乙");
        assertFalse(next.firstFrameShown());
        StatsText.brief(next, brief::put);
        StatsText.detail(next, detail::put);
        assertEquals(6, brief.size());
        assertEquals(20, detail.size());
        assertEquals("手机乙 · 127.0.0.1", brief.get(TvText.TV_STATS_K_SOURCE));
        assertEquals("手机乙 · 127.0.0.1:5555", detail.get(TvText.TV_STATS_KD_SOURCE));
        assertMissing(brief, TvText.TV_STATS_K_PICTURE, TvText.TV_STATS_K_LATENCY, TvText.TV_STATS_K_NET);
        assertMissing(detail, TvText.TV_STATS_KD_RES, TvText.TV_STATS_KD_NOMINAL, TvText.TV_STATS_KD_FPS,
                TvText.TV_STATS_KD_LATENCY, TvText.TV_STATS_KD_DECODE, TvText.TV_STATS_KD_RATE, TvText.TV_STATS_KD_RTT,
                TvText.TV_STATS_KD_AUDIO, TvText.TV_STATS_KD_AV, TvText.TV_STATS_KD_BACKLOG, TvText.TV_STATS_KD_ENCODE);
        assertEquals("0", brief.get(TvText.TV_STATS_K_DROP));
    }

    @Test
    public void videoWithoutAudioShowsOnlyAvailableMeasurements() {
        Session s = session("测试手机");
        s.video.onFormat(new KeyValues().put("width", 1920).put("height", 1080).put("fps", 60));
        assertEquals("1920×1080 · — · 视频层", brief(s).get(TvText.TV_STATS_K_PICTURE));
        assertEquals("60 帧 · —", detail(s).get(TvText.TV_STATS_KD_NOMINAL));

        s.stats.updateRates(1_000_000);
        s.stats.videoFrames.addAndGet(60);
        s.stats.videoBytes.addAndGet(750_000);
        s.stats.updateRates(2_000_000);
        assertEquals("收 60.0 · — · —", detail(s).get(TvText.TV_STATS_KD_FPS));
        assertEquals("6.0 Mbps · —", brief(s).get(TvText.TV_STATS_K_NET));

        s.stats.decoded.addAndGet(58);
        s.stats.addShown(50);
        s.stats.onLatencySample(125_000);
        s.stats.updateRates(3_000_000);
        s.clock.addPong(1_000, 2_000, 2_000, 3_000);
        Map<String, String> detail = detail(s);
        assertEquals("收 0.0 · 解 58.0 · 显 50.0", detail.get(TvText.TV_STATS_KD_FPS));
        assertEquals("2.0 ms · —", detail.get(TvText.TV_STATS_KD_RTT));
        assertEquals("采集→显示 125 ms", detail.get(TvText.TV_STATS_KD_LATENCY));
        assertEquals("0.0 Mbps · 往返 2 ms", brief(s).get(TvText.TV_STATS_K_NET));
        assertMissing(detail, TvText.TV_STATS_KD_AUDIO, TvText.TV_STATS_KD_AV);
        assertEquals("收 0 · 整块丢 0 · 重对齐 0", detail.get(TvText.TV_STATS_KD_ABLOCK));
        // DAY2 检视 Minor 5：断流重对齐次数进详细统计
        s.stats.audioResyncs.addAndGet(2);
        assertEquals("收 0 · 整块丢 0 · 重对齐 2", detail(s).get(TvText.TV_STATS_KD_ABLOCK));
    }

    @Test
    public void audioZeroTargetAndLatencyAreIndependentSamples() {
        Session s = session("测试手机");
        s.stats.audioChunks.incrementAndGet();
        assertMissing(detail(s), TvText.TV_STATS_KD_AUDIO);

        s.stats.audioTargetMs = 0;
        assertEquals("—（目标 0）", detail(s).get(TvText.TV_STATS_KD_AUDIO));

        s.stats.audioLatencyMs = 0;
        s.stats.avOffsetMs = 0;
        assertEquals("0 ms（目标 0）", detail(s).get(TvText.TV_STATS_KD_AUDIO));
        assertEquals("偏差 0 ms · 微调 删0/插0 · 跳变 0", detail(s).get(TvText.TV_STATS_KD_AV));

        s.stats.audioTargetMs = -1;
        assertEquals("0 ms（目标 —）", detail(s).get(TvText.TV_STATS_KD_AUDIO));
    }

    @Test
    public void negativeAndNonFiniteSamplesAreMissingInBothPanels() {
        Session s = session("测试手机");
        s.stats.videoWidth = 1920;
        s.stats.videoHeight = -1;
        s.stats.renderFps = Double.NaN;
        s.stats.decodeFps = Double.POSITIVE_INFINITY;
        s.stats.recvFps = -2.5;
        s.stats.decodeDelayMs = 0;
        s.stats.decodeDepth = Double.NaN;
        s.stats.latencyMs = -15;
        s.stats.recvBitrate = -1;
        s.stats.audioLatencyMs = -17;
        s.hiVo.repeatFps = Double.NaN;
        s.hiVo.pipeLatencyMs = -2;
        s.stats.senderStats = new KeyValues().put("netDelayMs", Double.NaN)
                .put("congested", "未知").put("encDropped", -2).put("sendBps", "坏值");

        assertMissing(brief(s), TvText.TV_STATS_K_PICTURE, TvText.TV_STATS_K_LATENCY, TvText.TV_STATS_K_NET);
        Map<String, String> detail = detail(s);
        assertMissing(detail, TvText.TV_STATS_KD_RES, TvText.TV_STATS_KD_FPS, TvText.TV_STATS_KD_RATE,
                TvText.TV_STATS_KD_AUDIO, TvText.TV_STATS_KD_BACKLOG, TvText.TV_STATS_KD_ENCODE);
        assertEquals("0 ms · —", detail.get(TvText.TV_STATS_KD_DECODE));
        assertEquals("— · 追帧 0 · 重建 0 · —", detail.get(TvText.TV_STATS_KD_VO));
        assertEquals("视频 0+— · 音频 0", detail.get(TvText.TV_STATS_KD_QUEUE));
    }

    /** REVIEW-unreviewed-1 M1：音画偏差可以是负数（声音比画面早），带符号显示；只有没测到才是「—」。 */
    @Test
    public void avOffsetIsSignedAndOnlyUnknownIsMissing() {
        Session s = session("测试手机");
        s.stats.audioChunks.incrementAndGet();
        assertEquals("— · 微调 删0/插0 · 跳变 0", detail(s).get(TvText.TV_STATS_KD_AV));

        s.stats.avOffsetMs = -12;
        assertEquals("偏差 -12 ms · 微调 删0/插0 · 跳变 0", detail(s).get(TvText.TV_STATS_KD_AV));
        s.stats.avOffsetMs = -1;
        assertEquals("-1 ms 是真实值，不是缺值", "偏差 -1 ms · 微调 删0/插0 · 跳变 0", detail(s).get(TvText.TV_STATS_KD_AV));
        s.stats.avOffsetMs = 15;
        assertEquals("偏差 +15 ms · 微调 删0/插0 · 跳变 0", detail(s).get(TvText.TV_STATS_KD_AV));

        Session noAudio = session("测试手机");
        noAudio.stats.avOffsetMs = Stats.AV_OFFSET_UNKNOWN;
        assertMissing(detail(noAudio), TvText.TV_STATS_KD_AV);
        noAudio.stats.avOffsetMs = -12;
        assertEquals("只有偏差时其他两项照样是「—」", "偏差 -12 ms · — · —", detail(noAudio).get(TvText.TV_STATS_KD_AV));
    }

    /** REVIEW-unreviewed-1 n7：还没统计出到达耗时 P98 时显示「—」；统计出来后照实显示（含 0）。 */
    @Test
    public void transitP98MissingUntilMeasured() {
        Session s = session("测试手机");
        s.clock.addPong(1_000, 1_000, 1_000, 1_000);
        assertEquals("0.0 ms · —", detail(s).get(TvText.TV_STATS_KD_RTT));
        // 窗口不满 30 帧时还不统计
        for (int i = 0; i < 29; i++) s.clock.onVideoArrival(i * 33_000L, i * 33_000L + 20_000L);
        s.clock.adapt(1_000_000L, 0);
        assertEquals("0.0 ms · —", detail(s).get(TvText.TV_STATS_KD_RTT));
        s.clock.onVideoArrival(29 * 33_000L, 29 * 33_000L + 20_000L);
        s.clock.adapt(2_000_000L, 0);
        assertEquals("0.0 ms · 抖动 P98 +20 ms", detail(s).get(TvText.TV_STATS_KD_RTT));
    }

    @Test
    public void clockAndSenderStatsShowRealZeroWithoutVideo() {
        Session s = session("测试手机");
        s.clock.addPong(1_000, 1_000, 1_000, 1_000);
        s.stats.senderStats = new KeyValues().put("netDelayMs", 0).put("congested", "false")
                .put("encDropped", 0).put("sendBps", 0);
        assertEquals("— · 往返 0 ms", brief(s).get(TvText.TV_STATS_K_NET));
        assertEquals("0.0 ms · —", detail(s).get(TvText.TV_STATS_KD_RTT));
        assertEquals("0 ms · 拥塞 否", detail(s).get(TvText.TV_STATS_KD_BACKLOG));
        assertEquals("丢帧 0 · 发送 0.0 Mbps", detail(s).get(TvText.TV_STATS_KD_ENCODE));

        s.stats.senderStats = new KeyValues().put("netDelayMs", 10).put("encDropped", -1).put("sendBps", 1_500_000);
        assertEquals("10 ms · —", detail(s).get(TvText.TV_STATS_KD_BACKLOG));
        assertEquals("— · 发送 1.5 Mbps", detail(s).get(TvText.TV_STATS_KD_ENCODE));
    }

    /** O6：丢掉的异常延迟采样、视频层跳过的无效 SrcPTS 有了才显示次数，平时版式不变。 */
    @Test
    public void rejectedLatencySamplesShownOnlyWhenPresent() {
        Session s = session("测试手机");
        for (int i = 0; i < 5; i++) s.stats.onLatencySample(130_000L);
        assertEquals("采集→显示 130 ms", detail(s).get(TvText.TV_STATS_KD_LATENCY));
        String vo = detail(s).get(TvText.TV_STATS_KD_VO);
        s.stats.onLatencySample(380_000_000L);
        s.hiVo.invalidPtsSamples = 3;
        assertEquals("采集→显示 130 ms（丢异常采样 1）", detail(s).get(TvText.TV_STATS_KD_LATENCY));
        assertEquals(vo + " · 无效 PTS 3", detail(s).get(TvText.TV_STATS_KD_VO));
    }

    private static Session session(String name) {
        // 这组用例测视频层管线的统计面板，显式指定视频层（单测 JVM 里 SDK_INT 是 0，缺省会走 MediaCodec）
        Session s = new Session(new Socket() {
            @Override
            public InetAddress getInetAddress() {
                return InetAddress.getLoopbackAddress();
            }

            @Override
            public int getPort() {
                return 5555;
            }
        }, true);
        s.senderName = name;
        return s;
    }

    private static Map<String, String> brief(Session s) {
        Map<String, String> rows = new HashMap<>();
        StatsText.brief(s, rows::put);
        return rows;
    }

    private static Map<String, String> detail(Session s) {
        Map<String, String> rows = new HashMap<>();
        StatsText.detail(s, rows::put);
        return rows;
    }

    private static void assertMissing(Map<String, String> rows, String... labels) {
        for (String label : labels) assertEquals(label, "—", rows.get(label));
    }
}
