package com.local.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

/** #25：助手里写死的几个动作（检视 M1：不对外开放任意命令）。 */
public class ShellOpsTest {
    private static final String PKG = "com.local.mirror.sender";

    private static final class Fake implements ShellOps.Runner {
        final List<List<String>> calls = new ArrayList<>();
        final Deque<ShellOps.Result> replies = new ArrayDeque<>();

        Fake reply(int exit, String out) {
            replies.add(new ShellOps.Result(exit, out));
            return this;
        }

        @Override
        public ShellOps.Result run(List<String> argv) {
            calls.add(argv);
            return replies.isEmpty() ? new ShellOps.Result(0, "") : replies.poll();
        }
    }

    @Test
    public void commandsAreFixedArgvWithoutShell() {
        assertEquals(Arrays.asList("pm", "grant", PKG, "android.permission.WRITE_SECURE_SETTINGS"),
                ShellOps.grantArgv(PKG, true));
        assertEquals(Arrays.asList("pm", "revoke", PKG, "android.permission.WRITE_SECURE_SETTINGS"),
                ShellOps.grantArgv(PKG, false));
        assertEquals(Arrays.asList("cmd", "deviceidle", "whitelist", "+" + PKG), ShellOps.idleArgv(PKG, true));
        assertEquals(Arrays.asList("cmd", "deviceidle", "whitelist", "-" + PKG), ShellOps.idleArgv(PKG, false));
        assertEquals(Arrays.asList("settings", "get", "global", "adb_allowed_connection_time"),
                ShellOps.getTimeoutArgv());
        assertEquals(Arrays.asList("settings", "put", "global", "adb_allowed_connection_time", "0"),
                ShellOps.putTimeoutArgv("0"));
        assertEquals(Arrays.asList("settings", "delete", "global", "adb_allowed_connection_time"),
                ShellOps.putTimeoutArgv(null));
    }

    @Test
    public void rejectsOddPackageNamesAndValues() {
        assertFalse(ShellOps.validPackage("a;rm -rf /"));
        assertFalse(ShellOps.validPackage("nodots"));
        assertFalse(ShellOps.validPackage(null));
        assertTrue(ShellOps.validPackage(PKG));
        assertFalse(ShellOps.validTimeout("0; reboot"));
        assertFalse(ShellOps.validTimeout("-1"));
        assertFalse(ShellOps.validTimeout(""));
        assertTrue(ShellOps.validTimeout("604800000"));
        try {
            new ShellOps(new Fake(), "x y");
            fail();
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void exitZeroWithErrorTextIsFailure() throws Exception {
        Fake f = new Fake().reply(0, "").reply(0, "Exception occurred while executing 'grant':\n")
                .reply(1, "").reply(0, "Error: unknown permission");
        ShellOps ops = new ShellOps(f, PKG);
        assertTrue(ops.setSecureSettingsGrant(true));
        assertFalse(ops.setSecureSettingsGrant(true));
        assertFalse(ops.setSecureSettingsGrant(false));
        assertFalse(ops.setSecureSettingsGrant(false));
        assertEquals(4, f.calls.size());
    }

    @Test
    public void idleWhitelistRemoveOfAbsentIsSuccess() throws Exception {
        Fake f = new Fake().reply(0, "Added: " + PKG).reply(255, "Package " + PKG + " not in whitelist")
                .reply(255, "Failure");
        ShellOps ops = new ShellOps(f, PKG);
        assertTrue(ops.setIdleWhitelist(true));
        assertTrue(ops.setIdleWhitelist(false));
        assertFalse(ops.setIdleWhitelist(true));
    }

    @Test
    public void timeoutParsing() throws Exception {
        Fake f = new Fake().reply(0, "null\n").reply(0, "604800000\n").reply(0, "garbage").reply(1, "");
        ShellOps ops = new ShellOps(f, PKG);
        assertNull(ops.getConnectionTimeout());
        assertEquals("604800000", ops.getConnectionTimeout());
        for (int i = 0; i < 2; i++) {
            try {
                ops.getConnectionTimeout();
                fail();
            } catch (IOException expected) {
            }
        }
    }

    @Test
    public void putReadsBackToVerify() throws Exception {
        Fake f = new Fake().reply(0, "").reply(0, "0").reply(0, "").reply(0, "604800000").reply(0, "").reply(0, "null")
                .reply(1, "");
        ShellOps ops = new ShellOps(f, PKG);
        assertTrue(ops.putConnectionTimeout("0"));
        // 写了但读回来不对（有的 ROM 不让写）
        assertFalse(ops.putConnectionTimeout("0"));
        assertTrue(ops.putConnectionTimeout(null));
        assertFalse(ops.putConnectionTimeout("0"));
        assertEquals(7, f.calls.size());
        try {
            ops.putConnectionTimeout("1 2");
            fail();
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void wirelessDebuggingWritesThenReadsBack() throws Exception {
        Fake f = new Fake().reply(0, "").reply(0, "1\n").reply(0, "").reply(0, "0").reply(1, "");
        ShellOps ops = new ShellOps(f, PKG);
        assertTrue(ops.setWirelessDebugging(true));
        assertEquals(Arrays.asList("settings", "put", "global", "adb_wifi_enabled", "1"), f.calls.get(0));
        assertEquals(Arrays.asList("settings", "get", "global", "adb_wifi_enabled"), f.calls.get(1));
        // 被系统拨回
        assertFalse(ops.setWirelessDebugging(true));
        assertFalse(ops.setWirelessDebugging(false));
    }
}
