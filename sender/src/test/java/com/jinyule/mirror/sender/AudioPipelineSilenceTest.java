package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/** DAY-audio-silent：采到的声音持续全零、而系统里有媒体声音在播放时记一条诊断（只记录，不重建采集）。 */
public class AudioPipelineSilenceTest {
    /** 给 blocks 块，全零或固定非零值，给完后返回 -1。 */
    private static final class Pcm implements PcmSource {
        final long totalBytes;
        final byte value;
        long given;
        volatile boolean started;
        volatile boolean released;

        Pcm(long blocks, byte value) {
            this.totalBytes = blocks * AudioPipeline.BLOCK_BYTES;
            this.value = value;
        }

        @Override
        public void start() {
            started = true;
        }

        @Override
        public int read(byte[] buf, int off, int len) {
            if (given >= totalBytes) return -1;
            int n = (int) Math.min(len, totalBytes - given);
            for (int i = 0; i < n; i++) buf[off + i] = value;
            given += n;
            return n;
        }

        @Override
        public boolean timestamp(long[] out) {
            return false;
        }

        @Override
        public void release() {
            released = true;
        }
    }

    private static final long SILENT_BLOCKS = AudioPipeline.SILENT_FRAMES / AudioPipeline.BLOCK_FRAMES;
    private static final long POLL_BLOCKS = AudioPipeline.POLL_FRAMES / AudioPipeline.BLOCK_FRAMES;

    /** 依次读完几个片段（全零或非零）。 */
    private static final class Seq implements PcmSource {
        final Pcm[] parts;
        int i;
        volatile boolean released;

        Seq(Pcm... parts) {
            this.parts = parts;
        }

        @Override
        public void start() {
        }

        @Override
        public int read(byte[] buf, int off, int len) {
            while (i < parts.length) {
                int n = parts[i].read(buf, off, len);
                if (n >= 0) return n;
                i++;
            }
            return -1;
        }

        @Override
        public boolean timestamp(long[] out) {
            return false;
        }

        @Override
        public void release() {
            released = true;
        }
    }

    /** 跑到来源全部读完，返回收到的块数。 */
    private static int runUntil(AudioPipeline p, int expectBlocks) throws Exception {
        AtomicInteger total = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(expectBlocks);
        p.setSink((pcm, ptsUs) -> {
            total.incrementAndGet();
            done.countDown();
        });
        p.start();
        assertTrue("收到的块不够", done.await(20, TimeUnit.SECONDS));
        Thread.sleep(100);
        p.stop();
        return total.get();
    }

    @Test
    public void silentWhileMediaPlayingAlertsOncePerEpisode() throws Exception {
        Pcm src = new Pcm(SILENT_BLOCKS * 4, (byte) 0);
        AudioPipeline p = AudioPipeline.create(src, () -> true);
        assertEquals((int) (SILENT_BLOCKS * 4), runUntil(p, (int) (SILENT_BLOCKS * 4)));
        assertEquals(1, p.silentAlerts());
        assertTrue("只记录，原来源一直用到 stop", src.released);
    }

    @Test
    public void soundBetweenSilencesStartsNewEpisode() throws Exception {
        Seq src = new Seq(new Pcm(SILENT_BLOCKS + 5, (byte) 0), new Pcm(20, (byte) 4),
                new Pcm(SILENT_BLOCKS + 5, (byte) 0));
        AudioPipeline p = AudioPipeline.create(src, () -> true);
        runUntil(p, (int) (SILENT_BLOCKS * 2 + 30));
        assertEquals(2, p.silentAlerts());
    }

    @Test
    public void alertCallsGuardOncePerEpisode() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AudioPipeline.SilenceGuard g = new AudioPipeline.SilenceGuard() {
            @Override
            public boolean othersPlaying() {
                return true;
            }

            @Override
            public void onSilentWhilePlaying() {
                calls.incrementAndGet();
            }
        };
        Seq src = new Seq(new Pcm(SILENT_BLOCKS * 2, (byte) 0), new Pcm(20, (byte) 4), new Pcm(SILENT_BLOCKS + 5, (byte) 0));
        AudioPipeline p = AudioPipeline.create(src, g);
        runUntil(p, (int) (SILENT_BLOCKS * 3 + 25));
        assertEquals(2, calls.get());
    }

    @Test
    public void silentWithNobodyPlayingDoesNotAlert() throws Exception {
        AudioPipeline p = AudioPipeline.create(new Pcm(SILENT_BLOCKS * 2, (byte) 0), () -> false);
        runUntil(p, (int) SILENT_BLOCKS * 2);
        assertEquals(0, p.silentAlerts());
    }

    @Test
    public void loudSourceNeverAlerts() throws Exception {
        AudioPipeline p = AudioPipeline.create(new Pcm(SILENT_BLOCKS * 2, (byte) 3), () -> true);
        runUntil(p, (int) SILENT_BLOCKS * 2);
        assertEquals(0, p.silentAlerts());
    }

    @Test
    public void silenceBeforePlaybackStartsDoesNotCount() throws Exception {
        // 开始投屏后前几秒没人在播（全零但 othersPlaying=false），之后才开始播：要从开始播算满 3 秒
        long total = SILENT_BLOCKS * 3;
        long quietPolls = (total - SILENT_BLOCKS) / POLL_BLOCKS; // 开始播之后剩不到 3 秒
        AtomicInteger polls = new AtomicInteger();
        AudioPipeline p = AudioPipeline.create(new Pcm(total, (byte) 0),
                () -> polls.incrementAndGet() > quietPolls + 1);
        runUntil(p, (int) total);
        assertTrue(polls.get() > 1);
        assertEquals(0, p.silentAlerts());
    }

    @Test
    public void nullGuardKeepsOldBehaviour() throws Exception {
        AudioPipeline p = AudioPipeline.create(new Pcm(SILENT_BLOCKS + 10, (byte) 0));
        runUntil(p, (int) SILENT_BLOCKS + 10);
        assertEquals(0, p.silentAlerts());
    }

    @Test
    public void levelMeterReportsPeakAndRms() {
        AudioPipeline.LevelMeter m = new AudioPipeline.LevelMeter(AudioPipeline.BLOCK_FRAMES * 2L);
        byte[] b = new byte[AudioPipeline.BLOCK_BYTES];
        for (int i = 0; i < b.length; i += 2) {
            b[i] = (byte) 0xE8; // -1000 = 0xFC18
            b[i + 1] = (byte) 0x03; // 1000 = 0x03E8
        }
        assertEquals(null, m.add(b, b.length));
        assertEquals("电平 峰值=1000 rms=1000", m.add(b, b.length));
    }
}
