package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.Protocol;

/**
 * 网络慢不慢（BEHAVIOR-SPEC 第 53 节），纯 Java，每秒喂一次拥塞控制的现有数据，只读、不影响它。
 *
 * <p>最近 {@link #WINDOW} 秒里有 {@link #BAD} 秒以上「吃力」就算慢。一秒吃力 = 下面任意一条：
 * <ul>
 *   <li>正在拥塞、这一秒里拥塞过，或积压超过拥塞控制自己的下调门槛（观影 250ms、跟手 150ms，加往返）；</li>
 *   <li>目标码率被压到这个模式上限的一半以下，而且链路真的用满了。画面不动时发得少，码率低也不卡，不算。</li>
 * </ul>
 * 一半的来历：720p 的默认码率约是 1080p 的六成，连一半都给不了，1080p 一定吃不消。门槛用真机日志回放定的：
 * 普通的网络抖动 2～9 秒就恢复，真慢的两段各约 30 秒以上（SlowNetReplayTest）。
 * 不看往返时延：真慢的时候它也只有 5ms 左右（取的是窗口最小值，排队的样本被滤掉了），而且它高的时候降清晰度也没用。
 */
final class SlowNetJudge {
    static final int WINDOW = 20;
    static final int BAD = 12;
    /** 刚连上（含断线重连、换电视）、刚换模式 / 清晰度 / 能力之后，这么久不算。 */
    static final long WARMUP_MS = 15_000;
    static final double RATE_FRACTION = 0.5;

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

        Sample(String mode, int bitrate, int maxBitrate, long sendBps, boolean audio, long delayMs, long rttMs,
               boolean congested, long congestionEvents) {
            this.mode = mode;
            this.bitrate = bitrate;
            this.maxBitrate = maxBitrate;
            this.sendBps = sendBps;
            this.audio = audio;
            this.delayMs = delayMs;
            this.rttMs = rttMs;
            this.congested = congested;
            this.congestionEvents = congestionEvents;
        }
    }

    private final boolean[] ring = new boolean[WINDOW];
    private int next;
    private int bad;
    private long quietUntilMs;
    private long lastEvents = -1;

    /** 重新开始算（连上、换模式、换清晰度时）。 */
    void reset(long nowMs) {
        java.util.Arrays.fill(ring, false);
        bad = 0;
        lastEvents = -1;
        quietUntilMs = nowMs + WARMUP_MS;
    }

    void tick(long nowMs, Sample s) {
        boolean newEvent = lastEvents >= 0 && s.congestionEvents > lastEvents;
        lastEvents = s.congestionEvents;
        if (nowMs < quietUntilMs) return;
        boolean b = newEvent || struggling(s);
        if (ring[next]) bad--;
        ring[next] = b;
        if (b) bad++;
        next = (next + 1) % WINDOW;
    }

    static boolean struggling(Sample s) {
        long limit = Protocol.MODE_QUALITY.equals(s.mode)
                ? CongestionController.Q_DECREASE_MS : CongestionController.LL_CONGEST_MS;
        if (s.congested || s.delayMs > limit + s.rttMs) return true;
        long want = (long) s.bitrate + (s.audio ? CongestionController.AUDIO_BPS : 0);
        boolean full = s.sendBps >= CongestionController.APP_LIMITED_FRACTION * want;
        return full && s.bitrate <= RATE_FRACTION * s.maxBitrate;
    }

    boolean slow() {
        return bad >= BAD;
    }
}
