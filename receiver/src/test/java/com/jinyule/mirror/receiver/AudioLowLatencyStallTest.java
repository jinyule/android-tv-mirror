package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * low_latency 下网络一停一停（每 3 秒一次）：用接近真实 AudioTrack 的假输出（{@link AudioRealClockTest.HalSink}，
 * 每 85ms 整块取走 4096 帧）按实时跑整条声音管线，数欠载几次、切补几次。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 21)
public class AudioLowLatencyStallTest {
    private AudioPipeline pipeline;
    private Stats stats;
    private final List<CountingSink> sinks = new CopyOnWriteArrayList<>();
    private volatile boolean quality;
    private long t0;
    private int next;

    /** 数欠载：该取满一个周期却不够，连着的几个周期算一次。 */
    static final class CountingSink implements AudioSink {
        private final AudioRealClockTest.HalSink in = new AudioRealClockTest.HalSink();
        @Override public void play() { in.play(); }
        @Override public void pause() { in.pause(); }
        @Override public void flush() { in.flush(); }
        @Override public void release() { in.release(); }
        @Override public int write(byte[] b, int off, int len) {
            return in.write(b, off, len);
        }
        @Override public long headFrames() { return in.headFrames(); }
        @Override public boolean timestamp(long[] out) { return in.timestamp(out); }
        @Override public int bufferFrames() { return in.bufferFrames(); }
        @Override public long halLatencyUs() { return in.halLatencyUs(); }
        int underruns() { return in.underruns(); }
    }

    @After
    public void tearDown() {
        if (pipeline != null) pipeline.stop();
    }

    private void start() {
        PlayoutClock clock = new PlayoutClock();
        long now = Protocol.nowUs();
        clock.addPong(now, now, now, now);
        stats = new Stats();
        AudioPipeline.Host host = new AudioPipeline.Host() {
            @Override public boolean isQualityMode() { return quality; }
            @Override public boolean audioIsMasterClock() { return false; }
            @Override public void onAudioPlaying() {}
        };
        pipeline = new AudioPipeline(host, stats, clock, null, (rate, ch) -> {
            CountingSink s = new CountingSink();
            sinks.add(s);
            return s;
        });
        pipeline.start();
        t0 = Protocol.nowUs();
    }

    /** 送到 untilMs；从 fromMs 起每 3 秒，最后 stallMs 里采的声音憋到这 3 秒结束才一口气到。 */
    private void feed(long untilMs, long fromMs, long stallMs) throws InterruptedException {
        for (; next * 10L < untilMs; next++) {
            long pts = next * 10L;
            long at = pts;
            if (stallMs > 0 && pts >= fromMs) {
                long k = (pts - fromMs) % 3000;
                if (k >= 3000 - stallMs) at = pts - k + 3000;
            }
            long wait = t0 + at * 1000L - Protocol.nowUs();
            if (wait > 0) Thread.sleep(wait / 1000, (int) (wait % 1000) * 1000);
            pipeline.enqueue(sine(t0 + pts * 1000L));
        }
    }

    private static Message sine(long ptsUs) {
        byte[] pcm = new byte[480 * 4];
        for (int i = 0; i < 480; i++) {
            short v = (short) (5000 * Math.sin(2 * Math.PI * 440 * (ptsUs / 1e6 + i / 48000.0)));
            pcm[4 * i] = pcm[4 * i + 2] = (byte) v;
            pcm[4 * i + 1] = pcm[4 * i + 3] = (byte) (v >> 8);
        }
        return new Message(Protocol.AUDIO_DATA, 0, ptsUs, pcm);
    }

    /** 声音断了几次（断太久会重建输出，那之前旧输出也已经欠载，不另算）。 */
    private int breaks() {
        int n = 0;
        for (CountingSink s : sinks) n += s.underruns();
        return n;
    }

