package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** DAY2 问题 D：AudioRecord 刚开始录时一口气交出的积压要丢掉，按实时到来的声音一块不丢。 */
public class StartBacklogTest {
    private static final int RATE = PcmFraming.RATE;
    private static final int BLOCK = PcmFraming.BLOCK_FRAMES;
    private static final long MS = 1_000_000L;

    @Test
    public void realtimeBlocksAreKept() {
        long t0 = 5_000 * MS;
        StartBacklog b = new StartBacklog(t0, RATE);
        // 第一块在开录后 12ms 读到，之后每 10ms 一块（HAL 一次交 2 块也不算积压）
        for (int i = 0; i < 120; i++) {
            long now = t0 + 12 * MS + (i / 2) * 20 * MS;
            assertFalse("第 " + i + " 块", b.drop(now, BLOCK));
        }
        assertEquals(0, b.dropped());
        assertTrue(b.maxAheadMs() < StartBacklog.SLACK_US / 1000);
    }

    @Test
    public void startupBacklogIsDropped() {
        long t0 = 5_000 * MS;
        StartBacklog b = new StartBacklog(t0, RATE);
        // 开录后 5ms 内一口气读到 700ms 的积压（70 块），之后实时
        int kept = 0;
        for (int i = 0; i < 70; i++) {
            if (!b.drop(t0 + 5 * MS, BLOCK)) kept++;
        }
        assertEquals("只留允许领先的那 100ms", 10, kept);
        assertEquals(60, b.dropped());
        for (int i = 1; i <= 50; i++) {
            assertFalse("积压过后的实时块不丢：第 " + i + " 块", b.drop(t0 + 5 * MS + i * 10 * MS, BLOCK));
        }
        assertEquals(695, b.maxAheadMs());
        // 窗口过完以后不再判断
        assertFalse(b.drop(t0 + 1_100 * MS, BLOCK));
        assertTrue(b.done());
        assertFalse(b.drop(t0 + 1_100 * MS, BLOCK * 100));
        assertEquals(60, b.dropped());
    }
}
