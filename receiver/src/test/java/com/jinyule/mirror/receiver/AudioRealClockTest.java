package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * DAY2-review2 M2：用接近真实 AudioTrack 的假输出复现真机 s3（15:38:09）那次晚到。真机：采集时刻连续、到达断开 570ms，
 * 重建输出垫 140ms，随后按旧门槛「音频积压 727/720ms，整段丢弃」两次，又切了一刀。
 *
 * <p>假输出 {@link HalSink} 按本机 AudioFlinger 的样子推进：缓冲 8192 帧，写满了 write 就阻塞；新 track 要等缓冲写满
 * 才开始放；开始放以后每 4096 帧（约 85ms）一个周期整块取走，不够就欠载（取走现有的，播放头停在已写的位置）；
 * AudioTimestamp 只在开始放以后才有，报的是上个周期边界取走的位置和它被听到的时刻（周期边界 + HAL 延迟）。
 * 卡顿后的声音按真机的节奏分几批送到（先 3 块，40ms 后 1 块，再 50ms 后 13 块……），送到的时候播放线程可能正卡在 write 上。
 * 4.4 和 5.0 两个 API 级别都跑。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21})
public class AudioRealClockTest {
    private static final int RATE = 48000;
    private static final long HAL_US = 85_000L;

    /** 接近真实 AudioTrack 的假输出，见类说明。 */
    static final class HalSink implements AudioSink {
        static final int BUFFER = 8192;
        static final int PERIOD = 4096;
        private long written;
        private long consumed;
        private boolean playing;
        private boolean active;
        private long activeNs;
        private long periods;
        /** 上个周期边界：取走前的位置和时刻。 */
        private long tsFrame = -1;
        private long tsNs;
        volatile boolean released;
        /** 欠载了几次（连着的几个周期算一次）。 */
        private int underruns;
        private boolean starving;
        private long missingFrames;
        /**
         * 断声时 HAL 里放空，接上来先多取一个周期把它填满，所以接上来的声音少等一个 HAL 延迟。5.0 真电视实测是这样
         * （按没放空估，接上以后实际延迟每次都浅约 85ms）；老测试照旧按没放空算。
         */
        boolean drains;

        synchronized int underruns() {
            advance();
            return underruns;
        }

        /** 欠载一共少了多少毫秒的声音。 */
        synchronized long missingMs() {
            advance();
            return missingFrames * 1000 / RATE;
        }

        private synchronized void advance() {
            if (!playing) return;
            long now = System.nanoTime();
            if (!active) {
                if (written - consumed < BUFFER) return;
                active = true;
                activeNs = now;
                periods = 0;
            }
            long periodNs = PERIOD * 1_000_000_000L / RATE;
            while (activeNs + periods * periodNs <= now) {
                long at = activeNs + periods * periodNs;
                if (drains && starving && written - consumed >= BUFFER) consumed += PERIOD;
                tsFrame = consumed;
                tsNs = at + HAL_US * 1000L;
                boolean short0 = written - consumed < PERIOD;
                if (short0 && !starving) underruns++;
                starving = short0;
                missingFrames += Math.max(0, PERIOD - (written - consumed));
                consumed += Math.min(PERIOD, written - consumed);
                periods++;
            }
        }

        @Override public synchronized void play() {
            playing = true;
            advance();
        }

        @Override public synchronized void pause() {
            advance();
            playing = false;
        }

        @Override public void flush() {}

        @Override public synchronized void release() {
            released = true;
            notifyAll();
        }

        @Override
        public int write(byte[] b, int off, int len) {
            int frames = len / 4;
            int done = 0;
            while (done < frames) {
                synchronized (this) {
                    if (released) return done * 4;
                    advance();
                    long room = BUFFER - (written - consumed);
                    if (room > 0) {
                        int n = (int) Math.min(room, frames - done);
                        written += n;
                        done += n;
                        continue;
                    }
                    if (!playing) return done * 4;
                }
                try {
                    Thread.sleep(2);
                } catch (InterruptedException e) {
                    return done * 4;
                }
            }
            return len;
        }

