package com.local.mirror.receiver;

import static org.junit.Assert.*;

import org.junit.Test;

/** 离开播放页就结束投屏（DESIGN 第 7 节）：屏保豁免之后要继续盯着（Fable 复检 N6）。 */
public class LeavePolicyTest {
    private static final String SAVER = ScreenSaverCheck.COOCAA_SCREENSAVER;

    @Test
    public void ordinaryStopExits() {
        assertEquals(LeavePolicy.Action.EXIT, LeavePolicy.onStop(false, false, true, null));
    }

    @Test
    public void ownNavigationRecreationOrNoSessionDoNothing() {
        assertEquals(LeavePolicy.Action.NONE, LeavePolicy.onStop(true, false, true, null));
        assertEquals(LeavePolicy.Action.NONE, LeavePolicy.onStop(false, true, true, null));
        assertEquals(LeavePolicy.Action.NONE, LeavePolicy.onStop(false, false, false, null));
    }

    @Test
    public void screenSaverStartsWatchInsteadOfIgnoringForever() {
        assertEquals(LeavePolicy.Action.WATCH, LeavePolicy.onStop(false, false, true, SAVER));
    }

    @Test
    public void watchExitsWhenSaverGoneAndPlayerNotBack() {
        assertEquals("屏保还在：继续盯", LeavePolicy.Action.WATCH, LeavePolicy.onWatchTick(false, true, SAVER));
        assertEquals("屏保没了、播放页没回来：结束投屏", LeavePolicy.Action.EXIT, LeavePolicy.onWatchTick(false, true, null));
        assertEquals("播放页回来了：不用再盯", LeavePolicy.Action.NONE, LeavePolicy.onWatchTick(true, true, null));
        assertEquals("会话已经结束", LeavePolicy.Action.NONE, LeavePolicy.onWatchTick(false, false, null));
    }
}
