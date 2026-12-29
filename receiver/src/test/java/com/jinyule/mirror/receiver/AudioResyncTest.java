package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * DAY2 问题 D：手机那边的采集断了几秒又接上（镜投助手被杀后重启），电视不能先按欠载的旧 track 插一大段静音、
 * 再整段丢：断开超过 {@link AudioPipeline#RESYNC_GAP_US} 后来的第一块当新起点，重建输出、一次垫到目标延迟。
 * 4.4 和 5.0 两个 API 级别都跑。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21})
public class AudioResyncTest {
    private static final int RATE = 48000;
    private static final long HAL_US = 50_000L;

    /**
     * 按实时播放的假输出：新建的 track 要等缓冲（8192 帧）写满才开始放（AudioFlinger 的 FS_FILLING），之后播放头只在
     * 有数据时前进（欠载时停在已写的位置，再来数据接着放），没有 AudioTimestamp。
     */
    static final class RealtimeSink implements AudioSink {
        private final AudioTimeline time;

        RealtimeSink(AudioTimeline time) {
            this.time = time;
        }

        private long written;
        private double head;
        private long lastNs = -1;
        private boolean playing;
        private boolean filled;
        /** 第一次写进来的若干字节里有多少是全零（垫的静音）。 */
        volatile long leadingZeroBytes;
        private boolean seenSound;
        /** 开始放以后这么久内报一个偏早 185ms 的 AudioTimestamp（模拟新 track 头几次时间戳不准）；0 = 从不报。 */
        long bogusTsNs;
        private long playStartNs = -1;
        /** 写不进去（write 返回 0，例如刚建的 track 还没就绪）。 */
        volatile boolean rejectWrites;

        private synchronized void advance() {
            long now = time.nowUs() * 1000L;
            if (!filled && written >= bufferFrames()) filled = true;
            if (playing && filled && lastNs >= 0) head = Math.min(written, head + (now - lastNs) * (double) RATE / 1e9);
            if (playing && filled && playStartNs < 0) playStartNs = now;
            lastNs = now;
        }

        @Override public synchronized void play() {
            advance();
            playing = true;
        }

        @Override public synchronized void pause() {
            advance();
            playing = false;
        }

        @Override public void flush() {}

        @Override public void release() {}

        @Override
        public synchronized int write(byte[] b, int off, int len) {
            advance();
            if (rejectWrites) return 0;
            if (!seenSound) {
                for (int i = off; i < off + len; i++) {
                    if (b[i] != 0) {
                        seenSound = true;
                        break;
                    }
                    leadingZeroBytes++;
                }
            }
            written += len / 4;
            return len;
        }

        @Override public synchronized long headFrames() {
            advance();
            return (long) head;
        }

        @Override public synchronized boolean timestamp(long[] out) {
            advance();
            long now = time.nowUs() * 1000L;
            if (bogusTsNs <= 0 || playStartNs < 0 || now - playStartNs > bogusTsNs || head < 1) return false;
            // 播放头 head 处的采样「在 100ms 前就放过了」，而实际还要等 HAL 的 50ms：偏早 150ms
            out[0] = (long) head;
            out[1] = now - 100_000_000L;
            return true;
        }

        synchronized boolean seenSound() {
            return seenSound;
        }

        @Override public int bufferFrames() {
            return 8192;
        }

        @Override public long halLatencyUs() {
            return HAL_US;
        }
    }

    private final List<RealtimeSink> sinks = new ArrayList<>();
    private final AudioTimeline time = new AudioTimeline();
    private AudioPipeline pipeline;

    @After
    public void tearDown() {
        if (pipeline != null) time.stop(pipeline);
    }

    private static final AudioPipeline.Host HOST = new AudioPipeline.Host() {
        @Override public boolean isQualityMode() { return false; }
        @Override public boolean audioIsMasterClock() { return false; }
        @Override public void onAudioPlaying() {}
    };

    private static Message chunk(long ptsUs) {
        byte[] pcm = new byte[480 * 4];
        for (int i = 0; i < pcm.length; i += 2) pcm[i] = 40; // 有声音（不是全零）
        return new Message(Protocol.AUDIO_DATA, 0, ptsUs, pcm);
    }

    /** 像手机那样按实时每 10ms 送一块，采集时刻就是送出的时刻。 */
    private void feed(long durationMs) throws InterruptedException {
        long start = time.nowUs();
        for (int i = 0; i * 10L < durationMs; i++) {
            long at = start + i * 10_000L;
            time.until(at);
            pipeline.enqueue(chunk(at));
        }
    }

