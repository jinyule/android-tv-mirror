package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * O6 保底：采集→显示延迟的单个异常采样不能把报告的延迟拉到几十秒。
 * 真机（.97 4.4、.98 5.0 视频层）上一个 380 秒的错误采样让报告延迟变成 48–150 秒、约 7 秒才回落，
 * 视频层的音画对齐还因此把视频延后量清零。
 */
public class StatsLatencyTest {
    @Test
    public void videoLayerSampleBeyondTenSecondsIsDropped() {
        Stats st = new Stats();
        for (int i = 0; i < 20; i++) st.onLatencySample(130000L);
        st.onLatencySample(380000000L);
        assertEquals(130, st.latencyMs);
        assertEquals(1, st.latencyRejected.get());
        st.onLatencySample(-5000000L);
        assertEquals(130, st.latencyMs);
        assertEquals(2, st.latencyRejected.get());
    }

    @Test
    public void mediaCodecSampleBeyondTenSecondsIsDropped() {
        Stats st = new Stats();
        for (int i = 0; i < 20; i++) st.onRendered(i * 33000L, 220000L);
        st.onRendered(700000L, 65000000L);
        assertEquals(220, st.latencyMs);
        assertEquals(1, st.latencyRejected.get());
        assertEquals("丢掉的采样仍算显示了一帧", 21, st.rendered.get());
        assertEquals(700000L, st.lastRenderedPts);
    }

    @Test
    public void largeButPossibleLatencyStillCounts() {
        Stats st = new Stats();
        for (int i = 0; i < 20; i++) st.onLatencySample(130000L);
        // 断流恢复后积压的帧晚几秒显示是真的，要照常计入
        st.onLatencySample(3000000L);
        assertTrue(st.latencyMs > 500);
        assertEquals(0, st.latencyRejected.get());
        // 时钟偏移误差造成的略小于 0 也照常计入
        st.onLatencySample(-20000L);
        assertEquals(0, st.latencyRejected.get());
    }

    @Test
    public void boundaryAtTenSeconds() {
        Stats st = new Stats();
        st.onLatencySample(Stats.MAX_PLAUSIBLE_LATENCY_US);
        assertEquals(10000, st.latencyMs);
        st.onLatencySample(Stats.MAX_PLAUSIBLE_LATENCY_US + 1);
        assertEquals(1, st.latencyRejected.get());
        st.onLatencySample(Stats.MIN_PLAUSIBLE_LATENCY_US);
        assertEquals(1, st.latencyRejected.get());
        st.onLatencySample(Stats.MIN_PLAUSIBLE_LATENCY_US - 1);
        assertEquals(2, st.latencyRejected.get());
    }

    // ---- 视频层监控线程每拍的采样路径（SrcPTS → 有效性 → 管线延迟 → 延迟采样），按真机卡顿补发时的读数回放 ----

    private static final long BASE = 7000000L;
    private static final long INVALID = 0xffffffffL;

    /** 和 HiVoVideoPipeline.monitorLoop 一样：无效 SrcPTS 这一拍不出采样；返回是否出了采样。 */
    private static boolean tick(Stats st, long writtenPtsUs, long rawSrcPtsMs, long nowMinusWrittenUs) {
        long disp = VoChecks.validDispPtsMs(rawSrcPtsMs);
        if (disp < 0) return false;
        long pipeUs = VoChecks.pipeLatencyUs(writtenPtsUs, BASE, disp);
        st.onLatencySample(nowMinusWrittenUs + pipeUs);
        return true;
    }

    /** .97 16:50:38 卡顿补发：有效和无效 SrcPTS 一拍隔一拍出现。 */
    @Test
    public void invalidSrcPtsInterleavedWithValid() {
        Stats st = new Stats();
        long written = BASE + 377000000L; // 开播 377 秒
        for (int i = 0; i < 20; i++) tick(st, written, 376900, 30000L); // 管线 100ms + 写出前 30ms
        long[] raw = {INVALID, 376932, INVALID, 376945, INVALID, 377060, INVALID};
        int samples = 0;
        for (long r : raw) if (tick(st, written + 100000L, r, 30000L)) samples++;
        assertEquals(3, samples);
        assertTrue("延迟仍在几百毫秒内：" + st.latencyMs, st.latencyMs < 500);
        assertEquals("无效值根本没进 Stats", 0, st.latencyRejected.get());
    }

    /** .98 16:51:44 卡顿 3 秒后补发：连续多拍无效，期间延迟保持原值，恢复后从有效采样接着算。 */
    @Test
    public void consecutiveInvalidSrcPtsKeepLastLatency() {
        Stats st = new Stats();
        long written = BASE + 441000000L;
        for (int i = 0; i < 20; i++) tick(st, written, 440900, 30000L);
        long before = st.latencyMs;
        for (int i = 0; i < 8; i++) assertTrue(!tick(st, written, INVALID, 30000L));
        assertEquals(before, st.latencyMs);
        assertTrue(tick(st, written + 1000000L, 441700, 30000L)); // 真实积压：管线 300ms
        assertTrue(st.latencyMs > before && st.latencyMs < 500);
    }

    /** 不加有效性判断时（修前），同一拍算出几百秒的延迟采样，报告延迟被拉到几十秒。 */
    @Test
    public void naiveInvalidSampleWouldReportTensOfSeconds() {
        Stats st = new Stats();
        long written = BASE + 377000000L;
        for (int i = 0; i < 20; i++) tick(st, written, 376900, 30000L);
        long naivePipe = VoChecks.pipeLatencyUs(written, BASE, INVALID);
        assertTrue(naivePipe > Stats.MAX_PLAUSIBLE_LATENCY_US);
        // 即使漏过了有效性判断，Stats 保底也会丢掉
        st.onLatencySample(30000L + naivePipe);
        assertTrue(st.latencyMs < 500);
        assertEquals(1, st.latencyRejected.get());
    }
}
