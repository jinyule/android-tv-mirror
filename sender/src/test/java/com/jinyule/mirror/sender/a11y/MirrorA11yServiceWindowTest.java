package com.jinyule.mirror.sender.a11y;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 配对码只从当前前台设置窗口读取。 */
public class MirrorA11yServiceWindowTest {
    @Test
    public void ignoresInactiveSettingsWindow() {
        assertFalse(MirrorA11yService.isForegroundSettingsWindow(false, false, "settings", "settings"));
        assertTrue(MirrorA11yService.isForegroundSettingsWindow(true, false, "settings", "settings"));
        assertTrue(MirrorA11yService.isForegroundSettingsWindow(false, true, "settings", "settings"));
        assertFalse(MirrorA11yService.isForegroundSettingsWindow(true, true, "settings", "other"));
    }
}
