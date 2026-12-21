package com.local.mirror.receiver;

import static org.junit.Assert.*;

import org.junit.Test;

/** 离开播放页就结束投屏（DESIGN 第 7 节）：屏保豁免之后要继续盯着（Fable 复检 N6）。 */
public class LeavePolicyTest {
    private static final String SAVER = ScreenSaverCheck.COOCAA_SCREENSAVER;

    /** 第 32 轮：二维码页开着、等待页在播放页下面时只关播放页；没有二维码页、或播放页是任务根时照旧 CLEAR_TOP。 */
    @Test
    public void waitingHowKeepsQrPageOnlyWhenWaitingPageIsBelow() {
        assertEquals(LeavePolicy.WaitingHow.FINISH_ONLY, LeavePolicy.waitingHow(true, false));
        assertEquals(LeavePolicy.WaitingHow.CLEAR_TOP, LeavePolicy.waitingHow(false, false));
        assertEquals(LeavePolicy.WaitingHow.CLEAR_TOP, LeavePolicy.waitingHow(false, true));
        assertEquals("下面没有等待页：照旧拉起等待页", LeavePolicy.WaitingHow.CLEAR_TOP, LeavePolicy.waitingHow(true, true));
    }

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

    /** n5 + m3：结束卡期间离开（没有会话）→ 关结束卡（调用方先触发 A15 再 finish）；自己离开、Activity 重建时不算。 */
    @Test
    public void endCardStop() {
        assertEquals(LeavePolicy.Action.CLOSE_END_CARD, LeavePolicy.onStop(false, false, true, false, null));
        assertEquals(LeavePolicy.Action.NONE, LeavePolicy.onStop(true, false, true, false, null));
        assertEquals(LeavePolicy.Action.NONE, LeavePolicy.onStop(false, true, true, false, null));
        assertEquals("没有结束卡时同原判定", LeavePolicy.Action.EXIT, LeavePolicy.onStop(false, false, false, true, null));
        assertEquals(LeavePolicy.Action.WATCH, LeavePolicy.onStop(false, false, false, true, "屏保"));
    }

    /** A14 M4：回等待页之前复查——已经有新会话就留下。 */
    @Test
    public void goWaitingRechecksSession() {
        assertEquals(LeavePolicy.GoWaiting.SKIP, LeavePolicy.goWaiting(true, true));
        assertEquals(LeavePolicy.GoWaiting.SKIP, LeavePolicy.goWaiting(true, false));
        assertEquals(LeavePolicy.GoWaiting.STAY, LeavePolicy.goWaiting(false, true));
        assertEquals(LeavePolicy.GoWaiting.GO, LeavePolicy.goWaiting(false, false));
    }
}
