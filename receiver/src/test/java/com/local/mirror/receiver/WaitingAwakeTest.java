package com.local.mirror.receiver;

import static org.junit.Assert.*;

import org.junit.Test;

/** 等待页限时保持亮屏（A16 屏保，第 9 轮；dev-verify-5-user C10）。 */
public class WaitingAwakeTest {
    private static final long K = WaitingAwake.KEEP_MS;

    @Test
    public void tenMinutes() {
        assertEquals(10 * 60 * 1000L, K);
    }

    @Test
    public void notVisibleNeverKeepsOn() {
        WaitingAwake a = new WaitingAwake();
        assertFalse(a.keepOn(0));
        a.onActivity(100);
        assertFalse("页面没显示时，事件不让它亮屏", a.keepOn(100));
        assertEquals(0, a.msLeft(100));
    }

    @Test
    public void expiresAfterKeepMs() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(1000);
        assertTrue(a.keepOn(1000));
        assertEquals(K, a.msLeft(1000));
        assertTrue(a.keepOn(1000 + K - 1));
        assertEquals(1, a.msLeft(1000 + K - 1));
        assertFalse("10 分钟到了放开，让屏保照常出现", a.keepOn(1000 + K));
        assertEquals(0, a.msLeft(1000 + K));
    }

    @Test
    public void activityRestartsTimer() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        a.onActivity(K - 1000);
        assertTrue("按键 / 网络 / 会话事件后重新计时", a.keepOn(K + 1000));
        assertEquals(K - 1000, a.msLeft(K));
        assertFalse(a.keepOn(2 * K - 1000));
    }

    @Test
    public void activityAfterExpiryWakesAgain() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        assertFalse(a.keepOn(K + 5000));
        a.onActivity(K + 5000);
        assertTrue("超时后又收到按键：重新亮屏计时", a.keepOn(K + 5000));
        assertEquals(K, a.msLeft(K + 5000));
    }

    @Test
    public void hiddenCancelsImmediately() {
        WaitingAwake a = new WaitingAwake();
        a.onVisible(0);
        a.onHidden();
        assertFalse("页面不可见立即放开", a.keepOn(1));
        a.onActivity(2);
        assertFalse("不可见期间的事件不算", a.keepOn(2));
        a.onVisible(10);
        assertTrue("再显示时重新计时", a.keepOn(10 + K - 1));
        assertFalse(a.keepOn(10 + K));
    }
}
