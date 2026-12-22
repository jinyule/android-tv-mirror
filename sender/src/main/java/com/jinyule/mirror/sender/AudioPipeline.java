package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Protocol;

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

    /**
     * 持续静音诊断（DAY-audio-silent）：采到的 PCM 连续全零、但系统里有媒体声音在播放时记一条日志。
     * 真机实测（OriginOS 6）：注册采集策略时已经在播的播放器不会被采进来，要等它暂停再继续；重建 AudioRecord
     * 也一样（反而会让本来采得到的播放器变成采不到），所以这里只记录、不重建。
     */
    interface SilenceGuard {
        /** 此刻系统里有没有媒体声音在播放。在采集线程上调用。 */
        boolean othersPlaying();

        /** 每段「有媒体在播却持续全零」记一次警告时调用（A34 自动暂停 / 播放）。在采集线程上调用，不要阻塞。 */
        default void onSilentWhilePlaying() {
        }
    }

    /** 「有媒体在播」期间连续多少帧全零才算持续静音（3 秒）。 */
    static final long SILENT_FRAMES = RATE * 3L;
    /** 静音期间每隔多少帧问一次有没有媒体在播（1 秒）。 */
    static final long POLL_FRAMES = RATE;

    private final PcmSource source;
    private final SilenceGuard guard;
    private volatile int silentAlerts;
    private volatile Sink sink;
    private volatile boolean stopped;
    private Thread thread;
    /** debug 构建的电平日志（每 2 秒一条峰值 / RMS），用来不靠耳朵判断采到的是不是静音。 */
    private volatile boolean levelLog;

    AudioPipeline(PcmSource source) {
        this(source, null);
    }

    AudioPipeline(PcmSource source, SilenceGuard guard) {
        this.source = source;
        this.guard = guard;
    }

    static KeyValues format() {
        return new KeyValues().put("encoding", Protocol.AUDIO_PCM_S16LE).put("rate", RATE).put("channels", CHANNELS);
    }

    /** 来源为 null（没有权限或创建失败）时返回 null（只投画面）。 */
    static AudioPipeline create(PcmSource source) {
        return create(source, null);
    }

    static AudioPipeline create(PcmSource source, SilenceGuard guard) {
        return source == null ? null : new AudioPipeline(source, guard);
    }

    /** 记过几次「持续静音但有媒体在播」（测试用）。 */
    int silentAlerts() {
        return silentAlerts;
    }

    void setLevelLog(boolean on) {
        levelLog = on;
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
        LevelMeter meter = new LevelMeter(RATE * 2L);
        long silentPlayingFrames = 0;
        long framesToPoll = 0;
        boolean playing = false;
        boolean episodeAlerted = false;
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
            if (levelLog) {
                String line = meter.add(block, BLOCK_BYTES);
                if (line != null) Log.i(TAG, line);
            }
            Sink s = sink;
            if (s != null) s.onAudio(block, ptsUs);
            if (guard != null) {
                if (!allZero(block)) {
                    // 采到声音：这段静音结束，下一段静音再记
                    silentPlayingFrames = 0;
                    framesToPoll = 0;
                    episodeAlerted = false;
                } else {
                    if (framesToPoll <= 0) {
                        playing = guard.othersPlaying();
                        framesToPoll = POLL_FRAMES;
                    }
                    framesToPoll -= BLOCK_FRAMES;
                    // 只累计「有媒体在播」的静音：刚开始投、App 还没开始放的那几秒不算
                    silentPlayingFrames = playing ? silentPlayingFrames + BLOCK_FRAMES : 0;
                    if (silentPlayingFrames >= SILENT_FRAMES && !episodeAlerted) {
                        episodeAlerted = true;
                        silentAlerts++;
                        Log.w(TAG, "采到的声音连续 " + (SILENT_FRAMES / RATE)
                                + " 秒全是静音，但有媒体声音在播放（开始投屏前就在播的 App 要暂停再继续才会被采到，也可能是 App 自己静音）");
                        guard.onSilentWhilePlaying();
                    }
                }
            }
        }
    }

    static boolean allZero(byte[] pcm) {
        for (byte b : pcm) {
            if (b != 0) return false;
        }
        return true;
    }

    /**
     * 这一块首个采样的采集时刻（us）：有时间戳映射时按帧位置推算，没有时认为刚读到的这一块在 10ms 前开始采集。
     */
    static long blockPtsUs(boolean haveTs, long tsFramePosition, long tsNanoTime, long framesRead, long nowNs) {
        if (haveTs) return (tsNanoTime + (framesRead - tsFramePosition) * 1_000_000_000L / RATE) / 1000;
        return nowNs / 1000 - 10_000;
    }

    /** s16le 电平统计：攒够 windowFrames 帧返回一行「电平 峰值=… rms=…」，否则返回 null。 */
    static final class LevelMeter {
        private final long windowFrames;
        private long frames;
        private int peak;
        private double sumSq;
        private long samples;

        LevelMeter(long windowFrames) {
            this.windowFrames = windowFrames;
        }

        String add(byte[] pcm, int len) {
            for (int i = 0; i + 1 < len; i += 2) {
                int v = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
                int a = Math.abs(v);
                if (a > peak) peak = a;
                sumSq += (double) v * v;
                samples++;
            }
            frames += len / (CHANNELS * 2);
            if (frames < windowFrames) return null;
            int rms = samples == 0 ? 0 : (int) Math.round(Math.sqrt(sumSq / samples));
            String line = "电平 峰值=" + peak + " rms=" + rms;
            frames = 0;
            peak = 0;
            sumSq = 0;
            samples = 0;
            return line;
        }
    }
}
