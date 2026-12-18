package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.res.Configuration;

import org.junit.Test;

public class TestExtrasTest {
    /** ApplicationInfo.FLAG_DEBUGGABLE = 1 << 1（编译期常量，已内联）。 */
    private static final int DEBUGGABLE = 1 << 1;

    @Test
    public void onlyDebuggableBuildsHandleExtras() {
        assertTrue(TestExtras.enabled(DEBUGGABLE));
        assertTrue(TestExtras.enabled(DEBUGGABLE | (1 << 0) | (1 << 3)));
        assertFalse(TestExtras.enabled(0));
        assertFalse(TestExtras.enabled((1 << 0) | (1 << 3)));
    }

    @Test
    public void themeOverrideParsedOnlyInDebug() {
        assertEquals(Configuration.UI_MODE_NIGHT_YES, TestExtras.parseThemeOverride(DEBUGGABLE, "night"));
        assertEquals(Configuration.UI_MODE_NIGHT_YES, TestExtras.parseThemeOverride(DEBUGGABLE, " NIGHT "));
        assertEquals(Configuration.UI_MODE_NIGHT_NO, TestExtras.parseThemeOverride(DEBUGGABLE, "day"));
        assertEquals(Configuration.UI_MODE_NIGHT_NO, TestExtras.parseThemeOverride(DEBUGGABLE, "Day"));
        assertEquals(0, TestExtras.parseThemeOverride(DEBUGGABLE, "system"));
        assertEquals(0, TestExtras.parseThemeOverride(DEBUGGABLE, "default"));
        assertEquals(-1, TestExtras.parseThemeOverride(DEBUGGABLE, null));
        assertEquals(-1, TestExtras.parseThemeOverride(DEBUGGABLE, ""));
        assertEquals(-1, TestExtras.parseThemeOverride(DEBUGGABLE, "auto"));

        // release 构建必须全部忽略
        assertEquals(-1, TestExtras.parseThemeOverride(0, "night"));
        assertEquals(-1, TestExtras.parseThemeOverride(0, "day"));
        assertEquals(-1, TestExtras.parseThemeOverride(0, "system"));
        assertEquals(-1, TestExtras.parseThemeOverride((1 << 0) | (1 << 3), "night"));
    }

    @Test
    public void applyNightModePreservesOtherUiModeBits() {
        int base = Configuration.UI_MODE_TYPE_NORMAL | Configuration.UI_MODE_NIGHT_YES;
        assertEquals(Configuration.UI_MODE_TYPE_NORMAL | Configuration.UI_MODE_NIGHT_NO,
                TestExtras.applyNightMode(base, Configuration.UI_MODE_NIGHT_NO));
        assertEquals(Configuration.UI_MODE_TYPE_NORMAL | Configuration.UI_MODE_NIGHT_YES,
                TestExtras.applyNightMode(Configuration.UI_MODE_TYPE_NORMAL | Configuration.UI_MODE_NIGHT_NO,
                        Configuration.UI_MODE_NIGHT_YES));
        // delta Configuration 只写夜间位，不带 UI_MODE_TYPE，避免覆盖系统类型位
        assertEquals(Configuration.UI_MODE_NIGHT_YES,
                TestExtras.applyNightMode(0, Configuration.UI_MODE_NIGHT_YES));
        assertEquals(Configuration.UI_MODE_NIGHT_NO,
                TestExtras.applyNightMode(0, Configuration.UI_MODE_NIGHT_NO));
    }

    @org.junit.Test
    public void acceptsAll33VirtualDisplayStatesInDebugOnly() {
        int debug = android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE;
        org.junit.Assert.assertEquals(33, TestExtras.VdCase.values().length);
        for (TestExtras.VdCase state : TestExtras.VdCase.values()) {
            org.junit.Assert.assertEquals(state, TestExtras.vdCase(debug, state.name()));
            org.junit.Assert.assertNull(TestExtras.vdCase(0, state.name()));
        }
        org.junit.Assert.assertNull(TestExtras.vdCase(debug, "V32"));
    }
}
