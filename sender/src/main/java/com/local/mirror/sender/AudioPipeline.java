package com.local.mirror.sender;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.projection.MediaProjection;
import android.util.Log;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Protocol;

/**
 * 系统声音采集：AudioPlaybackCapture → PCM s16le 48k 立体声，每 10ms（1920 字节）一块。
 * 时间戳用 AudioRecord.getTimestamp(MONOTONIC) 推算每块首个采样的采集时刻，和视频同一个时钟域。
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

    private final AudioRecord record;
    private volatile Sink sink;
    private volatile boolean stopped;
    private Thread thread;

    private AudioPipeline(AudioRecord record) {
        this.record = record;
    }

    static KeyValues format() {
        return new KeyValues().put("encoding", Protocol.AUDIO_PCM_S16LE).put("rate", RATE).put("channels", CHANNELS);
    }

    /** 没有 RECORD_AUDIO 权限或创建失败时返回 null（只投画面）。 */
    @SuppressLint("MissingPermission")
    static AudioPipeline create(Context context, MediaProjection projection) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "没有录音权限，只投画面");
            return null;
        }
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build();
            int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            AudioRecord rec = new AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(min, BLOCK_BYTES * 10))
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                rec.release();
                Log.w(TAG, "AudioRecord 初始化失败，只投画面");
                return null;
            }
            return new AudioPipeline(rec);
        } catch (Exception e) {
            Log.w(TAG, "无法采集系统声音，只投画面", e);
            return null;
        }
    }

    @Override
    public void setSink(Sink s) {
        sink = s;
    }

    @Override
    public void start() {
        record.startRecording();
        thread = new Thread(this, "镜投-音频采集");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    /** 停止并释放 AudioRecord；没启动过也可以调（startRecording 之前 stop() 抛的异常被忽略）。 */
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
        try {
            record.stop();
        } catch (Exception ignored) {
        }
        record.release();
    }

    @Override
    public void run() {
        AudioTimestamp ts = new AudioTimestamp();
        long framesRead = 0;
        long lastTsQueryNs = 0;
        boolean haveTs = false;
        while (!stopped) {
            byte[] block = new byte[BLOCK_BYTES];
            int off = 0;
            while (off < BLOCK_BYTES && !stopped) {
                int n = record.read(block, off, BLOCK_BYTES - off, AudioRecord.READ_BLOCKING);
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
                haveTs = record.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS;
                lastTsQueryNs = nowNs;
            }
            long ptsUs;
            if (haveTs) {
                ptsUs = (ts.nanoTime + (framesRead - ts.framePosition) * 1_000_000_000L / RATE) / 1000;
            } else {
                // 退化：认为刚读到的这一块在 10ms 前开始采集
                ptsUs = nowNs / 1000 - 10_000;
            }
            framesRead += BLOCK_FRAMES;
            Sink s = sink;
            if (s != null) s.onAudio(block, ptsUs);
        }
    }
}