    /** 先正常 2 秒，再停 4 次；返回每次停顿断了几次。 */
    private int[] stalls(long ms) throws Exception {
        start();
        feed(2000, 0, 0);
        assertEquals(0, breaks());
        assertEquals(200, stats.audioTargetMs);
        long jumps = stats.audioJumps.get();
        int[] out = new int[4];
        int before = 0;
        for (int i = 0; i < 4; i++) {
            feed(5000 + 3000L * i + 600, 2000, ms);
            out[i] = breaks() - before;
            before += out[i];
        }
        assertEquals("断过以后不再切、不再补", jumps, stats.audioJumps.get());
        assertEquals("不整段丢", 0, stats.audioBacklogDrops.get());
        assertTrue("加深了", stats.audioDeepMs > 0);
        assertTrue("目标封顶 500，实际 " + stats.audioTargetMs, stats.audioTargetMs <= 500);
        return out;
    }

    @Test
    public void stall200BreaksOnlyTwice() throws Exception {
        int[] n = stalls(200);
        assertTrue("一次停顿最多一处接缝：" + Arrays.toString(n), n[0] <= 1 && n[1] <= 1);
        assertEquals("加深以后不再断：" + Arrays.toString(n), 0, n[2] + n[3]);
    }

    /** 停 350：5.0 电视一个周期 85ms，封顶 500 盖得住大半，偶尔还差一点。 */
    @Test
    public void stall350AlmostCovered() throws Exception {
        int[] n = stalls(350);
        for (int x : n) assertTrue("一次停顿最多一处接缝：" + Arrays.toString(n), x <= 1);
        assertTrue("加深以后最多再断一次：" + Arrays.toString(n), n[2] + n[3] <= 1);
    }

    /** 停 500：封顶 500 盖不住，但一次停顿只有一处接缝，不再切了又补。 */
    @Test
    public void stall500HasOneSeamEach() throws Exception {
        int[] n = stalls(500);
        for (int x : n) assertTrue("一次停顿最多一处接缝：" + Arrays.toString(n), x <= 1);
    }

    /** 加深着切到 quality：不切、不断，慢慢追回那边的目标。 */
    @Test
    public void switchToQualityWhileDeepIsSmooth() throws Exception {
        start();
        feed(8600, 2000, 300);
        assertTrue(stats.audioDeepMs > 0);
        int breaks = breaks();
        long jumps = stats.audioJumps.get();
        int from = stats.audioLatencyMs;
        quality = true;
        feed(12600, 0, 0);
        assertEquals("不断", breaks, breaks());
        assertEquals("不切不补", jumps, stats.audioJumps.get());
        assertEquals(0, stats.audioDeepMs);
        assertEquals(220, stats.audioTargetMs);
        assertTrue("4 秒最多追回 80ms：" + from + " → " + stats.audioLatencyMs, from - stats.audioLatencyMs < 110);
        assertTrue("在追：" + from + " → " + stats.audioLatencyMs, from - stats.audioLatencyMs > 30);
    }

    /** 加深着手机那边真断了（采集时刻也断开）：清干净，回到平常的目标。 */
    @Test
    public void realGapForgetsTheDepth() throws Exception {
        start();
        feed(8600, 2000, 250);
        assertTrue(stats.audioDeepMs > 0);
        next += 200; // 2 秒没有采声音
        feed(12600, 0, 0);
        assertEquals(0, stats.audioDeepMs);
        assertEquals(200, stats.audioTargetMs);
        assertTrue("延迟回到 200 上下，实际 " + stats.audioLatencyMs, Math.abs(stats.audioLatencyMs - 200) <= 40);
    }

    /** 视频对齐用的声音延迟：没加深时原样；加深以后按平常的目标算，画面不跟着等。 */
    @Test
    public void videoDoesNotFollowTheDepth() throws Exception {
        start();
        feed(1500, 0, 0);
        assertEquals(203_000L, pipeline.latencyForVideoUs(3000));
        feed(8600, 2000, 300);
        assertTrue(stats.audioDeepMs > 0);
        assertEquals(200_000L, pipeline.latencyForVideoUs(20_000));
        assertTrue(pipeline.targetUs() > 350_000L);
    }
}
