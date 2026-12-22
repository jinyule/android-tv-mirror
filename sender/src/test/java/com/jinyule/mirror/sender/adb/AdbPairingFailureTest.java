package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.adb.AdbPairingCoordinator.Fallback.Kind;

import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

/** 失败分类 → P 编号、会不会结束会话、页面变体（IMPL-SPEC §12.10.6）。 */
public class AdbPairingFailureTest {
    @Test public void pairingResults() {
        assertNull(AdbPairingFailure.ofPairing(Kind.SUCCESS));
        assertEquals(AdbPairingFailure.WRONG_CODE, AdbPairingFailure.ofPairing(Kind.WRONG_CODE));
        assertEquals(AdbPairingFailure.NO_WINDOW, AdbPairingFailure.ofPairing(Kind.NOT_FOUND));
        assertEquals(AdbPairingFailure.PAIR_FAILED, AdbPairingFailure.ofPairing(Kind.FAILED));
        assertEquals(AdbPairingFailure.UNKNOWN, AdbPairingFailure.ofPairing(null));
    }

    @Test public void pairingReasons() {
        assertEquals(AdbPairingFailure.WRONG_CODE, AdbPairingFailure.ofPairingReason(AdbPairingException.Reason.WRONG_CODE));
        assertEquals(AdbPairingFailure.NO_WINDOW, AdbPairingFailure.ofPairingReason(AdbPairingException.Reason.CONNECT_FAILED));
        assertEquals(AdbPairingFailure.PAIR_FAILED, AdbPairingFailure.ofPairingReason(AdbPairingException.Reason.TLS_FAILED));
        assertEquals(AdbPairingFailure.PAIR_FAILED, AdbPairingFailure.ofPairingReason(AdbPairingException.Reason.PROTOCOL));
        assertEquals(AdbPairingFailure.PAIR_FAILED, AdbPairingFailure.ofPairingReason(AdbPairingException.Reason.NOT_LOCAL));
        assertEquals(AdbPairingFailure.UNKNOWN, AdbPairingFailure.ofPairingReason(null));
    }

    @Test public void connectReasons() {
        assertEquals(AdbPairingFailure.REVOKED, AdbPairingFailure.ofConnect(AdbConnectionException.Reason.UNAUTHORIZED));
        assertEquals(AdbPairingFailure.HELPER_FAILED, AdbPairingFailure.ofConnect(AdbConnectionException.Reason.CONNECT_FAILED));
        assertEquals(AdbPairingFailure.HELPER_FAILED, AdbPairingFailure.ofConnect(AdbConnectionException.Reason.TLS_FAILED));
    }

    @Test public void notificationResults() {
        assertNull(AdbPairingFailure.ofNotif(AdbPairingNotifCheck.Result.OK));
        assertNull(AdbPairingFailure.ofNotif(null));
        assertEquals(AdbPairingFailure.NOTIF_PERMISSION, AdbPairingFailure.ofNotif(AdbPairingNotifCheck.Result.NO_PERMISSION));
        assertEquals(AdbPairingFailure.NOTIF_PERMISSION, AdbPairingFailure.ofNotif(AdbPairingNotifCheck.Result.PERMISSION_BLOCKED));
        assertEquals(AdbPairingFailure.NOTIF_OFF, AdbPairingFailure.ofNotif(AdbPairingNotifCheck.Result.OFF));
        assertEquals(AdbPairingFailure.NOTIF_LOW, AdbPairingFailure.ofNotif(AdbPairingNotifCheck.Result.LOW));
    }

    @Test public void autoOnResults() {
        assertNull(AdbPairingFailure.ofAutoOn(WirelessDebugAutoOn.Outcome.ON));
        assertNull(AdbPairingFailure.ofAutoOn(null));
        assertEquals(AdbPairingFailure.WIRELESS_NOT_ALLOWED, AdbPairingFailure.ofAutoOn(WirelessDebugAutoOn.Outcome.NOT_ALLOWED));
        assertEquals(AdbPairingFailure.WIRELESS_NOT_ALLOWED, AdbPairingFailure.ofAutoOn(WirelessDebugAutoOn.Outcome.REFUSED));
        assertEquals(AdbPairingFailure.NO_WIFI, AdbPairingFailure.ofAutoOn(WirelessDebugAutoOn.Outcome.NO_WIFI));
        assertEquals(AdbPairingFailure.NO_WIRELESS, AdbPairingFailure.ofAutoOn(WirelessDebugAutoOn.Outcome.UNSUPPORTED));
        assertEquals(AdbPairingFailure.WIRELESS_OFF, AdbPairingFailure.ofAutoOn(WirelessDebugAutoOn.Outcome.SKIPPED));
        assertEquals(AdbPairingFailure.WIRELESS_OFF, AdbPairingFailure.ofAutoOn(WirelessDebugAutoOn.Outcome.WAIT));
    }