    private Stats startPipeline(long bogusOnSecondNs) {
        PlayoutClock clock = new PlayoutClock();
        long now = time.nowUs();
        clock.addPong(now, now, now, now);
        Stats stats = new Stats();
        pipeline = new AudioPipeline(HOST, stats, clock, null, (rate, ch) -> {
            RealtimeSink s = new RealtimeSink(time);
            synchronized (sinks) {
                if (!sinks.isEmpty()) s.bogusTsNs = bogusOnSecondNs;
                sinks.add(s);
            }
            return s;
        }, time);
        return stats;
    }

    /** 真机第 3 次杀助手时见过：新 track 刚开始放就报一个偏早的时间戳，按它马上补了 67ms 静音。新起点之后先别测。 */
    @Test
    public void earlyBogusTimestampsAfterRestartDoNotTriggerJumps() throws Exception {
        Stats stats = startPipeline(300_000_000L);
        time.start(pipeline);
        feed(1_000);
        time.sleep(50);
        long jumpsBefore = stats.audioJumps.get();
        time.sleep(800);
        feed(1_500);
        time.sleep(100);
        assertEquals(1, stats.audioResyncs.get());
        assertEquals("新起点头几次时间戳不准也不跳变", jumpsBefore, stats.audioJumps.get());
        assertTrue("误差已收敛：" + stats.audioErrMs, Math.abs(stats.audioErrMs) < 30);
    }

    @Test
    public void gapAfterCaptureRestartRealignsWithoutInsertThenDrop() throws Exception {
        Stats stats = startPipeline(0);
        time.start(pipeline);
        feed(1_500);
        time.sleep(50);
        long jumpsBefore = stats.audioJumps.get();
        long insertedBefore = stats.audioFramesInserted.get();
        // 助手被杀：声音断 1.2 秒
        time.sleep(1_200);
        feed(1_500);
        time.sleep(100);

        assertEquals("新起点之后不再靠跳变插静音（修前这里会先补上一大段）", jumpsBefore, stats.audioJumps.get());
        assertEquals("断开后按新起点重新对齐一次", 1, stats.audioResyncs.get());
        assertEquals("重建了输出", 2, sinks.size());
        assertEquals("也不会整段丢积压", 0, stats.audioBacklogDrops.get());
        // 新 track 要写满缓冲才放：垫一整个缓冲（8192 帧 ≈ 170ms）让它马上放，比目标多出来的约 20ms 从新声音开头整块跳过
        long padMs = sinks.get(1).leadingZeroBytes / 4 * 1000 / RATE;
        assertTrue("垫了 " + padMs + "ms", padMs >= 165 && padMs <= 180);
        long insertedMs = (stats.audioFramesInserted.get() - insertedBefore) * 1000 / RATE;
        assertTrue("新起点之后净插 " + insertedMs + "ms，应该基本就是垫的那段", insertedMs <= padMs + 30);
        assertTrue("误差已收敛：" + stats.audioErrMs, Math.abs(stats.audioErrMs) < 30);
    }

    /**
     * DAY2 检视 Minor 4：「已接上手机的声音」要在第一块真声音写出去时才回调，新起点垫的静音不算。这里第一个 track 写不进去
     * （还没回调过），断开 600ms 后新起点先垫一整个缓冲的静音：修前垫静音时就回调了（那时 track 里只有零）。
     */
    @Test
    public void playingCallbackWaitsForRealSoundNotResyncPadding() throws Exception {
        PlayoutClock clock = new PlayoutClock();
        long now = time.nowUs();
        clock.addPong(now, now, now, now);
        Stats stats = new Stats();
        List<Boolean> soundAtCallback = new ArrayList<>();
        AudioPipeline.Host host = new AudioPipeline.Host() {
            @Override public boolean isQualityMode() { return false; }
            @Override public boolean audioIsMasterClock() { return false; }

            @Override
            public void onAudioPlaying() {
                RealtimeSink s;
                synchronized (sinks) {
                    s = sinks.get(sinks.size() - 1);
                }
                synchronized (soundAtCallback) {
                    soundAtCallback.add(s.seenSound());
                }
            }
        };
        pipeline = new AudioPipeline(host, stats, clock, null, (rate, ch) -> {
            RealtimeSink s = new RealtimeSink(time);
            synchronized (sinks) {
                s.rejectWrites = sinks.isEmpty();
                sinks.add(s);
            }
            return s;
        }, time);
        time.start(pipeline);
        feed(300);
        time.sleep(600);
        synchronized (soundAtCallback) {
            assertTrue("第一个 track 什么都没写进去：还没回调", soundAtCallback.isEmpty());
        }
        feed(800);
        time.sleep(100);
        assertEquals(1, stats.audioResyncs.get());
        assertEquals(2, sinks.size());
        assertTrue("新起点垫了静音", sinks.get(1).leadingZeroBytes > 0);
        synchronized (soundAtCallback) {
            assertEquals("只回调一次", 1, soundAtCallback.size());
            assertTrue("回调时真声音已经写进去了（不是只有垫的静音）", soundAtCallback.get(0));
        }
    }
}
