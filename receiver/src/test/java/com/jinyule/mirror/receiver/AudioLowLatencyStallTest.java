package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.After;
import org.junit.Assume;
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
    private boolean silent;
    private long t0;
    private int next;
    /** 实际最晚一块比设定的多晚了多少毫秒：编译机太忙时会到几十毫秒，那就不是要测的场景了。 */
    private long overslept;
    /** {@link #stalls} 里每次停顿少了多少毫秒声音。 */
    private final long[] missing = new long[4];

    /** 数欠载：该取满一个周期却不够，连着的几个周期算一次。 */
    static final class CountingSink implements AudioSink {
        private final AudioRealClockTest.HalSink in = new AudioRealClockTest.HalSink();
        CountingSink() {
            in.drains = true;
        }

        @Override public void play() { in.play(); }
        @Override public void pause() { in.pause(); }
        @Override public void flush() { in.flush(); }
        @Override public void release() { in.release(); }
        /** 下一次写先卡这么久。 */
        volatile long blockMs;

        @Override public int write(byte[] b, int off, int len) {
            long ms = blockMs;
            blockMs = 0;
            try {
                if (ms > 0) Thread.sleep(ms);
            } catch (InterruptedException e) {
                return 0;
            }
            return in.write(b, off, len);
        }
        @Override public long headFrames() { return in.headFrames(); }
        @Override public boolean timestamp(long[] out) { return in.timestamp(out); }
        @Override public int bufferFrames() { return in.bufferFrames(); }
        @Override public long halLatencyUs() { return in.halLatencyUs(); }
        int underruns() { return in.underruns(); }
        long missingMs() { return in.missingMs(); }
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
            send(pts, at - pts);
        }
    }

    private void send(long pts, long lateMs) throws InterruptedException {
        long wait = t0 + (pts + lateMs) * 1000L - Protocol.nowUs();
        if (wait > 0) Thread.sleep(wait / 1000, (int) (wait % 1000) * 1000);
        overslept = Math.max(overslept, (Protocol.nowUs() - t0) / 1000 - pts - lateMs);
        pipeline.enqueue(silent ? new Message(Protocol.AUDIO_DATA, 0, t0 + pts * 1000L, new byte[480 * 4]) : sine(t0 + pts * 1000L));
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

    private long missingMs() {
        long n = 0;
        for (CountingSink s : sinks) n += s.missingMs();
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
        long gone = missingMs();
        for (int i = 0; i < 4; i++) {
            feed(5000 + 3000L * i + 600, 2000, ms);
            out[i] = breaks() - before;
            before += out[i];
            missing[i] = missingMs() - gone;
            gone += missing[i];
        }
        Assume.assumeTrue("机器太忙，声音比设定的还晚 " + overslept + "ms", overslept <= 15);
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

    /** 停 300：最坏要 300 + 170 + 20 = 490，封顶 500 盖得住，加深以后一次都不断。 */
    @Test
    public void stall300IsCovered() throws Exception {
        int[] n = stalls(300);
        assertTrue("一次停顿最多一处接缝：" + Arrays.toString(n), n[0] <= 1 && n[1] <= 1);
        assertEquals("加深以后不再断：" + Arrays.toString(n), 0, n[2] + n[3]);
    }

    /** 停 350：最坏要 540，封顶 500 差一点；断不断看停顿撞上取数周期的哪一段，断也只断一个周期里的几十毫秒。 */
    @Test
    public void stall350BreaksShort() throws Exception {
        int[] n = stalls(350);
        for (int x : n) assertTrue("一次停顿最多一处接缝：" + Arrays.toString(n), x <= 1);
        assertTrue("后两次断的时长：" + Arrays.toString(missing), missing[2] <= 85 && missing[3] <= 85);
        assertTrue("比没加深时短得多：" + Arrays.toString(missing), missing[2] + missing[3] < missing[0]);
    }

    /** 停 500：封顶 500 盖不住，但一次停顿只有一处接缝，不再切了又补。 */
    @Test
    public void stall500HasOneSeamEach() throws Exception {
        int[] n = stalls(500);
        for (int x : n) assertTrue("一次停顿最多一处接缝：" + Arrays.toString(n), x <= 1);
    }

    /** 网速不够：没有大的停顿，声音一块比一块晚，好了又来。加深以后不再断。 */
    @Test
    public void creepingLatenessAlsoDeepens() throws Exception {
        start();
        feed(3500, 0, 0);
        int[] out = new int[4];
        int before = breaks();
        for (int i = 0; i < 4; i++) {
            long from = next * 10L;
            for (; next * 10L < from + 2500; next++) {
                long k = next * 10L - from;
                // 400ms 里慢慢晚到 200，维持 300ms，再慢慢赶上
                long late = k < 400 ? k / 2 : k < 700 ? 200 : k < 900 ? 900 - k : 0;
                send(next * 10L, late);
            }
            out[i] = breaks() - before;
            before += out[i];
        }
        assertTrue("加深了：" + Arrays.toString(out), stats.audioDeepMs > 0);
        // 正好晚在取数周期的坏位置时，第二次补不够，第三次还会断一小处（七八场里一场）
        assertTrue("第三次最多再断一处：" + Arrays.toString(out), out[2] <= 1);
        assertEquals("第四次不再断：" + Arrays.toString(out), 0, out[3]);
    }

    /** 只来一次的大积压（限速加抖动时录到的样子）：先停一下，接着越来越晚，1.5 秒后追上。等追上了只切一次，不来回切补。 */
    @Test
    public void oneBigBacklogIsCutOnce() throws Exception {
        start();
        feed(4000, 0, 0);
        int breaks = breaks();
        long jumps = stats.audioJumps.get();
        int[] late = {99, 302, 849, 806, 650, 504, 363, 187, 100, 100}; // 每 250ms 一格
        long from = next * 10L;
        for (; next * 10L < from + 250L * (late.length - 1); next++) {
            long k = next * 10L - from;
            int i = (int) (k / 250);
            send(next * 10L, late[i] + (late[i + 1] - late[i]) * (k % 250) / 250);
        }
        feed(from + 5500, 0, 0);
        assertEquals("只切一次", 1, stats.audioJumps.get() - jumps);
        assertEquals("不整段丢", 0, stats.audioBacklogDrops.get());
        assertTrue("断了 " + (breaks() - breaks), breaks() - breaks <= 3);
        assertEquals("只有一次，不加深", 0, stats.audioDeepMs);
        assertTrue("回到 200 上下：" + stats.audioLatencyMs, Math.abs(stats.audioLatencyMs - 200) <= 50);
    }

    /** 电视自己卡住（播放线程被抢），声音是按时到的：不算网络晚到。 */
    @Test
    public void tvStallIsNotLate() throws Exception {
        start();
        for (int i = 0; i < 3; i++) {
            feed(4000 + i * 2500L, 0, 0);
            sinks.get(sinks.size() - 1).blockMs = 400;
        }
        feed(11500, 0, 0);
        assertEquals(0, stats.audioDeepMs);
        assertTrue("最多是平时那条慢规则加的 20：" + stats.audioTargetMs, stats.audioTargetMs <= 220);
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

    /** 苹果端没声音可送时自己补静音，补的静音晚一两百毫秒才到：不是网络晚到，不加深；声音回来也不断。 */
    @Test
    public void lateSilenceIsNotLate() throws Exception {
        start();
        feed(3500, 0, 0);
        silent = true;
        for (int round = 0; round < 2; round++) {
            long from = next * 10L;
            for (; next * 10L < from + 4000; next++) send(next * 10L, 165 + (4 - next % 5) * 10);
        }
        silent = false;
        assertEquals(0, stats.audioDeepMs);
        feed(from(next) + 1500, 0, 0);
        int breaks = breaks();
        feed(from(next) + 2000, 0, 0);
        assertEquals("声音回来以后不断", breaks, breaks());
        assertEquals(0, stats.audioDeepMs);
        assertTrue("回到 200 上下：" + stats.audioLatencyMs, Math.abs(stats.audioLatencyMs - 200) <= 60);
    }

    private static long from(int block) {
        return block * 10L;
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
