/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/test/kotlin/com/wangzan101/mika/core/device/adb/CryptoTest.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：Kotlin→Java；黄金向量文件 spake2-vectors.txt 原样复制（由 BoringSSL 参考实现生成）。
 *
 * Mika
 * Copyright 2026 wangzan101
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.AEADBadTagException;

public class AdbCryptoTest {
    private static byte[] hex(String s) {
        return EdPoint.hex(s);
    }

    private static String hexs(byte[] b) {
        return EdPoint.hex(b);
    }

    // RFC 8032 §7.1 TEST 1–3：{secret, public, message, signature}
    private static final String[][] RFC8032 = {
        {"9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "",
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"},
        {"4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72",
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"},
        {"c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7",
            "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025", "af82",
            "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a"},
    };

    @Test
    public void publicKeyFromSecretMatchesRfc8032() throws Exception {
        for (String[] v : RFC8032) {
            byte[] h = MessageDigest.getInstance("SHA-512").digest(hex(v[0]));
            byte[] a = java.util.Arrays.copyOf(h, 32);
            a[0] = (byte) (a[0] & 248);
            a[31] = (byte) ((a[31] & 127) | 64);
            assertEquals(v[1], hexs(EdPoint.BASE.times(EdPoint.fromLe(a)).encode()));
        }
    }

    /** 验签等式 [S]B = R + [k]A 同时考验解码、加法和任意点的标量乘。 */
    @Test
    public void signatureEquationHoldsForRfc8032Vectors() throws Exception {
        for (String[] v : RFC8032) {
            byte[] sig = hex(v[3]);
            EdPoint r = EdPoint.decode(java.util.Arrays.copyOf(sig, 32));
            EdPoint pub = EdPoint.decode(hex(v[1]));
            BigInteger s = EdPoint.fromLe(java.util.Arrays.copyOfRange(sig, 32, 64));
            MessageDigest sha = MessageDigest.getInstance("SHA-512");
            sha.update(java.util.Arrays.copyOf(sig, 32));
            sha.update(hex(v[1]));
            sha.update(hex(v[2]));
            BigInteger k = EdPoint.fromLe(sha.digest()).mod(EdPoint.L);
            assertEquals(EdPoint.BASE.times(s), r.add(pub.times(k)));
            assertNotEquals(EdPoint.BASE.times(s), r.add(pub.times(k.add(BigInteger.ONE))));
        }
    }

    @Test
    public void groupLaws() {
        EdPoint b = EdPoint.BASE;
        assertEquals(EdPoint.IDENTITY, b.times(EdPoint.L));
        assertEquals(b.times(BigInteger.valueOf(5)), b.add(b).add(b).add(b).add(b));
        assertEquals(EdPoint.IDENTITY, b.subtract(b));
        assertEquals(b, EdPoint.decode(b.encode()));
        assertEquals("5866666666666666666666666666666666666666666666666666666666666666", hexs(b.encode()));
    }

    @Test
    public void decodeRejectsBadEncodings() {
        assertNull(EdPoint.decode(EdPoint.toLe(EdPoint.P, 32)));
        assertNull(EdPoint.decode(EdPoint.toLe(BigInteger.valueOf(2), 32)));
        byte[] negZero = new byte[32];
        negZero[0] = 1;
        negZero[31] = (byte) 0x80;
        assertNull(EdPoint.decode(negZero));
        assertNull(EdPoint.decode(new byte[31]));
    }

    @Test
    public void mAndNDeriveFromSeeds() {
        assertEquals(Spake2.M, Spake2.derivePoint(Spake2.SEED_M));
        assertEquals(Spake2.N, Spake2.derivePoint(Spake2.SEED_N));
        assertEquals("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e", hexs(Spake2.derivePoint(Spake2.SEED_M).encode()));
        assertEquals("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778", hexs(Spake2.derivePoint(Spake2.SEED_N).encode()));
    }

    /** 与参考实现源码里写死的坐标逐一比对。 */
    @Test
    public void mAndNMatchHardCodedReferenceValues() {
        BigInteger[] m = Spake2.M.affine();
        assertEquals(new BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"), m[0]);
        assertEquals(new BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114"), m[1]);
        BigInteger[] n = Spake2.N.affine();
        assertEquals(new BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"), n[0]);
        assertEquals(new BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000"), n[1]);
        assertEquals("c8a663c597f1ee40ab6242ee256f326c752ca7d3bd323b1e119cbd04a9786f45", hexs(EdPoint.toLe(m[0], 32)));
        assertEquals("201bc5b343177110441e73b3ae3fbf9ff544c8138fd101c28a1a6dea4d005d6e", hexs(EdPoint.toLe(n[0], 32)));
    }

    private List<Map<String, String>> cases() throws IOException {
        String text;
        try (InputStream in = getClass().getResourceAsStream("/adb/spake2-vectors.txt")) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        List<Map<String, String>> out = new ArrayList<>();
        for (String block : text.split("\n\n")) {
            Map<String, String> m = new LinkedHashMap<>();
            for (String line : block.split("\n")) {
                if (line.isBlank() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                m.put(line.substring(0, eq), line.substring(eq + 1).trim());
            }
            if (!m.isEmpty()) out.add(m);
        }
        return out;
    }

    /** 黄金向量：由设备上用的 BoringSSL 参考实现生成（Mika 仓库原样带来）。 */
    @Test
    public void matchesReferenceImplementation() throws Exception {
        List<Map<String, String>> all = cases();
        assertEquals(8, all.size());
        int matched = 0;
        for (Map<String, String> c : all) {
            PairingAuth alice = PairingAuth.client(hex(c.get("alice_password")), hex(c.get("alice_seed")));
            PairingAuth bob = PairingAuth.server(hex(c.get("bob_password")), hex(c.get("bob_seed")));
            assertEquals(c.get("alice_msg"), hexs(alice.message()));
            assertEquals(c.get("bob_msg"), hexs(bob.message()));

            Spake2 aliceSpake = new Spake2(Spake2.Role.ALICE, PairingAuth.CLIENT_NAME, PairingAuth.SERVER_NAME);
            aliceSpake.generateMessage(hex(c.get("alice_password")), hex(c.get("alice_seed")));
            byte[] aliceKey = aliceSpake.processMessage(hex(c.get("bob_msg")));
            Spake2 bobSpake = new Spake2(Spake2.Role.BOB, PairingAuth.SERVER_NAME, PairingAuth.CLIENT_NAME);
            bobSpake.generateMessage(hex(c.get("bob_password")), hex(c.get("bob_seed")));
            byte[] bobKey = bobSpake.processMessage(hex(c.get("alice_msg")));
            assertEquals(c.get("alice_key"), hexs(aliceKey));
            assertEquals(c.get("bob_key"), hexs(bobKey));
            assertEquals(c.get("alice_aes_key"),
                    hexs(Hkdf.sha256(aliceKey, null, "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.US_ASCII), 16)));

            alice.initCipher(bob.message());
            bob.initCipher(alice.message());
            byte[] plain = hex(c.get("plaintext"));
            byte[] s0 = alice.encrypt(plain);
            byte[] s1 = alice.encrypt(plain);
            assertEquals(c.get("alice_sealed0"), hexs(s0));
            assertEquals(c.get("alice_sealed1"), hexs(s1));
            if (c.get("alice_password").equals(c.get("bob_password"))) {
                assertEquals(c.get("alice_key"), c.get("bob_key"));
                assertArrayEquals(plain, bob.decrypt(s0));
                assertArrayEquals(plain, bob.decrypt(s1));
                matched++;
            } else {
                assertNotEquals(c.get("alice_key"), c.get("bob_key"));
                assertThrows(AEADBadTagException.class, () -> bob.decrypt(s0));
            }
        }
        assertEquals(7, matched);
    }

    private static byte[] pw(String code) {
        byte[] c = code.getBytes(StandardCharsets.US_ASCII);
        byte[] out = java.util.Arrays.copyOf(c, c.length + 64);
        for (int i = 0; i < 64; i++) out[c.length + i] = (byte) i;
        return out;
    }

    @Test
    public void randomKeysAgreeAndWrongCodeDisagrees() throws Exception {
        PairingAuth c = PairingAuth.client(pw("654321"));
        PairingAuth s = PairingAuth.server(pw("654321"));
        c.initCipher(s.message());
        s.initCipher(c.message());
        byte[] msg = new byte[8192];
        for (int i = 0; i < msg.length; i++) msg[i] = (byte) (i * 7);
        assertArrayEquals(msg, s.decrypt(c.encrypt(msg)));
        assertArrayEquals(msg, c.decrypt(s.encrypt(msg)));

        PairingAuth wrong = PairingAuth.server(pw("654320"));
        PairingAuth c2 = PairingAuth.client(pw("654321"));
        c2.initCipher(wrong.message());
        wrong.initCipher(c2.message());
        byte[] sealed = c2.encrypt(msg);
        assertThrows(AEADBadTagException.class, () -> wrong.decrypt(sealed));
    }

    @Test
    public void sequenceNumbersMustLineUp() throws Exception {
        byte[] p = "000000".getBytes(StandardCharsets.US_ASCII);
        PairingAuth c = PairingAuth.client(p);
        PairingAuth s = PairingAuth.server(p);
        c.initCipher(s.message());
        s.initCipher(c.message());
        c.encrypt(new byte[] {1}); // 对方没收到这一条
        byte[] second = c.encrypt(new byte[] {2});
        assertThrows(AEADBadTagException.class, () -> s.decrypt(second));
    }

    @Test
    public void rejectsOffCurvePeerMessage() {
        PairingAuth c = PairingAuth.client("1".getBytes(StandardCharsets.US_ASCII));
        assertThrows(IllegalArgumentException.class, () -> c.initCipher(EdPoint.toLe(BigInteger.valueOf(2), 32)));
        PairingAuth c2 = PairingAuth.client("1".getBytes(StandardCharsets.US_ASCII));
        assertThrows(IllegalArgumentException.class, () -> c2.initCipher(new byte[16]));
    }

    @Test
    public void hkdfRfc5869Sha256Cases() {
        byte[] ikm22 = new byte[22];
        java.util.Arrays.fill(ikm22, (byte) 0x0b);
        byte[] salt13 = new byte[13];
        for (int i = 0; i < 13; i++) salt13[i] = (byte) i;
        byte[] info10 = new byte[10];
        for (int i = 0; i < 10; i++) info10[i] = (byte) (0xf0 + i);
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
                hexs(Hkdf.sha256(ikm22, salt13, info10, 42)));
        byte[] ikm80 = new byte[80];
        byte[] salt80 = new byte[80];
        byte[] info80 = new byte[80];
        for (int i = 0; i < 80; i++) {
            ikm80[i] = (byte) i;
            salt80[i] = (byte) (0x60 + i);
            info80[i] = (byte) (0xb0 + i);
        }
        assertEquals("b11e398dc80327a1c8e7f78c596a49344f012eda2d4efad8a050cc4c19afa97c59045a99cac7827271cb41c65e590e09da3275600c2f09b8367793a9aca3db71cc30c58179ec3e87c14c01d5c1f3434f1d87",
                hexs(Hkdf.sha256(ikm80, salt80, info80, 82)));
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
                hexs(Hkdf.sha256(ikm22, null, new byte[0], 42)));
    }
}
