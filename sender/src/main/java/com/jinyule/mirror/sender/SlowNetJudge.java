package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.Protocol;

/**
 * 网络慢不慢（BEHAVIOR-SPEC 第 53 节），纯 Java，每秒喂一次拥塞控制的现有数据，只读、不影响它。满足一条就算慢：
 * <ol>
 *   <li>持续吃力：最近 {@link #WINDOW} 秒里有 {@link #BAD} 秒吃力，或最近 {@link #HEAVY_WINDOW} 秒里有 {@link #HEAVY_BAD}
 *       秒吃力得厉害。</li>
 *   <li>一停一停：最近 {@link #LATE_WINDOW} 秒里声音晚发（{@link LateSends}）{@link #LATE_TIMES} 次。观影下网络短停不降码率，
 *       只有这条看得出来。</li>
 * </ol>
 * 一秒吃力 = 下面任意一条：
 * <ul>
 *   <li>正在拥塞、这一秒里拥塞过，或积压超过拥塞控制自己的下调门槛（观影 250ms、跟手 150ms，加往返）；</li>
 *   <li>目标码率被压到这个模式上限的一半以下，而且链路真的用满了。画面不动时发得少，码率低也不卡，不算。</li>
 * </ul>
 * 吃力得厉害 = 第一条照旧（拥塞、积压超门槛都算，不看码率），第二条的一半换成四分之一。真慢时码率会掉到四分之一以下，
 * 普通抖动不会，所以可以早说。
 *
 * <p>一半的来历：720p 的默认码率约是 1080p 的六成，连一半都给不了，1080p 一定吃不消。门槛用真机日志回放定的（SlowNetReplayTest）。
 * 不看往返时延：真慢的时候它也只有 5ms 左右（取的是窗口最小值，排队的样本被滤掉了），而且它高的时候降清晰度也没用。
 */
final class SlowNetJudge {
    static final int WINDOW = 12;
    static final int BAD = 9;
    static final double RATE_FRACTION = 0.5;
    static final int HEAVY_WINDOW = 8;
    static final int HEAVY_BAD = 6;
    static final double HEAVY_FRACTION = 0.25;
    static final int LATE_WINDOW = 15;
    static final int LATE_TIMES = 3;
    /** 刚连上（含断线重连、换电视）、刚换清晰度、电视能力变了之后，这么久不算。 */
    static final long WARMUP_MS = 8_000;
    /** 刚换模式之后，这么久不算。 */
    static final long MODE_WARMUP_MS = 15_000;

    /** 一秒的数据。 */
    static final class Sample {
        final String mode;
        final int bitrate;
        final int maxBitrate;
        /** 实际发出的速率（含声音）。 */
        final long sendBps;
        final boolean audio;
        final long delayMs;
        final long rttMs;
        final boolean congested;
        final long congestionEvents;
        /** {@link LateSends#count}。 */
        final long lateSends;

        Sample(String mode, int bitrate, int maxBitrate, long sendBps, boolean audio, long delayMs, long rttMs,
               boolean congested, long congestionEvents, long lateSends) {
            this.mode = mode;
            this.bitrate = bitrate;
            this.maxBitrate = maxBitrate;
            this.sendBps = sendBps;
            this.audio = audio;
            this.delayMs = delayMs;
            this.rttMs = rttMs;
            this.congested = congested;
            this.congestionEvents = congestionEvents;
            this.lateSends = lateSends;
        }
    }

    /** 最近几秒的合计。 */
    private static final class Recent {
        private final long[] ring;
        private int next;
        private long sum;

        Recent(int seconds) {
            ring = new long[seconds];
        }

        void add(long v) {
            sum += v - ring[next];
            ring[next] = v;
            next = (next + 1) % ring.length;
        }

        void clear() {
            java.util.Arrays.fill(ring, 0);
            sum = 0;
        }
    }

    private final Recent bad = new Recent(WINDOW);
    private final Recent heavy = new Recent(HEAVY_WINDOW);
    private final Recent late = new Recent(LATE_WINDOW);
    private long quietUntilMs;
    private long lastEvents = -1;
    private long lastLate = -1;

    /** 重新开始算。接连几样一起变时，不算的时间取最晚结束的那个。 */
    void reset(long nowMs, long warmupMs) {
        bad.clear();
        heavy.clear();
        late.clear();
        lastEvents = -1;
        lastLate = -1;
        quietUntilMs = Math.max(quietUntilMs, nowMs + warmupMs);
    }

    void tick(long nowMs, Sample s) {
        boolean newEvent = lastEvents >= 0 && s.congestionEvents > lastEvents;
        lastEvents = s.congestionEvents;
        long newLate = lastLate >= 0 ? Math.max(0, s.lateSends - lastLate) : 0;
        lastLate = s.lateSends;
        if (nowMs < quietUntilMs) return;
        bad.add(newEvent || struggling(s, RATE_FRACTION) ? 1 : 0);
        heavy.add(newEvent || struggling(s, HEAVY_FRACTION) ? 1 : 0);
        late.add(newLate);
    }

    /** 刚连上、刚换过那几秒已经过了，正在看。 */
    boolean judging(long nowMs) {
        return nowMs >= quietUntilMs;
    }

    static boolean struggling(Sample s, double rateFraction) {
        long limit = Protocol.MODE_QUALITY.equals(s.mode)
                ? CongestionController.Q_DECREASE_MS : CongestionController.LL_CONGEST_MS;
        if (s.congested || s.delayMs > limit + s.rttMs) return true;
        long want = (long) s.bitrate + (s.audio ? CongestionController.AUDIO_BPS : 0);
        boolean full = s.sendBps >= CongestionController.APP_LIMITED_FRACTION * want;
        return full && s.bitrate <= rateFraction * s.maxBitrate;
    }

    boolean slow() {
        return bad.sum >= BAD || heavy.sum >= HEAVY_BAD || late.sum >= LATE_TIMES;
    }
}
