package com.jinyule.mirror.sender.a11y;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 什么时候看设置窗口：等内容安静下来，但不会被不停的变化一直往后推。 */
public class LookTimerTest {
    @Test
    public void waitsForQuietOnNormalPages() {
        LookTimer t = new LookTimer();
        assertEquals(400, t.schedule(1_000, 400));
        assertEquals(LookTimer.QUIET_MS, t.onEvent(1_050));
        assertEquals(LookTimer.QUIET_MS, t.onEvent(1_120));
    }

    /** 荣耀 MagicOS 8 开发人员选项页：每 100 ms 变一次，停不下来。 */
    @Test
    public void endlessEventsStillLookInTime() {
        LookTimer t = new LookTimer();
        long due = t.schedule(0, 800);
        // 只试 5 秒：退回「每次都推后」的写法时这里要能结束、报失败，不能一直转
        for (long now = 100; now < due && now <= 5_000; now += 100) due = now + t.onEvent(now);
        assertTrue("看的时间 " + due, due <= 800 + LookTimer.MAX_DEFER_MS);
        assertEquals(0, t.onEvent(5_000));
    }
}
