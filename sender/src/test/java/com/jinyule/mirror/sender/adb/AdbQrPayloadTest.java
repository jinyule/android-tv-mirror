package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.PairQr;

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
            assertTrue(n, n.startsWith("studio-") && n.length() == 12 && AdbQrPayload.validName(n));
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
        char[] q = AdbQrPayload.content("example-session", pw);
        assertEquals("WIFI:T:ADB;S:example-session;P:Abc123def456;;", new String(q));
        assertTrue(PairQr.isValidQr(q));
        // O39：内容是 char[]，调用方用完清零；密码原数组不动
        AdbQrPayload.wipe(q);
        for (char c : q) assertEquals('\0', c);
        assertEquals("Abc123def456", new String(pw));
        // 要转义的字符（我们生成的名字和密码里没有，系统规则照做）
        assertEquals("WIFI:T:ADB;S:a-b;P:x\\;y\\:z\\\\w\\\"v\\,u;;", new String(AdbQrPayload.content("a-b", "x;y:z\\w\"v,u".toCharArray())));
        assertThrows(IllegalArgumentException.class, () -> AdbQrPayload.content("bad name", pw));
        assertThrows(IllegalArgumentException.class, () -> AdbQrPayload.content("studio-x", "123".toCharArray()));
    }

    /**
     * 第 30 轮（远处好扫）：我们生成的内容 42 字节，按 ZXing（系统扫码器多用它）编码是版本 3（29 模块）、纠错 M 还放得下；
     * 原来服务名随机 10 位、47 字节要版本 4（33 模块）。电视用 Nayuki 按「纠错 L 起、同版本能升就升」编出同样的 3-M。
     */
    @Test public void generatedContentFitsVersion3AtM() throws Exception {
        Random r = new Random(7);
        for (int i = 0; i < 50; i++) {
            char[] q = AdbQrPayload.content(AdbQrPayload.newServiceName(r), AdbQrPayload.newPassword(r));
            assertEquals(AdbQrPayload.CONTENT_LEN, q.length);
            String s = new String(q);
            assertEquals(3, com.google.zxing.qrcode.encoder.Encoder.encode(s,
                    com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M).getVersion().getVersionNumber());
            assertTrue("纠错 Q 放不下（版本 3 只能到 M）", com.google.zxing.qrcode.encoder.Encoder.encode(s,
                    com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.Q).getVersion().getVersionNumber() > 3);
        }
        String old = "WIFI:T:ADB;S:studio-k3j9x2m7qa;P:Xy7Qp2Lm9Rt4;;";
        assertEquals("改前 47 字节要版本 4", 4, com.google.zxing.qrcode.encoder.Encoder.encode(old,
                com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M).getVersion().getVersionNumber());
    }

    /** 密码熵不变：12 位、62 个字符（约 71.4 比特）；服务名不是秘密。 */
    @Test public void passwordEntropyUnchanged() {
        assertEquals(12, AdbQrPayload.PASSWORD_LEN);
        assertTrue(AdbQrPayload.PASSWORD_LEN * Math.log(62) / Math.log(2) > 71);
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
        assertTrue(AdbQrPayload.matches("studio-k3j9x2m7qa", "studio-k3j9x2m7qa"));
        assertTrue(AdbQrPayload.matches("studio-k3j9x2m7qa (2)", "studio-k3j9x2m7qa"));
        assertFalse(AdbQrPayload.matches("studio-k3j9x2m7qad", "studio-k3j9x2m7qa"));
        assertFalse(AdbQrPayload.matches("studio-k3j9x2m7qa (x)", "studio-k3j9x2m7qa"));
        assertFalse(AdbQrPayload.matches("studio-k3j9x2m7qa ()", "studio-k3j9x2m7qa"));
        assertFalse(AdbQrPayload.matches(null, "studio-k3j9x2m7qa"));
        assertFalse(AdbQrPayload.matches("studio-k3j9x2m7qa", ""));
    }

    @Test public void foreignIsNeitherOursNorTheCodeDialog() {
        assertTrue(AdbQrPayload.isForeign("studio-other", "studio-k3j9x2m7qa"));
        assertFalse(AdbQrPayload.isForeign("studio-k3j9x2m7qa (2)", "studio-k3j9x2m7qa"));
        assertFalse("配对码弹框的 adb- 服务不算陌生", AdbQrPayload.isForeign("adb-1234ABCD-xyz", "studio-k3j9x2m7qa"));
        assertFalse(AdbQrPayload.isForeign("", "studio-k3j9x2m7qa"));
    }

    /** baac8c74 / c942781c：传输长度、重名后缀和可清除内容。断言不输出凭据。 */
    @Test public void payloadProperty() {
        com.jinyule.mirror.proto.testing.Prop.forAll("qr payload", 200, r -> {
            Random rng = new Random(r.nextLong());
            String name = AdbQrPayload.newServiceName(rng);
            char[] pwd = AdbQrPayload.newPassword(rng);
            char[] payload = AdbQrPayload.content(name, pwd);
            try {
                assertTrue(AdbQrPayload.validName(name));
                assertEquals(12, pwd.length);
                assertEquals(42, payload.length);
                assertTrue(PairQr.isValidQr(payload));
                assertTrue(AdbQrPayload.matches(name + " (" + r.nextInt(2, 999) + ")", name));
                assertFalse(AdbQrPayload.matches(name + " (x)", name));
                assertTrue(AdbQrPayload.isForeign(name + "z", name));
            } finally {
                AdbQrPayload.wipe(pwd);
                AdbQrPayload.wipe(payload);
            }
            for (char c : pwd) assertTrue(c == 0);
            for (char c : payload) assertTrue(c == 0);
        });
    }
}
