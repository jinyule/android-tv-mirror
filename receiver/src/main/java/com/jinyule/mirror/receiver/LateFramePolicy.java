package com.jinyule.mirror.receiver;

/**
 * MediaCodec 管线 quality 模式下迟到帧的取舍（只在输出线程里用）。
 *
 * 音频是主时钟，视频迟到超过容忍值就丢，以保持音画同步。但转屏后解码器重建、一下喂进几帧积压时，
 * 接下来一段时间每一帧都略晚于容忍值，旧规则会把它们全部丢掉，画面停住、声音照常；解码慢的电视上停得更久。
 * （.98 实测 1080p30 横竖屏来回切：每次切换丢的帧从 10–27 帧降到 3–12 帧。）所以：
 * - 偶发迟到（连续不超过 {@link #GRACE_DROPS} 帧）照旧丢；
 * - 连续迟到说明整条链路慢了一截，之后的迟到帧照常显示（画面晚几十毫秒，好过冻住），直到有一帧准时；
 * - 迟到太多（超过 {@link #HARD_LATE_US}，多半是队列积压）仍然丢，好尽快追上。
 */
final class LateFramePolicy {
    static final int GRACE_DROPS = 3;
    static final long HARD_LATE_US = 300000L;

    private int consecutiveLate;

    /**
     * @param lateUs 比应显示时刻晚了多少（负数 = 提前）
     * @param lateLimitUs 迟到容忍值
     * @return 这一帧要不要丢
     */
    boolean shouldDrop(long lateUs, long lateLimitUs) {
        if (lateUs <= lateLimitUs) {
            consecutiveLate = 0;
            return false;
        }
        if (consecutiveLate < Integer.MAX_VALUE) consecutiveLate++;
        if (lateUs > HARD_LATE_US) return true;
        return consecutiveLate <= GRACE_DROPS;
    }

    /** 正处在「连续迟到、照常显示」状态（日志用）。 */
    boolean showingLate() {
        return consecutiveLate > GRACE_DROPS;
    }

    void reset() {
        consecutiveLate = 0;
    }
}
