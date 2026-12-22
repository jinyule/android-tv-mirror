package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Intent;
import android.content.pm.ApplicationInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** O30：首次引导版等待页的 debug 入口只在可调试构建里生效，release 构建不读 Intent。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class DebugExtrasTest {
    private static Intent withExtra(boolean v) {
        return new Intent().putExtra(DebugExtras.EXTRA_FIRST_GUIDE, v);
    }

    @Test
    public void debugBuildHonorsExtra() {
        assertTrue(DebugExtras.forceFirstGuide(ApplicationInfo.FLAG_DEBUGGABLE, withExtra(true)));
        assertFalse(DebugExtras.forceFirstGuide(ApplicationInfo.FLAG_DEBUGGABLE, withExtra(false)));
        assertFalse(DebugExtras.forceFirstGuide(ApplicationInfo.FLAG_DEBUGGABLE, new Intent()));
        assertFalse(DebugExtras.forceFirstGuide(ApplicationInfo.FLAG_DEBUGGABLE, null));
    }

    @Test
    public void releaseBuildIgnoresExtra() {
        assertFalse(DebugExtras.forceFirstGuide(0, withExtra(true)));
        // 其它 flag 不算 debug
        assertFalse(DebugExtras.forceFirstGuide(ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_HAS_CODE,
                withExtra(true)));
    }

    /** release 构建先判 debug：Intent 里的 extra 一个都不读（外部塞的 Parcelable 不会被反序列化）。 */
    @Test
    public void releaseBuildDoesNotTouchIntent() {
        Intent spy = new Intent() {
            @Override
            public boolean getBooleanExtra(String name, boolean defaultValue) {
                throw new AssertionError("release 不应读 extra");
            }
        };
        assertFalse(DebugExtras.forceFirstGuide(0, spy));
    }

    /** 假装读不到解码器清单：只在 debug 包里算数。 */
    @Test
    public void mediaDelayOnlyInDebugBuilds() {
        int debug = ApplicationInfo.FLAG_DEBUGGABLE;
        assertEquals(-1, DebugExtras.mediaDelayMs(debug, " stuck\n"));
        assertEquals(12_000, DebugExtras.mediaDelayMs(debug, "12"));
        for (String p : new String[] {null, "", "0", "-5", "abc"}) assertEquals(0, DebugExtras.mediaDelayMs(debug, p));
        assertEquals(0, DebugExtras.mediaDelayMs(0, "stuck"));
        assertEquals(0, DebugExtras.mediaDelayMs(ApplicationInfo.FLAG_SYSTEM, "12"));
    }
}
