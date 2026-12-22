package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import com.jinyule.mirror.sender.adb.WirelessDebugSwitch;

import org.junit.Test;

/** 经助手写设置只放行无线调试开关 0 / 1（检视 M1）。 */
public class EngBHooksTest {
    @Test
    public void onlyWirelessDebuggingZeroOrOne() {
        assertEquals(Boolean.TRUE, EngBHooks.allowedWrite("adb_wifi_enabled", "1"));
        assertEquals(Boolean.FALSE, EngBHooks.allowedWrite("adb_wifi_enabled", " 0 "));
        assertNull(EngBHooks.allowedWrite("adb_wifi_enabled", "2"));
        assertNull(EngBHooks.allowedWrite("adb_wifi_enabled", "1; reboot"));
        assertNull(EngBHooks.allowedWrite("adb_wifi_enabled", null));
        assertNull(EngBHooks.allowedWrite("adb_allowed_connection_time", "0"));
        assertNull(EngBHooks.allowedWrite("adb_enabled", "1"));
        assertNull(EngBHooks.allowedWrite(null, "1"));
    }

    /** 集成后直接调 ENG-B（不再反射）：助手不在时写入器报没就绪、写入失败；不放行的键不碰助手。 */
    @Test
    public void writerWithoutHelper() throws Exception {
        WirelessDebugSwitch.HelperWriter w = EngBHooks.writer(() -> null);
        assertFalse(w.ready());
        assertFalse(w.putGlobal("adb_wifi_enabled", "1"));
        assertFalse(w.putGlobal("adb_allowed_connection_time", "0"));
        EngBHooks.setHelperWriter(() -> null, true);
        EngBHooks.setHelperWriter(null, false);
    }
}
