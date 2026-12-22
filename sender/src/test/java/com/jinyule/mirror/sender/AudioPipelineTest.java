package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

/** 音频来源抽象成 PcmSource 后，AudioPipeline 可以用假来源在 JVM 上跑。 */
public class AudioPipelineTest {
    /** 每次 read 最多给 700 字节（不对齐块大小），给够 blocks 块后返回 -1。 */
    private static final class FakePcm implements PcmSource {
        final int totalBytes;
        int given;
        boolean started;
        boolean released;
        final long[] ts;

        FakePcm(int blocks, long[] ts) {
            this.totalBytes = blocks * AudioPipeline.BLOCK_BYTES;
            this.ts = ts;
        }

        @Override
        public void start() {
            started = true;
        }

        @Override
        public synchronized int read(byte[] buf, int off, int len) {
            if (given >= totalBytes) return -1;
            int n = Math.min(Math.min(len, 700), totalBytes - given);
            for (int i = 0; i < n; i++) buf[off + i] = (byte) (given + i);
            given += n;
            return n;
        }

        @Override
        public boolean timestamp(long[] out) {
            if (ts == null) return false;
            out[0] = ts[0];
            out[1] = ts[1];
            return true;
        }

        @Override
        public void release() {
            released = true;
        }
    }

    @Test
    public void nullSourceMeansNoAudio() {
        assertNull(AudioPipeline.create(null));
    }

    @Test
    public void deliversWholeBlocksWithTimestampPtsAndStopsOnReadError() throws Exception {
        FakePcm src = new FakePcm(3, new long[] {0, 5_000_000_000L});
        AudioPipeline p = AudioPipeline.create(src);
        List<byte[]> blocks = new ArrayList<>();
        List<Long> pts = new ArrayList<>();
        CountDownLatch got = new CountDownLatch(3);
        p.setSink((pcm, ptsUs) -> {
            synchronized (blocks) {
                blocks.add(pcm);
                pts.add(ptsUs);
            }
            got.countDown();
        });
        p.start();
        assertTrue(src.started);
        assertTrue(got.await(5, TimeUnit.SECONDS));
        p.stop();
        assertTrue(src.released);
        assertEquals(3, blocks.size());
        for (byte[] b : blocks) assertEquals(AudioPipeline.BLOCK_BYTES, b.length);
        assertEquals((byte) AudioPipeline.BLOCK_BYTES, blocks.get(1)[0]);
        // 时间戳映射：帧位置 0 ↔ 5 s；每块 10 ms
        assertEquals(5_000_000L, (long) pts.get(0));
        assertEquals(5_010_000L, (long) pts.get(1));
        assertEquals(5_020_000L, (long) pts.get(2));
    }

    @Test
    public void blockPtsWithoutTimestampIsTenMsBeforeNow() {
        assertEquals(990_000L, AudioPipeline.blockPtsUs(false, 0, 0, 480, 1_000_000_000L));
        assertEquals(1_010_000L, AudioPipeline.blockPtsUs(true, 480, 1_000_000_000L, 960, 0));
    }

    @Test
    public void stopWithoutStartReleasesSource() {
        FakePcm src = new FakePcm(0, null);
        AudioPipeline.create(src).stop();
        assertTrue(src.released);
    }
}
