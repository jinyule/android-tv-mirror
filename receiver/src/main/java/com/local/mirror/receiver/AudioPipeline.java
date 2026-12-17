package com.local.mirror.receiver;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Process;
import android.util.Log;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Message;
import com.local.mirror.proto.Protocol;

import java.lang.reflect.Method;

/**
 * 音频管线：队列 → 播放线程 → AudioTrack（PCM 16bit）。
 *
 * - low_latency：最小缓冲；首次填满后 AudioTrack 里待播超过 100ms 或队列积压就丢块。
 * - quality：每块的名义播放时刻 = pts - offset + playoutDelay；按 AudioTimestamp 估计实际听到的时刻，
 *   偏差超过 ±40ms 时丢块或插 10ms 静音纠正；实际听到时刻回报给 {@link PlayoutClock}，视频以它为主时钟。
 */
final class AudioPipeline {
    private static final String TAG = "MirrorAudio";
    private static final long LOW_LATENCY_MAX_PENDING_US = 100000L;
    private static final long SYNC_TOLERANCE_US = 40000L;
    private static final long CHUNK_US = 10000L;

    interface Host {
        /** 音频是否按 quality 策略（按播放时刻对齐）播放；视频层管线下始终按低延迟策略。 */
        boolean audioQualityMode();
    }

    private static final class Format {
        final boolean supported;
        final int rate;
        final int channels;

        Format(boolean supported, int rate, int channels) {
            this.supported = supported;
            this.rate = rate;
            this.channels = channels;
        }
    }

    private final Host host;
    private final Stats stats;
    private final PlayoutClock clock;
    private final FrameQueue queue = new FrameQueue(300);
    private volatile boolean running;
    private Thread thread;

    // 只在播放线程访问
    private Format format;
    private AudioTrack track;
    private boolean trackQuality;
    private boolean started;
    private long written;
    private int bytesPerFrame;
    private int bufferFrames;
    private long halLatencyUs = 50000L;
    private long lowLatencyMaxPendingUs = LOW_LATENCY_MAX_PENDING_US;
    private byte[] silence;
    private final AudioTimestamp ts = new AudioTimestamp();

    AudioPipeline(Host host, Stats stats, PlayoutClock clock) {
        this.host = host;
        this.stats = stats;
        this.clock = clock;
    }

