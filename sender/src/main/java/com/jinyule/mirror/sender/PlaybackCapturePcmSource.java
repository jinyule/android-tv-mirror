package com.jinyule.mirror.sender;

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

/** {@link PcmSource} 的默认实现：AudioPlaybackCapture 采集系统播放的声音（媒体、游戏、未知用途）。 */
final class PlaybackCapturePcmSource implements PcmSource {
    private static final String TAG = "镜投.音频";

    private final AudioRecord record;
    private final AudioTimestamp ts = new AudioTimestamp();

    private PlaybackCapturePcmSource(AudioRecord record) {
        this.record = record;
    }

    /** 没有 RECORD_AUDIO 权限或创建失败时返回 null（只投画面）。 */
    @SuppressLint("MissingPermission")
    static PlaybackCapturePcmSource create(Context context, MediaProjection projection) {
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
                    .setSampleRate(AudioPipeline.RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build();
            int min = AudioRecord.getMinBufferSize(AudioPipeline.RATE, AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            AudioRecord rec = new AudioRecord.Builder()
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(Math.max(min, AudioPipeline.BLOCK_BYTES * 10))
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build();
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                rec.release();
                Log.w(TAG, "AudioRecord 初始化失败，只投画面");
                return null;
            }
            return new PlaybackCapturePcmSource(rec);
        } catch (Exception e) {
            Log.w(TAG, "无法采集系统声音，只投画面", e);
            return null;
        }
    }

    @Override
    public void start() {
        record.startRecording();
    }

    @Override
    public int read(byte[] buf, int off, int len) {
        return record.read(buf, off, len, AudioRecord.READ_BLOCKING);
    }

    @Override
    public boolean timestamp(long[] out) {
        if (record.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS) return false;
        out[0] = ts.framePosition;
        out[1] = ts.nanoTime;
        return true;
    }

    /** 停止并释放 AudioRecord；没启动过也可以调（startRecording 之前 stop() 抛的异常被忽略）。 */
    @Override
    public void release() {
        try {
            record.stop();
        } catch (Exception ignored) {
        }
        record.release();
    }
}
