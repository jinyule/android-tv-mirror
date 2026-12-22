package com.jinyule.mirror.sender;

/**
 * 写线程在音频、视频两个队列之间选下一条（DAY2-review2 M1）：音频低延迟、视频不饿死。
 *
 * <p>平常音频优先：音频到了就插到排队的视频前面（DAY2 音画拥塞）。但音频是持续的流，链路比音频码率（约 1.5Mbps）还慢、
 * 或者写一个大关键帧时攒下一串音频时，「有音频就发音频」会让视频（包括 codec config 和关键帧）一直发不出去。
 * 所以视频排着的时候，音频连续插队最多 {@link #AUDIO_BURST_US}（按写线程的时间）或 {@link #AUDIO_BURST_BYTES}，
 * 到了就必须先发一条视频，然后重新计。视频队列里的顺序不变，排在队头的 codec config / 关键帧最晚在音频连续发满一档
 * 之后就发出去，不会被无限推后；拥塞丢不丢仍由 {@link CongestionController} 决定。
 *
 * <p>只在写线程使用（调用方持有队列锁）。
 */
final class MediaScheduler {
    /** 视频排着时音频连续插队最多这么久。 */
    static final long AUDIO_BURST_US = 100_000L;
    /** 视频排着时音频连续插队最多这么多字节（约 330ms 的声音；快链路上一般先到时间档）。 */
    static final long AUDIO_BURST_BYTES = 64L << 10;

    private long streakStartUs = -1;
    private long streakBytes;

    /**
     * 选下一条：返回 true 发音频、false 发视频。至少有一边非空时才调用。
     *
     * @param audioReady 音频队列非空
     * @param videoReady 视频队列非空
     */
    boolean pickAudio(boolean audioReady, boolean videoReady, long nowUs) {
        if (!videoReady) {
            reset();
            return true;
        }
        if (!audioReady) {
            reset();
            return false;
        }
        if (streakStartUs < 0) streakStartUs = nowUs;
        if (streakBytes >= AUDIO_BURST_BYTES || nowUs - streakStartUs >= AUDIO_BURST_US) {
            // 音频连续插队满一档：这次让视频
            reset();
            return false;
        }
        return true;
    }

    /** 选了音频（视频排着时）之后，记下这条的字节数。 */
    void onAudioTaken(long bytes) {
        if (streakStartUs >= 0) streakBytes += bytes;
    }

    private void reset() {
        streakStartUs = -1;
        streakBytes = 0;
    }
}
