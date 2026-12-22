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
 * DAY2 音画拥塞：网络短暂拥塞时声音按时采到、只是晚到（采集时刻连续，到达间隔大）。quality 下优先保证声音连续：
 * 不一下跳过大段开头、不交叉淡化切，多出来的延迟慢慢追回（静音块整块跳过、有声音时最多 2% 变速）；low_latency 照旧切。
 * 4.4 和 5.0 两个 API 级别都跑。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21})
public class AudioLateArrivalTest {
    private static final int RATE = 48000;

    private AudioPipeline pipeline;
    private Stats stats;

    @After
    public void tearDown() {
        if (pipeline != null) pipeline.stop();
    }

    private void start(boolean quality) {
        PlayoutClock clock = new PlayoutClock();
        long now = Protocol.nowUs();
        clock.addPong(now, now, now, now);
        stats = new Stats();
        AudioPipeline.Host host = new AudioPipeline.Host() {
            @Override public boolean isQualityMode() { return quality; }
            @Override public boolean audioIsMasterClock() { return false; }
            @Override public void onAudioPlaying() {}
        };
        pipeline = new AudioPipeline(host, stats, clock, null, (rate, ch) -> new AudioResyncTest.RealtimeSink());
        pipeline.start();
    }

    private static Message chunk(long ptsUs, boolean sound) {
        byte[] pcm = new byte[480 * 4];
        if (sound) {
            for (int i = 0; i < pcm.length; i += 2) pcm[i + 1] = 0x13; // 约 4864（-16dBFS），不算静音
        }
        return new Message(Protocol.AUDIO_DATA, 0, ptsUs, pcm);
    }

    /** 手机按实时每 10ms 采一块（采集时刻连续）；采集时刻落在卡顿里的块等卡顿结束才一口气送到。 */
    private final class Phone {
        final long t0 = Protocol.nowUs();
        int next;

        /** 按实时送到 untilMs（相对 t0）；stallFromMs～stallToMs 之间采的块卡住，到 stallToMs 才送。 */
        void run(long untilMs, long stallFromMs, long stallToMs, boolean soundAfterStall) throws InterruptedException {
            for (; next * 10L < untilMs; next++) {
                long ptsMs = next * 10L;
                long deliverMs = ptsMs >= stallFromMs && ptsMs < stallToMs ? stallToMs : ptsMs;
                long wait = t0 + deliverMs * 1000L - Protocol.nowUs();
                if (wait > 0) Thread.sleep(wait / 1000, (int) (wait % 1000) * 1000);
                boolean sound = ptsMs < stallFromMs || soundAfterStall;
                pipeline.enqueue(chunk(t0 + ptsMs * 1000L, sound));
            }
        }
    }

    private long droppedMs() {
        return stats.audioFramesDropped.get() * 1000 / RATE;
    }

    /** 真机 14:53:09：采集时刻差 0、到达断开 518ms → 修前重建输出、垫 170ms、开头跳过 638ms。 */
    @Test
    public void qualityLateBurstOver500msKeepsTheStartOfTheSound() throws Exception {
        start(true);
        Phone p = new Phone();
        p.run(1500, -1, -1, true);
        long droppedBefore = droppedMs();
        p.run(2600, 1500, 2030, true);
        Thread.sleep(50);
        assertEquals("到达断开超过 500ms 照旧重建输出", 1, stats.audioResyncs.get());
        long dropped = droppedMs() - droppedBefore;
        assertTrue("晚到 530ms 只该跳过一点（修前约 520ms），实际 " + dropped + "ms", dropped < 100);
    }

    /** 晚到 800ms：超出能留的 400ms 的部分才跳过；追回期里不整段丢积压（真机见过刚对齐完又按旧门槛丢两块）。 */
    @Test
    public void qualityVeryLateBurstSkipsOnlyBeyondKeep() throws Exception {
        start(true);
        Phone p = new Phone();
        p.run(1500, -1, -1, true);
        long droppedBefore = droppedMs();
        p.run(3000, 1500, 2300, true);
        Thread.sleep(50);
        assertEquals(1, stats.audioResyncs.get());
        assertEquals("追回期里不整段丢", 0, stats.audioBacklogDrops.get());
        long dropped = droppedMs() - droppedBefore;
        assertTrue("晚到约 800ms，只跳过超出 400ms 的部分（修前约 800ms），实际 " + dropped + "ms",
                dropped > 100 && dropped < 400);
    }

    /** low_latency 延迟优先，晚到照旧按新起点对齐目标延迟：开头多出来的整块跳过。 */
    @Test
    public void lowLatencyLateBurstStillSkipsToTarget() throws Exception {
        start(false);
        Phone p = new Phone();
        p.run(1500, -1, -1, true);
        long droppedBefore = droppedMs();
        p.run(2600, 1500, 2030, true);
        Thread.sleep(50);
        assertEquals(1, stats.audioResyncs.get());
        long dropped = droppedMs() - droppedBefore;
        assertTrue("low_latency 照旧跳过晚到的部分，实际 " + dropped + "ms", dropped > 300);
    }

    /** 晚到 300ms（track 欠载约 100ms，延迟高了约 100ms）：quality 下不交叉淡化切，慢慢追回。修前切一刀。 */
    @Test
    public void qualityShortLateBurstCatchesUpWithoutJump() throws Exception {
        start(true);
        Phone p = new Phone();
        p.run(1500, -1, -1, true);
        long jumpsBefore = stats.audioJumps.get();
        long droppedBefore = droppedMs();
        p.run(4000, 1500, 1800, true);
        Thread.sleep(50);
        assertEquals("不算断流", 0, stats.audioResyncs.get());
        assertEquals("不交叉淡化切", jumpsBefore, stats.audioJumps.get());
        long dropped = droppedMs() - droppedBefore;
        assertTrue("2.5 秒里变速最多删约 2%（50ms），实际 " + dropped + "ms", dropped <= 55);
        assertTrue("在追：删了 " + dropped + "ms", dropped >= 10);
    }

    /** 晚到后是静音：整块跳过静音，很快追回、也不切。 */
    @Test
    public void qualityCatchUpSkipsQuietBlocksFirst() throws Exception {
        start(true);
        Phone p = new Phone();
        p.run(1500, -1, -1, true);
        long jumpsBefore = stats.audioJumps.get();
        p.run(4500, 1500, 1800, false);
        Thread.sleep(50);
        assertEquals("不交叉淡化切", jumpsBefore, stats.audioJumps.get());
        assertTrue("静音时整块跳过，3 秒内追回：偏差 " + stats.audioErrMs + "ms", Math.abs(stats.audioErrMs) < 15);
    }
}
