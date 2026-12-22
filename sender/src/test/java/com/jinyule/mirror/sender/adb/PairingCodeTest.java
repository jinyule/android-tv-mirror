package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** 配对码和端口的整理（PairingCode）。 */
public class PairingCodeTest {
    @Test
    public void plainSixDigits() {
        assertEquals("123456", PairingCode.normalize("123456"));
        assertEquals("000000", PairingCode.normalize("000000"));
    }

    @Test
    public void spacesAndDashesAreDropped() {
        assertEquals("123456", PairingCode.normalize(" 123 456 "));
        assertEquals("123456", PairingCode.normalize("123-456"));
        assertEquals("123456", PairingCode.normalize("12\t34\n56"));
        // 全角空格、全角横线、连字号、不断行连字号、短横、长横
        assertEquals("123456", PairingCode.normalize("123\u3000456"));
        assertEquals("123456", PairingCode.normalize("123－456"));
        assertEquals("123456", PairingCode.normalize("12‐34‑56"));
        assertEquals("123456", PairingCode.normalize("123–456"));
        assertEquals("123456", PairingCode.normalize("123—456"));
    }

    @Test
    public void fullWidthDigitsBecomeAscii() {
        assertEquals("123456", PairingCode.normalize("１２３４５６"));
        assertEquals("123456", PairingCode.normalize("１２３ ４５６"));
        assertEquals("098765", PairingCode.normalize("０９８７６５"));
    }

    @Test
    public void wrongLengthOrNonDigitsAreRejected() {
        assertNull(PairingCode.normalize(null));
        assertNull(PairingCode.normalize(""));
        assertNull(PairingCode.normalize("   "));
        assertNull(PairingCode.normalize("12345"));
        assertNull(PairingCode.normalize("1234567"));
        assertNull(PairingCode.normalize("12a456"));
        assertNull(PairingCode.normalize("123.456"));
        // 别的书写系统的数字不认
        assertNull(PairingCode.normalize("١٢٣٤٥٦"));
    }

    @Test
    public void port() {
        assertEquals(Integer.valueOf(37123), PairingCode.port("37123"));
        assertEquals(Integer.valueOf(1), PairingCode.port(" 1 "));
        assertEquals(Integer.valueOf(65535), PairingCode.port("65535"));
        assertNull(PairingCode.port(null));
        assertNull(PairingCode.port(""));
        assertNull(PairingCode.port("0"));
        assertNull(PairingCode.port("65536"));
        assertNull(PairingCode.port("-1"));
        assertNull(PairingCode.port("12a"));
        assertNull(PairingCode.port("999999999999"));
    }
}
