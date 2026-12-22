package com.jinyule.mirror.sender.vd;

import static com.jinyule.mirror.sender.vd.ShizukuStatus.ATTACH_FAILED;
import static com.jinyule.mirror.sender.vd.ShizukuStatus.ATTACH_OK;
import static com.jinyule.mirror.sender.vd.ShizukuStatus.ATTACH_PENDING;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ShizukuStatusTest {
    private static ShizukuStatus c(int sdk, boolean installed, boolean alive, int attach, int ver, boolean granted, boolean deny) {
        return ShizukuStatus.classify(sdk, installed, alive, attach, ver, granted, deny);
    }

    @Test
    public void oldAndroidIsUnsupportedEvenIfReady() {
        assertEquals(ShizukuStatus.UNSUPPORTED_ANDROID, c(29, true, true, ATTACH_OK, 13, true, false));
    }

    @Test
    public void installAndRunState() {
        assertEquals(ShizukuStatus.NOT_INSTALLED, c(36, false, false, ATTACH_PENDING, -1, false, false));
        // 装了但没启动，包括手机重启后没重新激活
        assertEquals(ShizukuStatus.NOT_RUNNING, c(36, true, false, ATTACH_PENDING, -1, false, false));
        // 收到 binder 就算没装管理器（Sui）也继续
        assertEquals(ShizukuStatus.CONNECTING, c(36, false, true, ATTACH_PENDING, -1, false, false));
    }

    @Test
    public void serverVersion() {
        assertEquals(ShizukuStatus.SERVER_TOO_OLD, c(36, true, true, ATTACH_FAILED, -1, false, false));
        assertEquals(ShizukuStatus.SERVER_TOO_OLD, c(36, true, true, ATTACH_OK, 10, true, false));
    }

    @Test
    public void permission() {
        assertEquals(ShizukuStatus.NEED_PERMISSION, c(36, true, true, ATTACH_OK, 13, false, false));
        assertEquals(ShizukuStatus.PERMISSION_DENIED, c(36, true, true, ATTACH_OK, 13, false, true));
        ShizukuStatus ok = c(30, true, true, ATTACH_OK, 11, true, false);
        assertEquals(ShizukuStatus.READY, ok);
        assertTrue(ok.ready());
    }

    @Test
    public void everyStatusHasChineseHint() {
        for (ShizukuStatus s : ShizukuStatus.values()) assertTrue(s.hint.length() > 3);
    }
}
