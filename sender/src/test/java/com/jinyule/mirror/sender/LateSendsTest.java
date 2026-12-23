package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** 声音晚发数几次（BEHAVIOR-SPEC 第 53 节）。 */
public class LateSendsTest {
    private final LateSends late = new LateSends();

    private void sent(long atMs, long waitedMs) {
        late.sent((atMs - waitedMs) * 1000, atMs * 1000);
    }

    @Test
    public void onlyOver150ms() {
        for (int i = 0; i < 100; i++) sent(i * 2000, 150);
        assertEquals(0, late.count());
        sent(300_000, 151);
        assertEquals(1, late.count());
    }

    /** 停一次，积下的几十块声音一起晚：一次。停顿一阵一阵来：每阵一次。 */
    @Test
    public void oneStallCountsOnce() {
        for (int stall = 1; stall <= 4; stall++) {
            for (int w = 500; w > 0; w -= 10) sent(stall * 3000 + (500 - w) / 10, w);
            assertEquals(stall, late.count());
        }
    }

    /** 一直堵着，隔不到 1 秒就有一条晚的：始终是同一次，由「持续吃力」管。 */
    @Test
    public void steadyBacklogIsOneStall() {
        for (int t = 0; t < 60_000; t += 900) sent(t, 400);
        assertEquals(1, late.count());
        sent(61_000, 400);
        assertEquals("隔够 1 秒才算下一次", 2, late.count());
    }
}
