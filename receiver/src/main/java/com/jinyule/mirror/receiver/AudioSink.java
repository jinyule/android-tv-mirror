package com.jinyule.mirror.receiver;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * 音频输出（PCM 16bit）的最小接口。正式实现是 {@link AudioTrackSink}；JVM 单测里换成假的，
 * 这样 {@link AudioPipeline} 的线程/重建/纠偏逻辑可以在不连电视的情况下测。
 */
interface AudioSink {
    /** 创建输出；失败返回 null。 */
    interface Factory {
        AudioSink create(int rate, int channels);
    }

    void play();

    void pause();

    void flush();

    void release();

    /** 阻塞写；返回写入字节数，出错返回负数（AudioTrack 的错误码）。 */
    int write(byte[] b, int off, int len);

    /** 播放头位置（帧，无符号 32 位）。 */
    long headFrames();

    /** 取 AudioTimestamp：成功时 out[0] = framePosition、out[1] = nanoTime。 */
    boolean timestamp(long[] out);

    /** 缓冲大小（帧）。 */
    int bufferFrames();

    /** 缓冲之外的混音器/HAL 延迟估计（微秒）。 */
    long halLatencyUs();

    /** 基于 AudioTrack（STREAM_MUSIC，最小缓冲）。 */
    final class AudioTrackSink implements AudioSink {
        private static final String TAG = "MirrorAudio";

        static final Factory FACTORY = new Factory() {
            @Override
            public AudioSink create(int rate, int channels) {
                return AudioTrackSink.create(rate, channels);
            }
        };

        private final AudioTrack track;
        private final int bufferFrames;
        private final long halLatencyUs;
        private final AudioTimestamp ts = new AudioTimestamp();

        private AudioTrackSink(AudioTrack track, int bufferFrames, long halLatencyUs) {
            this.track = track;
            this.bufferFrames = bufferFrames;
            this.halLatencyUs = halLatencyUs;
        }

        static AudioSink create(int rate, int channels) {
            int chMask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int min = AudioTrack.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) {
                Log.e(TAG, "getMinBufferSize 失败 " + min);
                return null;
            }
            AudioTrack t;
            try {
                t = new AudioTrack(AudioManager.STREAM_MUSIC, rate, chMask,
                        AudioFormat.ENCODING_PCM_16BIT, min, AudioTrack.MODE_STREAM);
            } catch (Exception e) {
                Log.e(TAG, "创建 AudioTrack 失败", e);
                return null;
            }
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                Log.e(TAG, "AudioTrack 未初始化");
                t.release();
                return null;
            }
            int frames = min / (2 * channels);
            return new AudioTrackSink(t, frames, estimateHalLatencyUs(t, frames, rate));
        }

        /** 通过隐藏方法 AudioTrack.getLatency()（毫秒，含本 track 缓冲）估计混音器/HAL 延迟。 */
        private static long estimateHalLatencyUs(AudioTrack t, int bufferFrames, int rate) {
            try {
                Method m = AudioTrack.class.getMethod("getLatency");
                int ms = (Integer) m.invoke(t);
                long us = ms * 1000L - bufferFrames * 1000000L / rate;
                if (us >= 0 && us < 500000L) return us;
            } catch (Exception ignored) {
            }
            return 50000L;
        }

        @Override
        public void play() {
            track.play();
        }

        @Override
        public void pause() {
            track.pause();
        }

        @Override
        public void flush() {
            track.flush();
        }

        @Override
        public void release() {
            track.release();
        }

        @Override
        public int write(byte[] b, int off, int len) {
            return track.write(b, off, len);
        }

        @Override
        public long headFrames() {
            return track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
        }

        @Override
        public boolean timestamp(long[] out) {
            if (!track.getTimestamp(ts)) return false;
            out[0] = ts.framePosition;
            out[1] = ts.nanoTime;
            return true;
        }

        @Override
        public int bufferFrames() {
            return bufferFrames;
        }

        @Override
        public long halLatencyUs() {
            return halLatencyUs;
        }
    }
}