        @Override public synchronized long headFrames() {
            advance();
            return consumed;
        }

        @Override public synchronized boolean timestamp(long[] out) {
            advance();
            if (!active || tsFrame < 0) return false;
            out[0] = tsFrame;
            out[1] = tsNs;
            return true;
        }

        @Override public int bufferFrames() {
            return BUFFER;
        }

        @Override public long halLatencyUs() {
            return HAL_US;
        }
    }

    private AudioPipeline pipeline;
    private Stats stats;
    /** 下一块的序号（每块 10ms）。 */
    private int next;

    @After
    public void tearDown() {
        if (pipeline != null) pipeline.stop();
    }

    private PlayoutClock clock;

    private void start(boolean quality) {
        start(quality, false);
    }

    private void start(boolean quality, boolean audioMaster) {
        clock = new PlayoutClock();
        long now = Protocol.nowUs();
        clock.addPong(now, now, now, now);
        stats = new Stats();
        AudioPipeline.Host host = new AudioPipeline.Host() {
            @Override public boolean isQualityMode() { return quality; }
            @Override public boolean audioIsMasterClock() { return audioMaster; }
            @Override public void onAudioPlaying() {}
        };
        pipeline = new AudioPipeline(host, stats, clock, null, (rate, ch) -> new HalSink());
        pipeline.start();
    }

    private static Message chunk(long ptsUs) {
        byte[] pcm = new byte[480 * 4];
        for (int i = 0; i < pcm.length; i += 4) {
            // 440Hz 正弦，约 -16dBFS：有声音，不会被当静音块整块跳过
            short v = (short) Math.round(5000 * Math.sin(2 * Math.PI * 440 * (ptsUs / 1e6 + i / 4.0 / RATE)));
            pcm[i] = (byte) v;
            pcm[i + 1] = (byte) (v >> 8);
            pcm[i + 2] = (byte) v;
            pcm[i + 3] = (byte) (v >> 8);
        }
        return new Message(Protocol.AUDIO_DATA, 0, ptsUs, pcm);
    }

    /**
     * 手机按实时每 10ms 采一块；采集时刻在 [stallFromMs, stallFromMs + stallMs) 里的块卡住，卡顿结束后按 bursts 分批送到：
     * bursts[i] = {相对卡顿结束的毫秒数, 这一批送几块}，余下的块紧接着最后一批按实时补齐。
     */
    private void run(long t0, long untilMs, long stallFromMs, long stallMs, long[][] bursts) throws InterruptedException {
        long stallEnd = stallFromMs + stallMs;
        while (next * 10L < untilMs) {
            long ptsMs = next * 10L;
            long deliverMs = ptsMs;
            if (ptsMs >= stallFromMs && ptsMs < stallEnd + 200) {
                int idx = (int) ((ptsMs - stallFromMs) / 10);
                int acc = 0;
                deliverMs = -1;
                for (long[] b : bursts) {
                    acc += (int) b[1];
                    if (idx < acc) {
                        deliverMs = stallEnd + b[0];
                        break;
                    }
                }
                if (deliverMs < 0) deliverMs = Math.max(ptsMs, stallEnd + bursts[bursts.length - 1][0]);
            }
            long wait = t0 + deliverMs * 1000L - Protocol.nowUs();
            if (wait > 0) Thread.sleep(wait / 1000, (int) (wait % 1000) * 1000);
            pipeline.enqueue(chunk(t0 + ptsMs * 1000L));
            next++;
        }
    }

    /** 真机 s3：到达断开 570ms，之后分几批送到（3 / 1 / 13 / 6 / 其余）。 */
    private static final long[][] S3_BURSTS = {{0, 3}, {40, 1}, {90, 13}, {110, 6}, {120, 40}};

