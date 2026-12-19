package com.local.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.robolectric.RuntimeEnvironment;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 复检 M4：引擎记录的落盘（真的 SharedPreferences）。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class VdBuiltinPrefsTest {
    private final Context app = RuntimeEnvironment.getApplication();

    @Test
    public void unpairKeepsAnUnfinishedRevokeButResetsTheSwitch() {
        VdBuiltinEngine.Prefs p = new VdBuiltinEngine.Prefs(app);
        // 用户拨关了、还没撤完；随后解除配对也没收回
        assertTrue(p.beginAuto(false));
        p.clearAfterUnpair(false, true);
        assertEquals(Boolean.FALSE, p.autoPending());
        // 开关本身回默认（开）
        assertTrue(p.autoPrepare());
        // 都收回了才清
        p.clearAfterUnpair(false, false);
        assertNull(p.autoPending());
    }

    @Test
    public void refusalWritesAllThreeTogether() {
        VdBuiltinEngine.Prefs p = new VdBuiltinEngine.Prefs(app);
        p.beginAuto(true);
        assertTrue(p.refuseAuto());
        assertTrue(p.grantRefused());
        assertFalse(p.autoPrepare());
        assertNull(p.autoPending());
    }
}
