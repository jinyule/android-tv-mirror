package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.ActivityManager.RunningAppProcessInfo;

import org.junit.Test;

/** 助手侧：镜投死后复查 uid 状态的判断（集成检视 A4）。 */
public class VdHelperMainTest {
    @Test
    public void redeliversOnlyWhenTheAppProcessIsThere() {
        assertTrue(VdHelperMain.redeliverAfterDeath(RunningAppProcessInfo.IMPORTANCE_FOREGROUND));
        assertTrue(VdHelperMain.redeliverAfterDeath(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE));
        assertTrue(VdHelperMain.redeliverAfterDeath(RunningAppProcessInfo.IMPORTANCE_CACHED));
        assertFalse(VdHelperMain.redeliverAfterDeath(RunningAppProcessInfo.IMPORTANCE_GONE));
        assertFalse(VdHelperMain.redeliverAfterDeath(null));
        assertFalse(VdHelperMain.redeliverAfterDeath(0));
    }
}
