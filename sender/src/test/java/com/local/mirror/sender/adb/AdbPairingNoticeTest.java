package com.local.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 配对通知模型和再提醒间隔（AdbPairingNotice）。 */
public class AdbPairingNoticeTest {
    @Test
    public void loudEnterCodeRealertsAt8_20_40ThenStops() {
        AdbPairingNotice n = AdbPairingNotice.enterCode(37123, null, false);
        assertEquals(Long.valueOf(8_000L), AdbPairingNotice.realertAfter(n, 0));
        assertEquals(Long.valueOf(20_000L), AdbPairingNotice.realertAfter(n, 1));
        assertEquals(Long.valueOf(40_000L), AdbPairingNotice.realertAfter(n, 2));
        assertNull(AdbPairingNotice.realertAfter(n, 3));
        assertNull(AdbPairingNotice.realertAfter(n, -1));
        assertEquals(3, AdbPairingNotice.MAX_REALERTS);
    }

    @Test
    public void errorEnterCodeAlsoRealerts() {
        AdbPairingNotice n = AdbPairingNotice.enterCode(37123, AdbPairingNotice.WRONG_CODE, false);
        assertEquals(Long.valueOf(8_000L), AdbPairingNotice.realertAfter(n, 0));
    }

    @Test
    public void quietAndOtherNoticesNeverRealert() {
        assertNull(AdbPairingNotice.realertAfter(AdbPairingNotice.enterCode(null, null, true), 0));
        assertNull(AdbPairingNotice.realertAfter(AdbPairingNotice.WORKING, 0));
        assertNull(AdbPairingNotice.realertAfter(AdbPairingNotice.DONE, 0));
        assertNull(AdbPairingNotice.realertAfter(new AdbPairingNotice.Problem("x"), 0));
        assertNull(AdbPairingNotice.realertAfter(null, 0));
    }

    @Test
    public void enterCodeEqualityAndText() {
        assertEquals(AdbPairingNotice.enterCode(1, null, false), AdbPairingNotice.enterCode(1, null, false));
        assertEquals(AdbPairingNotice.enterCode(1, null, false).hashCode(), AdbPairingNotice.enterCode(1, null, false).hashCode());
        assertNotEquals(AdbPairingNotice.enterCode(1, null, false), AdbPairingNotice.enterCode(2, null, false));
        assertNotEquals(AdbPairingNotice.enterCode(1, null, false), AdbPairingNotice.enterCode(1, null, true));
        assertNotEquals(AdbPairingNotice.enterCode(1, null, false), AdbPairingNotice.enterCode(1, "e", false));
        assertEquals(AdbPairingNotice.ENTER_TEXT, AdbPairingNotice.enterCode(null, null, true).text());
        assertEquals(AdbPairingNotice.WRONG_CODE, AdbPairingNotice.enterCode(1, AdbPairingNotice.WRONG_CODE, false).text());
        assertEquals(new AdbPairingNotice.Problem("a"), new AdbPairingNotice.Problem("a"));
        assertNotEquals(AdbPairingNotice.WORKING, AdbPairingNotice.DONE);
    }

    /** 日志里的类型名不带秘密，能看出有没有端口、是不是静默。 */
    @Test
    public void kindIsReadable() {
        String k = AdbPairingNotice.enterCode(null, null, true).kind();
        assertTrue(k.contains("未找到端口"));
        assertTrue(k.contains("静默"));
        assertTrue(AdbPairingNotice.enterCode(37123, null, false).kind().contains("37123"));
        assertFalse(AdbPairingNotice.enterCode(37123, null, false).kind().contains("静默"));
    }

    /** 文案是大白话：不出现 adb、端口、shell。 */
    @Test
    public void copyAvoidsJargon() {
        String[] texts = {AdbPairingNotice.CHANNEL_NAME, AdbPairingNotice.CHANNEL_DESCRIPTION, AdbPairingNotice.ENTER_TITLE,
                AdbPairingNotice.ENTER_TEXT, AdbPairingNotice.INPUT_LABEL, AdbPairingNotice.ACTION, AdbPairingNotice.WINDOW_FOUND,
                AdbPairingNotice.WORKING_TITLE, AdbPairingNotice.DONE_TITLE, AdbPairingNotice.DONE_TEXT, AdbPairingNotice.PROBLEM_TEXT,
                AdbPairingNotice.CODE_INVALID, AdbPairingNotice.WRONG_CODE, AdbPairingNotice.WINDOW_NOT_FOUND,
                AdbPairingNotice.PAIR_FAILED, AdbPairingNotice.NEED_ANDROID_12, AdbPairingNotice.KEY_FAILED};
        for (String t : texts) {
            String low = t.toLowerCase(java.util.Locale.ROOT);
            assertFalse(t, low.contains("adb"));
            assertFalse(t, low.contains("shell"));
            assertFalse(t, t.contains("端口"));
        }
    }
}
