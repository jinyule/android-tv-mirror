package com.jinyule.mirror.receiver;

import com.jinyule.mirror.proto.KeyValues;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 一个连接的统计计数，多线程更新；叠加层和 RECV_REPORT 读取。 */
final class Stats {
    final AtomicLong videoFrames = new AtomicLong();
    final AtomicLong videoBytes = new AtomicLong();
    final AtomicLong keyFrames = new AtomicLong();
    final AtomicLong decoded = new AtomicLong();
    final AtomicLong rendered = new AtomicLong();
    /** 视频丢帧：等关键帧丢的 + 积压丢的 + 显示时迟到丢的 + 只显示最新帧时跳过的。 */
    final AtomicLong dropped = new AtomicLong();
    final AtomicLong audioChunks = new AtomicLong();
    final AtomicLong audioDropped = new AtomicLong();
    /** 视频层管线退回 MediaCodec 的次数（每会话至多 1）。 */
    final AtomicLong voFallbacks = new AtomicLong();
    /** {@link #avOffsetMs} 还没测到（偏差可以是负数，不能拿 -1 当未知，检视 REVIEW-unreviewed-1 M1）。 */
    static final int AV_OFFSET_UNKNOWN = Integer.MIN_VALUE;
    /** 音频延迟 − 视频延迟（毫秒，>0 表示声音比画面晚，<0 表示声音比画面早）；未知时 {@link #AV_OFFSET_UNKNOWN}。 */
    volatile int avOffsetMs = AV_OFFSET_UNKNOWN;
    final AtomicLong keyframeRequests = new AtomicLong();
    final AtomicLong decoderResets = new AtomicLong();
    /** 音频：逐样本微调删掉/插入的采样数（含跳变）、交叉淡化跳变次数、积压超 500ms 的整段丢弃次数。 */
    final AtomicLong audioFramesDropped = new AtomicLong();
    final AtomicLong audioFramesInserted = new AtomicLong();
    final AtomicLong audioJumps = new AtomicLong();
    /** 声音中断后按新起点重新对齐的次数。 */
    final AtomicLong audioResyncs = new AtomicLong();
    final AtomicLong audioBacklogDrops = new AtomicLong();
    /** 视频跟着音频延后到了上限（{@link AvFollowCap}）的次数、累计在上限的毫秒数、此刻是否在上限。 */
    final AtomicLong avCapEnters = new AtomicLong();
    final AtomicLong avCapMs = new AtomicLong();
    volatile boolean avCapped;
    /** 尚未计算目标时为 -1，0 是有效目标。 */
    volatile int audioTargetMs = -1;
    /** 因为声音老晚到，目标比平常加深了多少（毫秒，{@link AudioCushion}）；正在收的时候是还剩多少；0 = 没加深。 */
    volatile int audioDeepMs;
    /** 音频延迟相对目标的偏差（平滑后，毫秒）。 */
    volatile int audioErrMs;

    /**
     * 采集→显示延迟采样的合理范围（微秒）：超出的丢掉、计入 {@link #latencyRejected}（O6 保底）。
     * 两条管线都有积压上限（low_latency 300ms、quality 600ms、视频层追帧），真实延迟到不了 10 秒；
     * 时钟偏移估计有误差，略小于 0 是可能的，低于 −1 秒就不可能了。
     */
    static final long MAX_PLAUSIBLE_LATENCY_US = 10000000L;
    static final long MIN_PLAUSIBLE_LATENCY_US = -1000000L;
    /** 因超出合理范围而丢掉的延迟采样数。 */
    final AtomicLong latencyRejected = new AtomicLong();

    volatile long lastVideoPts;
    volatile long lastRenderedPts;
    /** 采集→显示延迟（毫秒，平滑后），未知时 -1。 */
    volatile long latencyMs = -1;
    volatile int videoWidth;
    volatile int videoHeight;
    volatile String codec = "";
    volatile int senderFps = -1;
    volatile long senderBitrate = -1;
    /** 手机最近一次 STATS（A3 详细档拆成字段显示）。 */
    volatile KeyValues senderStats = new KeyValues();
    /** 首帧已显示的回调（A11），只触发一次。 */
    private volatile Runnable firstShownListener;
    private final AtomicBoolean firstShown = new AtomicBoolean();

