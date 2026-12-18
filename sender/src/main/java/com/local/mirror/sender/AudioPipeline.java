package com.local.mirror.sender;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Protocol;

/**
 * 系统声音采集：{@link PcmSource}（默认 AudioPlaybackCapture）→ PCM s16le 48k 立体声，每 10ms（1920 字节）一块。
 * 时间戳用来源给的采集时刻映射（MONOTONIC）推算每块首个采样的采集时刻，和视频同一个时钟域。
 * 本类不依赖 Android（来源由接口提供），可以在 JVM 上单测。
 */
final class AudioPipeline implements Runnable, AudioSlot.Capture {
    private static final String TAG = "镜投.音频";
    static final int RATE = 48000;
    static final int CHANNELS = 2;
    static final int BLOCK_FRAMES = RATE / 100;
    static final int BLOCK_BYTES = BLOCK_FRAMES * CHANNELS * 2;

    interface Sink {
        void onAudio(byte[] pcm, long ptsUs);
    }

    private final PcmSource source;
    private volatile Sink sink;
    private volatile boolean stopped;
    private Thread thread;

    AudioPipeline(PcmSource source) {
        this.source = source;
    }

    static KeyValues format() {
        return new KeyValues().put("encoding", Protocol.AUDIO_PCM_S16LE).put("rate", RATE).put("channels", CHANNELS);
    }

    /** 来源为 null（没有权限或创建失败）时返回 null（只投画面）。 */
    static AudioPipeline create(PcmSource source) {
        return source == null ? null : new AudioPipeline(source);
    }

    @Override
    public void setSink(Sink s) {
        sink = s;
    }

    @Override
    public void start() {
        source.start();
        thread = new Thread(this, "镜投-音频采集");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    /** 停止并释放来源；没启动过也可以调。 */
    @Override
    public void stop() {
        stopped = true;
        if (thread != null) {
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        source.release();
    }

    @Override
    public void run() {
        long[] ts = new long[2];
        long framesRead = 0;
        long lastTsQueryNs = 0;
        boolean haveTs = false;
        while (!stopped) {
            byte[] block = new byte[BLOCK_BYTES];
            int off = 0;
            while (off < BLOCK_BYTES && !stopped) {
                int n = source.read(block, off, BLOCK_BYTES - off);
                if (n < 0) {
                    Log.e(TAG, "读取音频失败: " + n);
                    stopped = true;
                    break;
                }
                off += n;
            }
            if (stopped) break;
            long nowNs = System.nanoTime();
            // 每 200ms 刷新一次时间戳映射
            if (nowNs - lastTsQueryNs > 200_000_000L) {
                haveTs = source.timestamp(ts);
                lastTsQueryNs = nowNs;
            }
            long ptsUs = blockPtsUs(haveTs, ts[0], ts[1], framesRead, nowNs);
            framesRead += BLOCK_FRAMES;
            Sink s = sink;
            if (s != null) s.onAudio(block, ptsUs);
        }
    }

    /**
     * 这一块首个采样的采集时刻（us）：有时间戳映射时按帧位置推算，没有时认为刚读到的这一块在 10ms 前开始采集。
     */
    static long blockPtsUs(boolean haveTs, long tsFramePosition, long tsNanoTime, long framesRead, long nowNs) {
        if (haveTs) return (tsNanoTime + (framesRead - tsFramePosition) * 1_000_000_000L / RATE) / 1000;
        return nowNs / 1000 - 10_000;
    }
}
