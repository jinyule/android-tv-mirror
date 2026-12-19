package com.local.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.local.mirror.proto.PairQr;

import org.junit.Test;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;

/** 二维码内容、服务名和密码（DESIGN-qr-pairing §8.1、§8.3）。 */
public class AdbQrPayloadTest {
    @Test public void namesAndPasswordsAreFreshAndWellFormed() {
        Random r = AdbQrPayload.secureRandom();
        Set<String> names = new HashSet<>();
        Set<String> pws = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            String n = AdbQrPayload.newServiceName(r);
            char[] p = AdbQrPayload.newPassword(r);
            assertTrue(n, n.startsWith("studio-") && n.length() == 17 && AdbQrPayload.validName(n));
            assertEquals(12, p.length);
            assertTrue(AdbQrPayload.validPassword(p));
            for (char c : p) assertTrue(Character.isLetterOrDigit(c) && c < 0x80);
            names.add(n);
            pws.add(new String(p));
        }
        assertEquals("每次都是新的", 200, names.size());
        assertEquals(200, pws.size());
    }

    @Test public void contentIsAospFormatAndAcceptedByCommon() {
        char[] pw = "Abc123def456".toCharArray();
        String q = AdbQrPayload.content("example-session", pw);
        assertEquals("WIFI:T:ADB;S:example-session;P:Abc123def456;;", q);
        assertTrue(PairQr.isValidQr(q));
        assertThrows(IllegalArgumentException.class, () -> AdbQrPayload.content("bad name", pw));
        assertThrows(IllegalArgumentException.class, () -> AdbQrPayload.content("studio-x", "123".toCharArray()));
    }

    @Test public void wipeZeroesSecret() {
        char[] pw = AdbQrPayload.newPassword(new Random(1));
        AdbQrPayload.wipe(pw);
        for (char c : pw) assertEquals('\0', c);
        AdbQrPayload.wipe(null);
        byte[] b = AdbQrPayload.secretBytes("Ab1".toCharArray());
        assertEquals('A', b[0]);
    }

    @Test public void matchesOwnNameAndMdnsRenameOnly() {
        assertTrue(AdbQrPayload.matches("studio-abc", "studio-abc"));
        assertTrue(AdbQrPayload.matches("studio-abc (2)", "studio-abc"));
        assertFalse(AdbQrPayload.matches("studio-abcd", "studio-abc"));
        assertFalse(AdbQrPayload.matches("studio-abc (x)", "studio-abc"));
        assertFalse(AdbQrPayload.matches("studio-abc ()", "studio-abc"));
        assertFalse(AdbQrPayload.matches(null, "studio-abc"));
        assertFalse(AdbQrPayload.matches("studio-abc", ""));
    }

    @Test public void foreignIsNeitherOursNorTheCodeDialog() {
        assertTrue(AdbQrPayload.isForeign("studio-other", "studio-abc"));
        assertFalse(AdbQrPayload.isForeign("studio-abc (2)", "studio-abc"));
        assertFalse("配对码弹框的 adb- 服务不算陌生", AdbQrPayload.isForeign("adb-1234ABCD-xyz", "studio-abc"));
        assertFalse(AdbQrPayload.isForeign("", "studio-abc"));
    }
}
