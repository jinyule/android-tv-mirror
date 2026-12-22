package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.view.KeyEvent;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

/** 等待页常亮 + 闲置变暗（用户 12-19 拍板：不进系统屏保，自己变暗）。 */
public class WaitingAwakeTest {
    private static final long D = WaitingAwake.DIM_AFTER_MS;
    private static final int DOWN = KeyEvent.ACTION_DOWN;
    private static final int UP = KeyEvent.ACTION_UP;
    private static final int OK = KeyEvent.KEYCODE_DPAD_CENTER;
    private static final int BACK = KeyEvent.KEYCODE_BACK;

    @Test
    public void tenMinutes() {
        assertEquals(10 * 60 * 1000L, D);
    }

    @Test
    public void keepsScreenOnWhileVisible() {
        WaitingAwake a = new WaitingAwake();
        assertFalse(a.keepOn(0));
        a.onVisible(0);
        assertTrue(a.keepOn(0));
        // 2 小时以内一直亮着（系统屏保不出现），变暗也照样亮着
        assertTrue(a.dimmed(10 * D));
        assertTrue(a.keepOn(10 * D));
        a.onHidden();
        assertFalse(a.keepOn(10 * D));
        assertFalse(a.dimmed(20 * D));
    }

    @Test
    public void idleTimerDimsAfterTenMinutes() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(1000);
        assertEquals(D, a.msUntilDim(1000));
        assertFalse(a.dimmed(1000 + D - 1));
        assertEquals(1, a.msUntilDim(1000 + D - 1));
        assertTrue(a.dimmed(1000 + D));
        assertEquals(0, a.msUntilDim(1000 + D));
    }

    @Test
    public void keysAndBackgroundEventsRestartTimer() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertEquals(WaitingAwake.KeyResult.PASS, a.onKey(DOWN, OK, D - 10));
        assertFalse(a.dimmed(D + 100));
        a.onActivity(2 * D - 20); // 网络变化
        assertFalse(a.dimmed(2 * D));
        assertTrue(a.dimmed(3 * D - 20));
    }

    @Test
    public void backgroundEventDoesNotWakeDimmed() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertTrue(a.dimmed(D));
        a.onActivity(D + 5000);
        assertTrue("网络变化不叫醒暗场", a.dimmed(D + 5000));
    }

    @Test
    public void notVisibleNeverDims() {
        WaitingAwake a = new WaitingAwake();
        assertFalse(a.dimmed(5 * D));
        assertEquals(WaitingAwake.KeyResult.PASS, a.onKey(DOWN, OK, 5 * D));
        assertFalse(a.onPhone(5 * D));
        assertEquals(0, a.msUntilDim(5 * D));
    }

    @Test
    public void keyWakesAndWholePressIsSwallowed() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertTrue(a.dimmed(D));
        assertEquals(WaitingAwake.KeyResult.WOKE, a.onKey(DOWN, OK, D + 1));
        assertFalse(a.dimmed(D + 1));
        // 长按重复、抬起都吞掉，不触发「打开按键说明」等别的操作
        assertEquals(WaitingAwake.KeyResult.SWALLOW, a.onKey(DOWN, OK, D + 50));
        assertEquals(WaitingAwake.KeyResult.SWALLOW, a.onKey(UP, OK, D + 80));
        // 抬起之后下一次按同一个键照常处理
        assertEquals(WaitingAwake.KeyResult.PASS, a.onKey(DOWN, OK, D + 200));
        assertEquals(WaitingAwake.KeyResult.PASS, a.onKey(UP, OK, D + 250));
        // 叫醒后重新计时
        assertFalse(a.dimmed(D + 200 + D - 1));
        assertTrue(a.dimmed(D + 250 + D));
    }

    @Test
    public void backKeyOnlyWakes() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertEquals(WaitingAwake.KeyResult.WOKE, a.onKey(DOWN, BACK, D));
        assertEquals("返回键只叫醒，不离开等待页", WaitingAwake.KeyResult.SWALLOW, a.onKey(UP, BACK, D + 10));
    }

    /** 第 37 轮：信源、设置叫醒的同时不吞，按下、重复、抬起都照常交给系统；叫醒后重新计时。 */
    @Test
    public void leaveKeysWakeWithoutSwallowing() {
        for (int code : new int[] {KeyEvent.KEYCODE_TV_INPUT, KeyEvent.KEYCODE_SETTINGS}) {
            String what = KeyEvent.keyCodeToString(code);
            WaitingAwake a = new WaitingAwake();
            a.onVisible(0);
            assertTrue(a.dimmed(D));
            assertEquals(what, WaitingAwake.KeyResult.WOKE_PASS, a.onKey(DOWN, code, D));
            assertFalse(what + "：叫醒了", a.dimmed(D));
            assertEquals(what, WaitingAwake.KeyResult.PASS, a.onKey(DOWN, code, D + 50));
            assertEquals(what + "：抬起不吞", WaitingAwake.KeyResult.PASS, a.onKey(UP, code, D + 80));
            // 叫醒后重新计时（之后那次重复按下也算按键，从它算起）
            assertFalse(a.dimmed(D + 50 + D - 1));
            assertTrue(a.dimmed(D + 50 + D));
        }
    }

    /** 第 39 轮：主页键不叫醒也不吞，按下、重复、抬起都交给系统；调用方过 1 秒发现页面还在才叫醒，从那时重新计时。 */
    @Test
    public void homePassesWithoutWaking() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertTrue(a.dimmed(D));
        assertEquals(WaitingAwake.KeyResult.HOME_PASS, a.onKey(DOWN, KeyEvent.KEYCODE_HOME, D));
        assertTrue("没叫醒", a.dimmed(D));
        assertEquals(WaitingAwake.KeyResult.HOME_PASS, a.onKey(DOWN, KeyEvent.KEYCODE_HOME, D + 50));
        assertEquals("抬起不吞", WaitingAwake.KeyResult.HOME_PASS, a.onKey(UP, KeyEvent.KEYCODE_HOME, D + 80));
        assertTrue("抬起也没叫醒", a.dimmed(D + 80));
        assertTrue("还在前台，叫醒", a.onHomeIgnored(D + 1000));
        assertFalse(a.onHomeIgnored(D + 1001));
        assertEquals("叫醒后照常", WaitingAwake.KeyResult.PASS, a.onKey(UP, KeyEvent.KEYCODE_HOME, D + 1002));
        assertFalse(a.dimmed(D + 1000 + D - 1));
        assertTrue(a.dimmed(D + 1000 + D));
    }

    /** 离开了前台就不再叫醒。 */
    @Test
    public void homeIgnoredDoesNothingWhenHidden() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertEquals(WaitingAwake.KeyResult.HOME_PASS, a.onKey(DOWN, KeyEvent.KEYCODE_HOME, D));
        a.onHidden();
        assertFalse(a.onHomeIgnored(D + 1000));
        assertFalse(a.keepOn(D + 1000));
    }

    /** 第 37 轮：别的键叫醒时照旧整个吞掉（确认、方向、菜单、返回、数字、频道、音量）。 */
    @Test
    public void nonLeaveKeysStillSwallowedOnWake() {
        int[] codes = {OK, BACK, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MENU,
                KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_VOLUME_UP};
        for (int code : codes) {
            String what = KeyEvent.keyCodeToString(code);
            WaitingAwake a = new WaitingAwake();
            a.onVisible(0);
            assertEquals(what, WaitingAwake.KeyResult.WOKE, a.onKey(DOWN, code, D));
            assertEquals(what, WaitingAwake.KeyResult.SWALLOW, a.onKey(UP, code, D + 10));
        }
    }

    @Test
    public void otherKeyAfterWakePassesButOriginalUpStillSwallowed() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertEquals(WaitingAwake.KeyResult.WOKE, a.onKey(DOWN, OK, D));
        assertEquals(WaitingAwake.KeyResult.PASS, a.onKey(DOWN, KeyEvent.KEYCODE_MENU, D + 10));
        assertEquals(WaitingAwake.KeyResult.SWALLOW, a.onKey(UP, OK, D + 20));
    }

    @Test
    public void strayUpWhileDimmedDoesNotWake() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertEquals(WaitingAwake.KeyResult.PASS, a.onKey(UP, OK, D));
        assertTrue(a.dimmed(D));
    }

    @Test
    public void phoneWakes() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertFalse("没变暗时手机连上来只重新计时", a.onPhone(D - 1));
        assertFalse(a.dimmed(D));
        assertTrue(a.dimmed(2 * D));
        assertTrue(a.onPhone(2 * D + 1));
        assertFalse(a.dimmed(2 * D + 1));
        // 手机叫醒不吞按键
        assertEquals(WaitingAwake.KeyResult.PASS, a.onKey(DOWN, OK, 2 * D + 2));
    }

    @Test
    public void hiddenResetsSwallowAndDim() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        a.onKey(DOWN, OK, D);
        a.onHidden();
        a.onVisible(D + 10);
        assertEquals(WaitingAwake.KeyResult.PASS, a.onKey(UP, OK, D + 20));
        assertFalse(a.dimmed(D + 20));
    }

    @Test
    public void driftEveryMinuteWithinRange() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertEquals(0, a.driftStep(D - 1));
        assertEquals(0, a.driftStep(D));
        assertEquals(0, a.driftStep(D + TvTokens.Dim.DRIFT_MS - 1));
        assertEquals(1, a.driftStep(D + TvTokens.Dim.DRIFT_MS));
        assertEquals(5, a.driftStep(D + 5 * TvTokens.Dim.DRIFT_MS + 3));
        WaitingAwake b = new WaitingAwake();
        b.onVisible(0);
        assertEquals("没变暗时不排平移", 0, b.msUntilNextDrift(D - 1));
        assertEquals(TvTokens.Dim.DRIFT_MS, b.msUntilNextDrift(D));
        assertEquals(1, a.msUntilNextDrift(D + TvTokens.Dim.DRIFT_MS - 1));
        assertEquals(TvTokens.Dim.DRIFT_MS - 3, a.msUntilNextDrift(D + 5 * TvTokens.Dim.DRIFT_MS + 3));
        assertArrayEquals(new int[] {0, 0}, WaitingAwake.driftOffset(0));
        Set<String> seen = new HashSet<String>();
        int[] prev = WaitingAwake.driftOffset(0);
        for (int s = 0; s < 50; s++) {
            int[] d = WaitingAwake.driftOffset(s);
            assertTrue(Math.abs(d[0]) <= TvTokens.Dim.DRIFT_PX && Math.abs(d[1]) <= TvTokens.Dim.DRIFT_PX);
            if (s > 0) assertFalse("每分钟都要换位置", d[0] == prev[0] && d[1] == prev[1]);
            seen.add(d[0] + "," + d[1]);
            prev = d;
        }
        assertTrue(seen.size() >= 6);
        assertEquals(40, TvTokens.Dim.DRIFT_PX);
        assertEquals(60_000L, TvTokens.Dim.DRIFT_MS);
    }

    @Test
    public void debugOverride() {
        WaitingAwake a = new WaitingAwake();
        a.setDimAfterMs(30_000);
        a.onVisible(0);
        assertTrue(a.dimmed(30_000));
        a.setDimAfterMs(0);
        assertEquals(D, a.dimAfterMs());
    }

    private static final long H = WaitingAwake.HOLD_MS;

    @Test
    public void releasesKeepOnAfterTwoHours() {
        assertEquals(2 * 60 * 60 * 1000L, H);
        WaitingAwake a = new WaitingAwake();
        a.onVisible(1000);
        assertEquals(H, a.msUntilRelease(1000));
        assertTrue(a.keepOn(1000 + H - 1));
        assertFalse("满 2 小时清掉常亮", a.keepOn(1000 + H));
        assertEquals(0, a.msUntilRelease(1000 + H));
        // 放手后仍然是暗场；网络变化不会把常亮设回来
        assertTrue(a.dimmed(1000 + H));
        a.onActivity(1000 + H + 10);
        assertFalse(a.keepOn(1000 + H + 10));
    }

    @Test
    public void keyAfterReleaseWakesAndKeepsOnAgain() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertFalse(a.keepOn(H + 5));
        assertEquals(WaitingAwake.KeyResult.WOKE, a.onKey(DOWN, OK, H + 5));
        assertTrue("叫醒后重新常亮", a.keepOn(H + 5));
        assertFalse(a.dimmed(H + 5));
        assertEquals(WaitingAwake.KeyResult.SWALLOW, a.onKey(UP, OK, H + 6));
        // 重新计时：再过 2 小时才放手
        assertTrue(a.keepOn(H + 6 + H - 1));
        assertFalse(a.keepOn(H + 6 + H));
    }

    @Test
    public void phoneAfterReleaseKeepsOnAgain() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertFalse(a.keepOn(3 * H));
        assertTrue(a.onPhone(3 * H));
        assertTrue(a.keepOn(3 * H));
    }

    @Test
    public void debugHoldOverride() {
        WaitingAwake a = new WaitingAwake();
        a.setDimAfterMs(30_000);
        a.setHoldMs(90_000);
        a.onVisible(0);
        assertTrue(a.dimmed(30_000));
        assertTrue(a.keepOn(89_999));
        assertFalse(a.keepOn(90_000));
        a.setHoldMs(0);
        assertEquals(H, a.holdMs());
    }

    // ---------------- 二维码配对页（合并 scan-tv 0269c19 的接缝） ----------------

    @Test
    public void qrShowWakesDimmedPage() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertTrue(a.dimmed(D));
        assertTrue("变暗时码来了：叫醒（调用方换新码）", a.onQrShown(D + 5));
        assertFalse(a.dimmed(D + 5));
        assertTrue(a.keepOn(D + 5));
        assertFalse("没变暗时不算叫醒", a.onQrShown(D + 6));
    }

    @Test
    public void qrShowingNeverDimsNorReleasesEvenWhenCovered() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertFalse(a.onQrShown(1000));
        assertTrue(a.qrShowing());
        assertFalse("码显示期间不变暗", a.dimmed(1000 + 3 * H));
        assertEquals(0, a.driftStep(1000 + 3 * H));
        assertTrue("码显示期间不放手", a.keepOn(1000 + 3 * H));
        assertTrue("到点检查照排", a.msUntilDim(1000 + 3 * H) > 0);
        assertTrue(a.msUntilRelease(1000 + 3 * H) > 0);
        // 二维码页（半透明）盖上来：等待页 onPause，常亮不清
        a.onHidden();
        assertTrue(a.keepOn(1000 + 3 * H));
        assertFalse(a.dimmed(1000 + 3 * H));
        // 遥控器按键照常处理，不会被当成叫醒吞掉
        assertEquals(WaitingAwake.KeyResult.PASS, a.onKey(DOWN, OK, 1000 + 3 * H));
    }

    @Test
    public void qrHiddenRestartsBothTimers() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        a.onQrShown(1000);
        a.onHidden();
        long t = 1000 + 5 * H;
        a.onVisible(t - 10);
        a.onQrHidden(t);
        assertFalse(a.qrShowing());
        assertEquals(D, a.msUntilDim(t));
        assertFalse(a.dimmed(t + D - 1));
        assertTrue(a.dimmed(t + D));
        assertTrue(a.keepOn(t + H - 1));
        assertFalse(a.keepOn(t + H));
        // 码关掉时等待页不可见（播放页在前）：不常亮
        WaitingAwake b = new WaitingAwake();
        b.onQrShown(0);
        assertTrue(b.keepOn(0));
        b.onQrHidden(10);
        assertFalse(b.keepOn(10));
        // 没开过码时 onQrHidden 不动计时
        WaitingAwake c = new WaitingAwake();
        c.onVisible(0);
        c.onQrHidden(D - 1);
        assertTrue(c.dimmed(D));
    }
}
