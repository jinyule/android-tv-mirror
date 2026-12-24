package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.After;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * 停顿之后头几块正好是静音：后面跟着带声音、也晚到了的，要算晚到一次；整段都是静音的（没放东西、暂停、苹果端自己补的静音）
 * 不算，不能白白加深。按实时跑整条声音管线，假输出和 {@link AudioLowLatencyStallTest} 用同一个。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 21)
public class AudioSilentHeadTest {
    private AudioPipeline pipeline;
    private Stats stats;
    private final List<AudioLowLatencyStallTest.CountingSink> sinks = new CopyOnWriteArrayList<>();
    private volatile boolean quality;
    private long t0;
    private int next;
    private long overslept;
    /** 声音平时晚多少毫秒到。 */
    private long usual = 20;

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
            AudioLowLatencyStallTest.CountingSink s = new AudioLowLatencyStallTest.CountingSink();
            sinks.add(s);
            return s;
        });
        pipeline.start();
        t0 = Protocol.nowUs();
    }

    /** 送下一块，比采集晚 lateMs 到。 */
    private void send(long lateMs, boolean silent) throws InterruptedException {
        long pts = next++ * 10L;
        long wait = t0 + (pts + lateMs) * 1000L - Protocol.nowUs();
        if (wait > 0) Thread.sleep(wait / 1000, (int) (wait % 1000) * 1000);
        overslept = Math.max(overslept, (Protocol.nowUs() - t0) / 1000 - pts - lateMs);
        byte[] pcm = new byte[480 * 4];
        for (int i = 0; !silent && i < 480; i++) {
            short v = (short) (5000 * Math.sin(2 * Math.PI * 440 * (pts / 1e3 + i / 48000.0)));
            pcm[4 * i] = pcm[4 * i + 2] = (byte) v;
            pcm[4 * i + 1] = pcm[4 * i + 3] = (byte) (v >> 8);
        }
        pipeline.enqueue(new Message(Protocol.AUDIO_DATA, 0, t0 + pts * 1000L, pcm));
    }

    private void play(long ms) throws InterruptedException {
        for (int end = next + (int) (ms / 10); next < end; ) send(usual, false);
    }

    /** 网络停 ms：这段时间采的声音憋到最后一口气到，头 silentBlocks 块是静音。 */
    private void stall(long ms, int silentBlocks) throws InterruptedException {
        int n = (int) (ms / 10);
        for (int i = 0; i < n; i++) send(usual + (n - i) * 10L, i < silentBlocks);
    }

    /** 苹果端没声音可送：停 300 毫秒，然后每 50 毫秒补一次静音，补到 150 毫秒以前；声音回来时先把缺的补齐，声音本身准时到。 */
    private void applePadding(long ms) throws InterruptedException {
        long from = next * 10L;
        for (long at = from + 300; at < from + ms; at += 50) {
            while (next * 10L < at - 150) send(at - next * 10L, true);
        }
        long back = from + ms;
        while (next * 10L < back) send(back + usual - next * 10L, true);
    }

    private void notTooBusy() {
        Assume.assumeTrue("机器太忙，声音比设定的还晚 " + overslept + "ms", overslept <= 15);
    }

    private long missingMs() {
        long n = 0;
        for (AudioLowLatencyStallTest.CountingSink s : sinks) n += s.missingMs();
        return n;
    }

    /**
     * 停 6 次，每次头 headBlocks 块是静音：和头一块就带声音的一样，第二次就加深，而且按整段停顿的长短加深，不能少算静音头那一截。
     *
     * <p>机器忙的时候声音只会到得更晚，目标只会更深，所以深度直接按最少该有多少比。断没断不数次数：机器卡一下也会断十几毫秒，
     * 数断了多少毫秒——没加深时 4 次停顿至少断 600，少算 40 毫秒的静音头也要断 150 以上。
     */
    private void silentHeads(long stallMs, int headBlocks, long wantTargetMs) throws Exception {
        start();
        play(4000);
        long missing = 0;
        for (int i = 0; i < 6; i++) {
            stall(stallMs, headBlocks);
            play(3000 - stallMs);
            if (i == 0) assertEquals("一次不加深", 0, stats.audioDeepMs);
            if (i == 1) {
                assertTrue("第二次就加深到 " + wantTargetMs + "，实际 " + stats.audioTargetMs, stats.audioTargetMs >= wantTargetMs);
                missing = missingMs();
            }
        }
        notTooBusy();
        missing = missingMs() - missing;
        assertTrue("加深以后同样的停顿不再断，实际又断了 " + missing + "ms", missing < 100);
        assertEquals("不重建输出", 1, sinks.size());
    }

    /** 停 300、平时晚 20、输出端要提前 170、余量 20，一共 510；跟手封顶 500。 */
    @Test
    public void silentHeadCountsLowLatency() throws Exception {
        silentHeads(300, 6, 500);
    }

    @Test
    public void silentHeadCountsQuality() throws Exception {
        quality = true;
        silentHeads(300, 6, 510);
    }

    @Test
    public void longSilentHeadCountsQuality() throws Exception {
        quality = true;
        silentHeads(400, 20, 610);
    }

    /** 一次停顿分两截到：先来 3 块静音，再等 160 毫秒才到其余的，头 3 块还是静音。也要算，深度按两截里最晚的。 */
    private void splitStalls() throws Exception {
        start();
        play(4000);
        for (int i = 0; i < 2; i++) {
            assertEquals("第 " + (i + 1) + " 次之前没有加深", 0, stats.audioDeepMs);
            for (int k = 0; k < 3; k++) send(usual + 300 - k * 10L, true);
            for (int k = 3; k < 46; k++) send(usual + 460 - k * 10L, k < 6);
            play(2500);
        }
        notTooBusy();
        assertTrue("两截里最晚的是 430，要顶到封顶 500，实际 " + stats.audioTargetMs, stats.audioTargetMs >= 500);
    }

    @Test
    public void splitStallCounts() throws Exception {
        splitStalls();
    }

    /** 断 1 秒、手机自己丢 1 秒、隔 0.4 秒又晚一下，4.7 秒后晚 266 毫秒，头一块是静音。 */
    @Test
    public void walkAwayTimelineDeepens() throws Exception {
        quality = true;
        start();
        play(6000);
        for (int i = 0; i < 7; i++) send(1020 - i * 10, i == 0);
        next += 105;
        play(200);
        stall(170, 0);
        play(3900);
        assertEquals("到这里只算一次", 0, stats.audioDeepMs);
        stall(250, 1);
        play(1000);
        notTooBusy();
        assertTrue("25 秒内第二次，要加深", stats.audioDeepMs > 0);
        assertTrue("封顶 620，实际 " + stats.audioTargetMs, stats.audioTargetMs <= 620);
    }

    /**
     * 停 1.3 秒、重建输出以后声音慢慢到（两倍速），头 1.1 秒是静音，带声音的在头一块之后半秒多才到：这时重建出来的输出已经垫到
     * 目标了，不能再拿旧输出写了多少去算还差多少。算错的时候第二次停顿以后一共垫 350（跟手）、
     * 297（观影）毫秒静音、切两刀，对的时候垫 170 出头、最多切一刀；机器忙不忙都是这样，延迟的高低反而看忙不忙。
     */
    private void slowAfterRebuild() throws Exception {
        start();
        play(4000);
        long inserted = 0;
        long jumps = 0;
        for (int i = 0; i < 2; i++) {
            inserted = stats.audioFramesInserted.get();
            jumps = stats.audioJumps.get();
            for (int k = 0; k < 260; k++) send(Math.max(usual, usual + 1300 - k * 5L), k < 110);
            play(4000);
        }
        notTooBusy();
        assertTrue("要加深", stats.audioDeepMs > 0);
        assertEquals("每次停顿重建一次输出", 3, sinks.size());
        inserted = (stats.audioFramesInserted.get() - inserted) / 48;
        assertTrue("重建时垫过了又垫，一共 " + inserted + "ms", inserted < 235);
        assertTrue("切了 " + (stats.audioJumps.get() - jumps) + " 刀", stats.audioJumps.get() - jumps <= 1);
    }

    @Test
    public void rebuiltOutputIsNotPaddedTwiceQuality() throws Exception {
        quality = true;
        slowAfterRebuild();
    }

    @Test
    public void rebuiltOutputIsNotPaddedTwiceLowLatency() throws Exception {
        slowAfterRebuild();
        assertTrue("切完不能落到目标下面，实际 " + stats.audioLatencyMs, stats.audioLatencyMs > stats.audioTargetMs - 60);
    }

    /** 停顿时根本没放东西，整段都是静音：断了也听不见，不算。 */
    private void allSilentStalls() throws Exception {
        start();
        play(4000);
        for (int i = 0; i < 4; i++) {
            stall(400, 40);
            for (int k = 0; k < 100; k++) send(usual, true);
        }
        play(1000);
        notTooBusy();
        assertEquals("没有加深", 0, stats.audioDeepMs);
    }

    @Test
    public void silentStallsDoNotCountLowLatency() throws Exception {
        allSilentStalls();
    }

    @Test
    public void silentStallsDoNotCountQuality() throws Exception {
        quality = true;
        allSilentStalls();
    }

    /** 放一会儿、停一会儿：苹果端补的静音晚到，声音回来是准时的，不算；声音平时就晚的手机也一样。 */
    private void pauses() throws Exception {
        start();
        play(4000);
        for (int i = 0; i < 4; i++) {
            applePadding(1230);
            play(1000);
            assertEquals("第 " + (i + 1) + " 次暂停以后没有加深", 0, stats.audioDeepMs);
        }
        notTooBusy();
    }

    @Test
    public void applePaddingDoesNotCountLowLatency() throws Exception {
        pauses();
    }

    @Test
    public void applePaddingDoesNotCountQuality() throws Exception {
        quality = true;
        pauses();
    }

    @Test
    public void applePaddingDoesNotCountWhenUsuallyLate() throws Exception {
        quality = true;
        usual = 90;
        pauses();
    }

    /** 换视频：声音空了 100～400 毫秒，苹果端把缺的补成静音、和声音一起到，声音本身准时：不算。 */
    @Test
    public void switchingVideoDoesNotCount() throws Exception {
        quality = true;
        start();
        play(4000);
        for (int i = 0; i < 6; i++) {
            long gap = 160 + 40 * i;
            long back = next * 10L + gap;
            while (next * 10L < back) send(back + usual - next * 10L, true);
            play(1500);
            assertEquals("空 " + gap + " 毫秒以后没有加深", 0, stats.audioDeepMs);
        }
        notTooBusy();
    }

    /** 刚连上：先是一阵静音，声音从中间冒出来，都准时，不算。 */
    @Test
    public void beginningDoesNotCount() throws Exception {
        start();
        applePadding(1230);
        play(300);
        applePadding(630);
        play(3500);
        notTooBusy();
        assertEquals(0, stats.audioDeepMs);
    }

    /** 「同一口气」的三条界限：离头一块不到 1 秒、比停顿之前多晚 150 毫秒以上、采集时刻连着。 */
    @Test
    public void burstLimits() {
        assertTrue(AudioPipeline.stillHeldUp(0, 150_001, 0));
        assertTrue(AudioPipeline.stillHeldUp(999_999, 400_000, 30_000));
        assertFalse("过了 1 秒", AudioPipeline.stillHeldUp(1_000_000, 400_000, 0));
        assertFalse("多晚不到 150 毫秒", AudioPipeline.stillHeldUp(0, 150_000, 0));
        assertFalse("采集时刻断开", AudioPipeline.stillHeldUp(0, 400_000, 30_001));
    }

    /** 憋着的声音里，带声音的那几块最多只多晚 100 毫秒：不算。 */
    @Test
    public void burstHasAnEnd() throws Exception {
        start();
        play(4000);
        for (int i = 0; i < 3; i++) {
            // 停 400：前 30 块静音，剩下带声音的最多只多晚 100 毫秒
            stall(400, 30);
            play(1500);
            assertEquals("第 " + (i + 1) + " 次", 0, stats.audioDeepMs);
        }
        notTooBusy();
    }
}