    @Test
    public void qualityLateResyncWithRealClockDoesNotDropBacklog() throws Exception {
        start(true);
        long t0 = Protocol.nowUs();
        run(t0, 1500, Long.MAX_VALUE, 0, new long[][] {{0, 0}});
        Thread.sleep(20);
        long jumpsBefore = stats.audioJumps.get();
        run(t0, 4500, 1500, 570, S3_BURSTS);
        Thread.sleep(50);
        assertEquals("到达断开超过 500ms 照旧重建输出", 1, stats.audioResyncs.get());
        assertEquals("追回期里不整段丢积压（真机 s3 按旧门槛丢了 2 次）", 0, stats.audioBacklogDrops.get());
        assertEquals("晚到超出不多时不另切一刀", jumpsBefore, stats.audioJumps.get());
    }

    /** 晚到 900ms：开头跳过超出 400ms 的部分，之后照样不整段丢、不再另切。 */
    @Test
    public void qualityVeryLateResyncWithRealClockSkipsOnlyOnce() throws Exception {
        start(true);
        long t0 = Protocol.nowUs();
        run(t0, 1500, Long.MAX_VALUE, 0, new long[][] {{0, 0}});
        Thread.sleep(20);
        long jumpsBefore = stats.audioJumps.get();
        run(t0, 4500, 1500, 900, new long[][] {{0, 3}, {40, 1}, {90, 30}, {110, 20}, {120, 60}});
        Thread.sleep(50);
        assertEquals(1, stats.audioResyncs.get());
        assertEquals("追回期里不整段丢积压", 0, stats.audioBacklogDrops.get());
        assertTrue("最多再切一刀，实际 " + (stats.audioJumps.get() - jumpsBefore),
                stats.audioJumps.get() - jumpsBefore <= 1);
    }

    /**
     * DAY2-review2 m2：MediaCodec 管线 quality 下视频以音频为主时钟。晚到 STALL 毫秒、慢慢追回期间视频跟着延后，但比正常目标
     * （220ms）最多晚 400ms；到顶计一次、回落时退出，之后按 2% 变速慢慢追回。修前视频跟着音频延迟一起晚到 400ms 以上。
     */
    @Test
    public void mediaCodecAudioMasterFollowIsCappedAndRecovers() throws Exception {
        start(true, true);
        long t0 = Protocol.nowUs();
        run(t0, 1500, Long.MAX_VALUE, 0, new long[][] {{0, 0}});
        final long[] maxFollow = {0};
        final long[] last = {0};
        final boolean[] stop = {false};
        Thread probe = new Thread(() -> {
            while (!stop[0]) {
                long now = Protocol.nowUs();
                if (clock.audioMasterActive(now)) {
                    long follow = clock.videoPlayoutLocalUs(0, now) - clock.senderToLocal(0);
                    synchronized (maxFollow) {
                        maxFollow[0] = Math.max(maxFollow[0], follow);
                        last[0] = follow;
                    }
                }
                try {
                    Thread.sleep(2);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        probe.start();
        // 晚到 480ms（不到 500ms，不重建输出），卡顿后的声音又分三批、隔 120ms 送到：track 欠载两回，音频延迟高到 700ms 以上
        run(t0, 9000, 1500, 480, new long[][] {{0, 2}, {120, 2}, {240, 60}});
        stop[0] = true;
        probe.join();
        long base = 220_000L;
        assertTrue("视频跟音频延后不超过正常目标 + 400ms，实际最多 " + (maxFollow[0] - base) / 1000 + "ms",
                maxFollow[0] - base <= AvFollowCap.MAX_US + 1_000L);
        assertTrue("到过上限：" + stats.avCapEnters.get(), stats.avCapEnters.get() >= 1);
        assertTrue("追回后退出上限", !stats.avCapped);
        // 有声音时最多 2% 变速（全部 400ms 要约 20 秒）：离开上限后在往回追
        assertTrue("在追回：视频延后降到 370ms 以下，实际 " + (last[0] - base) / 1000 + "ms", last[0] - base < 370_000L);
    }
}
