package com.jinyule.mirror.receiver;

import com.jinyule.mirror.proto.ClockSync;

import java.util.Arrays;

/**
 * 播放时钟：时钟同步（offset）、quality 模式的播放延迟（playoutDelay）自适应、音频主时钟映射。
 *
 * 记号：pts 是发送端时钟的采集时间；offset = 发送端时钟 - 本机时钟；
 * 名义播放时刻（本机时钟）= pts - offset + playoutDelay。
 * 音频在播放时会测得"实际听到的时刻 - pts"（audioMapUs），视频以它为准对齐（音频为主时钟）。
 */
final class PlayoutClock {
    static final long MIN_DELAY_US = 200000L;
    static final long MAX_DELAY_US = 500000L;
    static final long DEFAULT_DELAY_US = 300000L;
    /** 解码之外，显示需要的余量（解码耗时单独实测后加上）。 */
    private static final long RENDER_MARGIN_US = 50000L;
    private static final int JITTER_WINDOW = 256;

    private final ClockSync sync = new ClockSync();
    private long offsetUs;
    private boolean hasOffset;

    private long delayUs = DEFAULT_DELAY_US;
    private final long[] arrivals = new long[JITTER_WINDOW];
    private final long[] scratch = new long[JITTER_WINDOW];
    private int arrivalCount;
    private int arrivalNext;
    private long lastAdaptUs;
    /** 还没统计出 {@link #transitP98Us()}。耗时里含时钟偏移的估计误差，理论上可能略小于 0，不能拿 -1 当未知（检视 REVIEW-unreviewed-1 M1、n7）。 */
    static final long TRANSIT_UNKNOWN = Long.MIN_VALUE;
    private long lastTransitP98Us = TRANSIT_UNKNOWN;

    private boolean audioValid;
    private long audioMapUs;
    private long audioUpdatedUs;

    static final long NO_PTS = Long.MIN_VALUE;
    /** 最近写出的声音各块：采集时刻、听到时比采集晚多少（约 2.5 秒）。 */
    private final long[] audioPts = new long[256];
    private final long[] audioLate = new long[256];
    private int audioCount;

    // ---------------- 时钟同步 ----------------

    /** 加入一个 PING/PONG 样本，返回该样本 RTT（微秒）。 */
    synchronized long addPong(long t1, long t2, long t3, long t4) {
        long rtt = sync.addSample(t1, t2, t3, t4);
        if (sync.hasEstimate()) {
            offsetUs = sync.offsetUs();
            hasOffset = true;
        }
        return rtt;
    }

    synchronized boolean hasOffset() {
        return hasOffset;
    }

    synchronized long offsetUs() {
        return offsetUs;
    }

    synchronized long bestRttUs() {
        return sync.bestRttUs();
    }

    /** 发送端时间 → 本机时间（无 offset 时原样返回）。 */
    synchronized long senderToLocal(long senderUs) {
        return senderUs - offsetUs;
    }

    // ---------------- 播放延迟自适应 ----------------

    synchronized long playoutDelayUs() {
        return delayUs;
    }

    /** 记录一个视频帧的到达（本机时间），用于估计"采集→到达"的抖动。 */
    synchronized void onVideoArrival(long ptsUs, long arrivalLocalUs) {
        // 存原始差值 arrival - pts，计算时再加 offset，避免 offset 变化污染窗口
        arrivals[arrivalNext] = arrivalLocalUs - ptsUs;
        arrivalNext = (arrivalNext + 1) % JITTER_WINDOW;
        if (arrivalCount < JITTER_WINDOW) arrivalCount++;
    }

