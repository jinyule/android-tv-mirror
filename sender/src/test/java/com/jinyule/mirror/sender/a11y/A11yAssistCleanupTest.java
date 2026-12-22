package com.jinyule.mirror.sender.a11y;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 无障碍临时打开的生命周期竞态回归。 */
public class A11yAssistCleanupTest {
    @Test
    public void enablingThenStopRetainsCleanupOwnership() {
        // set(true) 尚未返回时 stop，完成回调仍应由这次镜投尝试负责 set(false)。
        boolean owned = A11yAssist.ownsTemporaryEnable(false);
        assertTrue(owned);
        assertTrue(A11yAssist.shouldCleanupAfterEnable(false, true, true));
        assertTrue(A11yAssist.shouldAttemptCleanup(true, true, true));
    }

    @Test
    public void helperDisconnectKeepsPendingUntilWritableAgain() {
        // 助手掉线时不可写，待办不能被一次 canWrite 快照清掉。
        assertFalse(A11yAssist.shouldAttemptCleanup(true, true, false));
        assertTrue(A11yAssist.shouldAttemptCleanup(true, true, true));
    }

    @Test
    public void manuallyEnabledServiceHasNoCleanupOwnership() {
        assertFalse(A11yAssist.ownsTemporaryEnable(true));
        assertFalse(A11yAssist.shouldAttemptCleanup(false, true, true));
    }

    @Test
    public void armThenManualEnableGetsCleanupOwnership() {
        // arm 前没开，用户按镜投引导打开后 attach，完成流程由助手拿掉。
        assertTrue(A11yAssist.ownsArmedEnable(false, true));
        assertTrue(A11yAssist.shouldAttemptCleanup(true, true, true));
    }

    @Test
    public void spontaneousEnableStaysOpen() {
        // 没有 arm 且没有 set(true) 待办的用户自发开启不被 helperReady 关闭。
        assertFalse(A11yAssist.ownsArmedEnable(true, true));
        assertFalse(A11yAssist.shouldMigrateLegacyOpen(false, true, false));
        assertFalse(A11yAssist.shouldAttemptCleanup(false, true, true));
    }

    @Test
    public void upgradedLegacyOpenGetsOneCleanupMarker() {
        assertTrue(A11yAssist.shouldMigrateLegacyOpen(true, true, false));
        assertFalse(A11yAssist.shouldMigrateLegacyOpen(true, true, true));
        assertFalse(A11yAssist.shouldMigrateLegacyOpen(true, false, false));
    }
}