    void start() {
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "镜投-音频");
        thread.start();
    }

    void stop() {
        running = false;
        queue.wakeAll();
        AudioTrack t = track;
        if (t != null) {
            try {
                t.pause();
            } catch (Exception ignored) {
            }
        }
        if (thread != null) {
            try {
                thread.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        queue.clear();
    }

    int queueSize() {
        return queue.size();
    }

    // ---------------- 读线程调用 ----------------

    void onFormat(KeyValues kv) {
        String enc = kv.get("encoding", Protocol.AUDIO_PCM_S16LE);
        int rate = kv.getInt("rate", 48000);
        int ch = kv.getInt("channels", 2);
        boolean ok = Protocol.AUDIO_PCM_S16LE.equals(enc) && rate >= 8000 && rate <= 96000 && (ch == 1 || ch == 2);
        Log.i(TAG, "AUDIO_FORMAT " + kv + (ok ? "" : "（不支持，忽略音频）"));
        offer(new Format(ok, rate, ch));
    }

    void enqueue(Message m) {
        stats.audioChunks.incrementAndGet();
        offer(m);
    }

    private void offer(Object o) {
        if (queue.put(o)) return;
        int n = queue.dropAllFrames();
        stats.audioDropped.addAndGet(n);
        Log.w(TAG, "音频队列满，丢 " + n + " 块");
        queue.put(o);
    }

    // ---------------- 播放线程 ----------------

    private void loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        try {
            while (running) {
                Object o;
                try {
                    o = queue.poll(100);
                } catch (InterruptedException e) {
                    break;
                }
                if (o == null) {
                    if (started && trackQuality) {
                        // 断流：下次来数据时重新按播放时刻对齐
                        Log.i(TAG, "音频断流，重新对齐");
                        resetTrack();
                    }
                    continue;
                }
                if (o instanceof Format) {
                    format = (Format) o;
                    releaseTrack();
                    continue;
                }
                Message m = (Message) o;
                if (format == null) format = new Format(true, 48000, 2);
                if (!format.supported) {
                    stats.audioDropped.incrementAndGet();
                    continue;
                }
                boolean quality = host.audioQualityMode() && clock.hasOffset();
                if (track == null || quality != trackQuality) {
                    releaseTrack();
                    if (!createTrack(quality)) {
                        stats.audioDropped.incrementAndGet();
                        sleepQuietly(200);
                        continue;
                    }
                }
                if (quality) playQuality(m);
                else playLowLatency(m);
                stats.audioHeadFrames = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
            }
        } catch (Exception e) {
            Log.e(TAG, "音频线程出错", e);
        } finally {
            releaseTrack();
        }
    }

    private boolean createTrack(boolean quality) {
        int chMask = format.channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int min = AudioTrack.getMinBufferSize(format.rate, chMask, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) {
            Log.e(TAG, "getMinBufferSize 失败 " + min);
            return false;
        }
        bytesPerFrame = 2 * format.channels;
        int want = quality ? format.rate / 10 * bytesPerFrame : min; // quality 至少 100ms
        int size = Math.max(min, want);
        try {
            track = new AudioTrack(AudioManager.STREAM_MUSIC, format.rate, chMask,
                    AudioFormat.ENCODING_PCM_16BIT, size, AudioTrack.MODE_STREAM);
        } catch (Exception e) {
            Log.e(TAG, "创建 AudioTrack 失败", e);
            track = null;
            return false;
        }
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "AudioTrack 未初始化");
            track.release();
            track = null;
            return false;
        }
        trackQuality = quality;
        bufferFrames = size / bytesPerFrame;
        silence = new byte[(int) (format.rate * CHUNK_US / 1000000L) * bytesPerFrame];
        halLatencyUs = estimateHalLatencyUs(track, bufferFrames, format.rate);
        // low_latency 下 track 里最多积压多少：默认 80ms；可用 debug.mirror.audio_pending_ms 调试
        long dbg = parseLong(VideoPipeline.sysProp("debug.mirror.audio_pending_ms"), -1);
        lowLatencyMaxPendingUs = dbg > 0 ? dbg * 1000L : LOW_LATENCY_MAX_PENDING_US;
        started = false;
        written = 0;
        Log.i(TAG, "AudioTrack 已创建 " + (quality ? "quality" : "low_latency") + " rate=" + format.rate
                + " ch=" + format.channels + " 缓冲=" + size + "B(min " + min + ") 输出延迟估计="
                + halLatencyUs / 1000 + "ms");
        return true;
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

    private void releaseTrack() {
        if (track != null) {
            try {
                track.pause();
                track.flush();
            } catch (Exception ignored) {
            }
            track.release();
            track = null;
        }
        started = false;
        written = 0;
        clock.clearAudioMap();
    }

    private void resetTrack() {
        try {
            track.pause();
            track.flush();
        } catch (Exception ignored) {
        }
        started = false;
        written = 0;
        clock.clearAudioMap();
    }

    private int framesOf(Message m) {
        return m.length / bytesPerFrame;
    }

    private void write(byte[] data, int off, int len) {
        int done = 0;
        while (done < len && running) {
            int n = track.write(data, off + done, len - done);
            if (n <= 0) break;
            done += n;
        }
        written += done / bytesPerFrame;
    }

    private void playLowLatency(Message m) {
        // 队列积压：只保留最近 3 块
        while (queue.size() > 3) {
            Object o;
            try {
                o = queue.poll(0);
            } catch (InterruptedException e) {
                return;
            }
            if (o instanceof Message) {
                stats.audioDropped.incrementAndGet();
            } else if (o instanceof Format) {
                format = (Format) o;
                releaseTrack();
                return;
            }
        }
        if (!started) {
            track.play();
            started = true;
        }
        long head = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
        long pendingUs = (written - head) * 1000000L / format.rate;
        // AudioFlinger 要等 track 缓冲第一次填满才开始播放（本机最小缓冲约 170ms），
        // 所以播放头动起来之前允许填满整个缓冲，之后再压到 lowLatencyMaxPendingUs
        long maxPendingUs = head == 0
                ? bufferFrames * 1000000L / format.rate + 20000L
                : lowLatencyMaxPendingUs;
        if (pendingUs > maxPendingUs) {
            stats.audioDropped.incrementAndGet();
            return;
        }
        long now = Protocol.nowUs();
        long hear = now + pendingUs + halLatencyUs;
        write(m.payload, m.offset, m.length - m.length % bytesPerFrame);
        if (clock.hasOffset()) {
            stats.audioLatencyMs = (int) ((hear - clock.senderToLocal(m.ptsUs)) / 1000L);
        }
    }

    private void playQuality(Message m) {
        long pts = m.ptsUs;
        long target = clock.nominalPlayoutLocalUs(pts);
        long now = Protocol.nowUs();
        if (!started) {
            if (target - now < -SYNC_TOLERANCE_US) {
                stats.audioDropped.incrementAndGet(); // 已经迟了，丢掉直到赶上
                return;
            }
            long wakeAt = target - halLatencyUs;
            while (running && host.audioQualityMode() && Protocol.nowUs() < wakeAt) {
                sleepQuietly(Math.min(20, (wakeAt - Protocol.nowUs()) / 1000L + 1));
            }
            track.play();
            started = true;
            long hear = Protocol.nowUs() + halLatencyUs;
            write(m.payload, m.offset, m.length - m.length % bytesPerFrame);
            clock.setAudioMap(hear - pts, Protocol.nowUs());
            stats.audioLatencyMs = (int) ((hear - clock.senderToLocal(pts)) / 1000L);
            Log.i(TAG, "quality 音频开始播放，播放延迟=" + clock.playoutDelayUs() / 1000 + "ms");
            return;
        }
        long hear = estimateHearLocal(written, now);
        long err = hear - target;
        if (err > SYNC_TOLERANCE_US) {
            stats.audioDropped.incrementAndGet();
            return;
        }
        if (err < -SYNC_TOLERANCE_US) {
            int blocks = (int) Math.min((-err) / CHUNK_US, 50);
            for (int i = 0; i < blocks && running; i++) write(silence, 0, silence.length);
            stats.audioSilenceInserted.addAndGet(blocks);
            hear += blocks * CHUNK_US;
        }
        write(m.payload, m.offset, m.length - m.length % bytesPerFrame);
        long after = Protocol.nowUs();
        clock.setAudioMap(hear - pts, after);
        stats.audioLatencyMs = (int) ((hear - clock.senderToLocal(pts)) / 1000L);
    }

    /** 估计第 frame 个采样（自 play 起）被听到的本机时刻（微秒）。 */
    private long estimateHearLocal(long frame, long nowUs) {
        try {
            if (track.getTimestamp(ts) && ts.framePosition > 0) {
                long tsUs = ts.nanoTime / 1000L;
                if (nowUs - tsUs < 1000000L) {
                    return tsUs + (frame - ts.framePosition) * 1000000L / format.rate;
                }
            }
        } catch (Exception ignored) {
        }
        long head = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
        return nowUs + (frame - head) * 1000000L / format.rate + halLatencyUs;
    }

    private static long parseLong(String s, long def) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