    /**
     * 每秒调用一次：按最近窗口里"采集→到达"耗时的 98 分位 + 解码耗时 + 余量决定播放延迟，
     * 需要增大时立即增大，可以减小时每次只减 10ms（缓慢回落，避免来回抖）。
     */
    synchronized void adapt(long nowUs, long decodeDelayUs) {
        if (nowUs - lastAdaptUs < 1000000L) return;
        lastAdaptUs = nowUs;
        if (!hasOffset || arrivalCount < 30) return;
        System.arraycopy(arrivals, 0, scratch, 0, arrivalCount);
        Arrays.sort(scratch, 0, arrivalCount);
        int idx = Math.min(arrivalCount - 1, (int) (arrivalCount * 0.98));
        long transitP98 = scratch[idx] + offsetUs;
        lastTransitP98Us = transitP98;
        long target = clamp(transitP98 + Math.max(0, decodeDelayUs) + RENDER_MARGIN_US, MIN_DELAY_US, MAX_DELAY_US);
        if (target > delayUs) {
            delayUs = target;
        } else if (target < delayUs - 20000L) {
            delayUs = Math.max(target, delayUs - 10000L);
        }
    }

    /** 最近一次统计的"采集→到达"98 分位耗时（微秒），未知时 {@link #TRANSIT_UNKNOWN}。 */
    synchronized long transitP98Us() {
        return lastTransitP98Us;
    }

    // ---------------- 播放时刻 ----------------

    /** 名义播放时刻（本机时钟，微秒）。 */
    synchronized long nominalPlayoutLocalUs(long ptsUs) {
        return ptsUs - offsetUs + delayUs;
    }

    /** 视频帧应显示的本机时刻：有新鲜的音频映射时跟随音频，否则用名义时刻。 */
    synchronized long videoPlayoutLocalUs(long ptsUs, long nowUs) {
        if (audioValid && nowUs - audioUpdatedUs < 500000L) {
            return ptsUs + audioMapUs;
        }
        return ptsUs - offsetUs + delayUs;
    }

    /** 音频线程报告：pts 为 P 的采样将在本机时刻 P + mapUs 被听到（做平滑）。 */
    synchronized void setAudioMap(long mapUs, long nowUs) {
        if (!audioValid || nowUs - audioUpdatedUs > 500000L) {
            audioMapUs = mapUs;
        } else {
            audioMapUs += (mapUs - audioMapUs) / 8;
        }
        audioValid = true;
        audioUpdatedUs = nowUs;
    }

    synchronized void clearAudioMap() {
        audioValid = false;
    }

    /** 音频线程报告：采集时刻 ptsUs 的这一块，听到时比采集晚 latencyUs。视频层管线按它对齐（{@link AvFollow}）。 */
    synchronized void putAudioLatency(long ptsUs, long latencyUs) {
        int i = audioCount++ % audioPts.length;
        audioPts[i] = ptsUs;
        audioLate[i] = latencyUs;
    }

    /** 采集时刻 ptsUs 的声音听到时比采集晚多少：取不晚于它的最近一块，太早的取留着的最早一块；还没有声音时 -1。 */
    synchronized long audioLatencyAtUs(long ptsUs) {
        long late = -1;
        for (int k = 1; k <= Math.min(audioCount, audioPts.length); k++) {
            int i = (audioCount - k) % audioPts.length;
            late = audioLate[i];
            if (audioPts[i] <= ptsUs) break;
        }
        return late;
    }

    /** 留着的各块，从旧到新：{采集时刻, 晚多少}。测试用。 */
    synchronized long[][] audioHistory() {
        int n = Math.min(audioCount, audioPts.length);
        long[][] r = new long[n][];
        for (int k = 0; k < n; k++) {
            int i = (audioCount - n + k) % audioPts.length;
            r[k] = new long[]{audioPts[i], audioLate[i]};
        }
        return r;
    }

    /** 最近写出的那块声音的采集时刻，还没有时 {@link #NO_PTS}。 */
    synchronized long audioNewestPtsUs() {
        return audioCount == 0 ? NO_PTS : audioPts[(audioCount - 1) % audioPts.length];
    }

    synchronized boolean audioMasterActive(long nowUs) {
        return audioValid && nowUs - audioUpdatedUs < 500000L;
    }

    private static long clamp(long v, long lo, long hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
