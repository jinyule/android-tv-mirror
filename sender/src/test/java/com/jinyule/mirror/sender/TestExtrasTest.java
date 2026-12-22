package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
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
        assertEquals(Configuration.UI_MODE_NIGHT_YES, TestExtras.parseThemeValue("night"));
        assertEquals(Configuration.UI_MODE_NIGHT_YES, TestExtras.parseThemeValue(" NIGHT "));
        assertEquals(Configuration.UI_MODE_NIGHT_NO, TestExtras.parseThemeValue("day"));
        assertEquals(Configuration.UI_MODE_NIGHT_NO, TestExtras.parseThemeValue("Day"));
        assertEquals(0, TestExtras.parseThemeValue("system"));
        assertEquals(0, TestExtras.parseThemeValue("default"));
        assertEquals(-1, TestExtras.parseThemeValue(null));
        assertEquals(-1, TestExtras.parseThemeValue(""));
        assertEquals(-1, TestExtras.parseThemeValue("auto"));

        assertEquals(Configuration.UI_MODE_NIGHT_YES, TestExtras.parseThemeOverride(DEBUGGABLE, new ThemeIntent("night")));
        assertEquals(-1, TestExtras.parseThemeOverride(DEBUGGABLE, null));

        // release 构建必须全部忽略，而且根本不读 extra（补检视 m1）
        for (int flags : new int[] {0, (1 << 0) | (1 << 3)}) {
            for (String v : new String[] {"night", "day", "system"}) {
                ThemeIntent intent = new ThemeIntent(v);
                assertEquals(-1, TestExtras.parseThemeOverride(flags, intent));
                assertEquals(0, intent.reads);
            }
        }
    }

    /** 记下 extra 被读了几次；单测里 android.jar 是桩，Intent 本身不存值。 */
    private static final class ThemeIntent extends Intent {
        private final String theme;
        int reads;

        ThemeIntent(String theme) {
            this.theme = theme;
        }

        @Override
        public String getStringExtra(String name) {
            reads++;
            return TestExtras.EXTRA_THEME.equals(name) ? theme : null;
        }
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
    public void acceptsAllVirtualDisplayStatesInDebugOnly() {
        int debug = android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE;
        // 38 个 + IMPL-SPEC §12.10.11 里 UI-A 负责的 V37–V53（17 个）+ DESIGN-qr-pairing §3.9 的 V62–V68（7 个）
        org.junit.Assert.assertEquals(62, TestExtras.VdCase.values().length);
        for (TestExtras.VdCase state : TestExtras.VdCase.values()) {
            org.junit.Assert.assertEquals(state, TestExtras.vdCase(debug, state.name()));
            org.junit.Assert.assertNull(TestExtras.vdCase(0, state.name()));
        }
        org.junit.Assert.assertNull(TestExtras.vdCase(debug, "V99"));
    }
}