    /** 每一类 P 都有，编号对得上；「原地重填」的不结束会话。 */
    @Test public void everyCategoryOfSpecIsCovered() {
        Set<String> codes = new HashSet<>();
        for (AdbPairingFailure f : AdbPairingFailure.values()) codes.add(f.code);
        for (String c : new String[] {"P1", "P2", "P3", "P4", "P5a", "P5b", "P5c", "P6", "P7", "P8", "P9", "P10", "P11", "P12", "P13", "P14"}) {
            assertTrue(c, codes.contains(c));
        }
        assertFalse(AdbPairingFailure.BAD_FORMAT.endsSession);
        assertFalse(AdbPairingFailure.WRONG_CODE.endsSession);
        assertFalse(AdbPairingFailure.NO_WINDOW.endsSession);
        assertFalse(AdbPairingFailure.PAIR_FAILED.endsSession);
        assertFalse(AdbPairingFailure.SCREEN_LOCKED.endsSession);
        assertEquals("P3", AdbPairingFailure.SCREEN_LOCKED.code);
        assertFalse(AdbPairingFailure.NOTIF_LOW.endsSession);
        assertFalse(AdbPairingFailure.GRANT_REFUSED.endsSession);
        assertTrue(AdbPairingFailure.TIMEOUT.endsSession);
        assertTrue(AdbPairingFailure.NO_WIFI.endsSession);
        assertTrue(AdbPairingFailure.NOTIF_PERMISSION.endsSession);
        assertTrue(AdbPairingFailure.NOTIF_OFF.endsSession);
    }

    @Test public void pageReasonsMatchDebugExtras() {
        assertEquals("code", AdbPairingFailure.WRONG_CODE.pageReason);
        assertEquals("window", AdbPairingFailure.NO_WINDOW.pageReason);
        assertEquals("locked", AdbPairingFailure.SCREEN_LOCKED.pageReason);
        assertEquals("timeout", AdbPairingFailure.TIMEOUT.pageReason);
        assertEquals("nowifi", AdbPairingFailure.NO_WIFI.pageReason);
        assertEquals("unknown", AdbPairingFailure.PAIR_FAILED.pageReason);
        assertEquals("perm", AdbPairingFailure.NOTIF_PERMISSION.pageReason);
        assertEquals("off", AdbPairingFailure.NOTIF_OFF.pageReason);
        assertEquals("low", AdbPairingFailure.NOTIF_LOW.pageReason);
        assertEquals("na", AdbPairingFailure.WIRELESS_NOT_ALLOWED.pageReason);
        assertEquals("stopped", AdbPairingFailure.HELPER_STOPPED.pageReason);
        assertEquals("key", AdbPairingFailure.KEY_UNREADABLE.pageReason);
        assertNull(AdbPairingFailure.BAD_FORMAT.pageReason);
    }

    @Test public void parse() {
        for (AdbPairingFailure f : AdbPairingFailure.values()) assertEquals(f, AdbPairingFailure.parse(f.name()));
        assertNull(AdbPairingFailure.parse(""));
        assertNull(AdbPairingFailure.parse(null));
        assertNull(AdbPairingFailure.parse("GONE"));
    }

    /** 二维码版（DESIGN-qr-pairing §5.2、§5.3）：P15–P18，V66 的变体名；「没找到自己的服务」不结束会话。 */
    @Test public void qrFailures() {
        assertEquals("tvoff", AdbPairingFailure.QR_TV_UNREACHABLE.pageReason);
        assertEquals("tvold", AdbPairingFailure.QR_TV_UNSUPPORTED.pageReason);
        assertEquals("tvbusy", AdbPairingFailure.QR_TV_BUSY.pageReason);
        assertEquals("tvclosed", AdbPairingFailure.QR_TV_CLOSED.pageReason);
        assertEquals("failed", AdbPairingFailure.QR_FAILED.pageReason);
        assertEquals("hijack", AdbPairingFailure.QR_HIJACK.pageReason);
        assertEquals("P18", AdbPairingFailure.QR_HIJACK.code);
        assertFalse(AdbPairingFailure.QR_NOT_FOUND.endsSession);
        assertNull(AdbPairingFailure.ofQrPairing(AdbPairingCoordinator.Fallback.Kind.SUCCESS));
        assertEquals(AdbPairingFailure.QR_HIJACK, AdbPairingFailure.ofQrPairing(AdbPairingCoordinator.Fallback.Kind.WRONG_CODE));
        assertEquals(AdbPairingFailure.QR_HIJACK, AdbPairingFailure.ofQrPairing(AdbPairingCoordinator.Fallback.Kind.NOT_FOUND));
        assertEquals(AdbPairingFailure.QR_FAILED, AdbPairingFailure.ofQrPairing(AdbPairingCoordinator.Fallback.Kind.FAILED));
        assertEquals(AdbPairingFailure.QR_TV_BUSY, AdbPairingFailure.ofQrRefused("busy"));
        assertEquals(AdbPairingFailure.QR_TV_BUSY, AdbPairingFailure.ofQrRefused("rate"));
        assertEquals(AdbPairingFailure.QR_TV_BUSY, AdbPairingFailure.ofQrRefused("prompt"));
        assertEquals(AdbPairingFailure.QR_TV_BUSY, AdbPairingFailure.ofQrRefused("error"));
        assertEquals(AdbPairingFailure.QR_TV_UNSUPPORTED, AdbPairingFailure.ofQrRefused("version"));
        assertEquals(AdbPairingFailure.QR_TV_UNSUPPORTED, AdbPairingFailure.ofQrRefused("bad"));
    }
}