    // 每秒由控制线程刷新的速率，各阶段首次有数据可统计前为 -1。
    volatile double renderFps = -1;
    volatile double decodeFps = -1;
    /** 喂入解码器 → 解码输出的耗时（毫秒，平滑后），用于区分解码器自身的缓冲。 */
    volatile long decodeDelayMs = -1;
    /** 解码器管线深度（帧，平滑后，low_latency 下实测），未知时 -1。海思约 4 帧。 */
    volatile double decodeDepth = -1;
    /** 视频帧到达间隔（微秒，平滑后），反映发送端实际帧率；未知时 33ms。 */
    volatile long inputIntervalUs = 33333L;
    volatile double recvFps = -1;
    volatile long recvBitrate = -1;
    volatile long audioHeadFrames;
    volatile int audioLatencyMs = -1;

    private long lastRateUs;
    private long lastRendered;
    private long lastDecoded;
    private double decodeDelayEma = -1;
    private long lastArrivalUs;
    private long lastFrames;
    private long lastBytes;
    private double latencyEma = -1;

    void setFirstShownListener(Runnable r) {
        firstShownListener = r;
    }

    /** 视频层管线：/proc/msp 显示帧计数增加了 n 帧。 */
    void addShown(long n) {
        if (n <= 0) return;
        rendered.addAndGet(n);
        markShown();
    }

    private void markShown() {
        if (firstShown.get() || !firstShown.compareAndSet(false, true)) return;
        Runnable r = firstShownListener;
        if (r != null) r.run();
    }

    /** MediaCodec 管线：一帧交给 Surface 显示（releaseOutputBuffer render=true）。 */
    void onRendered(long ptsUs, long latencyUs) {
        rendered.incrementAndGet();
        markShown();
        onRenderedLatency(ptsUs, latencyUs);
    }

    private synchronized void onRenderedLatency(long ptsUs, long latencyUs) {
        lastRenderedPts = ptsUs;
        if (latencyUs > MAX_PLAUSIBLE_LATENCY_US) {
            latencyRejected.incrementAndGet();
        } else if (latencyUs >= 0) {
            double ms = latencyUs / 1000.0;
            latencyEma = latencyEma < 0 ? ms : latencyEma + (ms - latencyEma) * 0.1;
            latencyMs = Math.round(latencyEma);
        }
    }

    /** 视频层管线：监控线程按 /proc/msp 的显示 PTS 估算的采集→显示延迟（不计入显示帧数）。 */
    synchronized void onLatencySample(long latencyUs) {
        if (!plausibleLatency(latencyUs)) {
            latencyRejected.incrementAndGet();
            return;
        }
        double ms = latencyUs / 1000.0;
        latencyEma = latencyEma < 0 ? ms : latencyEma + (ms - latencyEma) * 0.2;
        latencyMs = Math.round(latencyEma);
    }

    static boolean plausibleLatency(long latencyUs) {
        return latencyUs >= MIN_PLAUSIBLE_LATENCY_US && latencyUs <= MAX_PLAUSIBLE_LATENCY_US;
    }

    synchronized void onDecodeDepth(int frames) {
        decodeDepth = decodeDepth < 0 ? frames : decodeDepth + (frames - decodeDepth) * 0.1;
    }

    /** 读线程：每个视频帧（非 CODEC_CONFIG）到达时调用。 */
    synchronized void onVideoArrival(long nowUs) {
        if (lastArrivalUs > 0) {
            long d = Math.min(nowUs - lastArrivalUs, 1000000L);
            inputIntervalUs += (d - inputIntervalUs) / 8;
        }
        lastArrivalUs = nowUs;
    }

    synchronized void onDecodeDelay(long us) {
        double ms = us / 1000.0;
        decodeDelayEma = decodeDelayEma < 0 ? ms : decodeDelayEma + (ms - decodeDelayEma) * 0.1;
        decodeDelayMs = Math.round(decodeDelayEma);
    }

    /** 控制线程每 100ms 调一次，满 1 秒刷新速率并返回 true。 */
    synchronized boolean updateRates(long nowUs) {
        if (lastRateUs == 0) {
            lastRateUs = nowUs;
            lastRendered = rendered.get();
            lastDecoded = decoded.get();
            lastFrames = videoFrames.get();
            lastBytes = videoBytes.get();
            return false;
        }
        long dt = nowUs - lastRateUs;
        if (dt < 1000000L) return false;
        long d = decoded.get();
        long r = rendered.get();
        long f = videoFrames.get();
        long b = videoBytes.get();
        if (d > 0) decodeFps = (d - lastDecoded) * 1e6 / dt;
        if (r > 0) renderFps = (r - lastRendered) * 1e6 / dt;
        if (f > 0) recvFps = (f - lastFrames) * 1e6 / dt;
        if (b > 0) recvBitrate = (long) ((b - lastBytes) * 8e6 / dt);
        lastDecoded = d;
        lastRendered = r;
        lastFrames = f;
        lastBytes = b;
        lastRateUs = nowUs;
        return true;
    }
}
