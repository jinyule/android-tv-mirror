/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/Spake2.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：默认参数改成重载；seed 版 generateMessage 只给测试和 PairingAuth 用（包内可见）；算法不变。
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

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

/**
 * adb 无线配对用的 SPAKE2 变体（edwards25519 + SHA-512）。必须和设备上的实现逐字节一致：
 * <ul>
 * <li>私钥 = (64 字节随机数 mod L) × 8，乘以余因子；</li>
 * <li>口令标量 = SHA-512(口令) mod L，再按低三位依次加 L、2L、4L，使它成为 8 的倍数（与设备端的历史修正一致）；</li>
 * <li>发送 P* = 私钥·B + 口令标量·(甲方用 M，乙方用 N)；</li>
 * <li>共享密钥 = SHA-512(每段带 8 字节小端长度前缀：甲名、乙名、甲消息、乙消息、私钥·(Q* − 口令标量·对方常量)、SHA-512(口令))。</li>
 * </ul>
 * M、N 由公开种子串推导，见 {@link #SEED_M}/{@link #SEED_N}；测试里重新推导并核对。
 */
public final class Spake2 {
    public enum Role { ALICE, BOB }

    static final String SEED_M = "edwards25519 point generation seed (M)";
    static final String SEED_N = "edwards25519 point generation seed (N)";
    static final EdPoint M = point("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e");
    static final EdPoint N = point("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778");

    private final Role role;
    private final byte[] myName;
    private final byte[] theirName;
    private BigInteger privateKey;
    private BigInteger passwordScalar;
    private byte[] passwordHash;
    private byte[] myMsg;
    private boolean done;

    public Spake2(Role role, byte[] myName, byte[] theirName) {
        this.role = role;
        this.myName = myName.clone();
        this.theirName = theirName.clone();
    }

    public byte[] generateMessage(byte[] password, SecureRandom random) {
        byte[] seed = new byte[64];
        random.nextBytes(seed);
        return generateMessage(password, seed);
    }

    /** {@code seed} 是 64 字节随机数；只有测试传入固定值。 */
    byte[] generateMessage(byte[] password, byte[] seed) {
        if (myMsg != null) throw new IllegalStateException("message already generated");
        if (seed.length != 64) throw new IllegalArgumentException("seed must be 64 bytes");
        BigInteger priv = EdPoint.fromLe(seed).mod(EdPoint.L).shiftLeft(3);
        byte[] hash = sha512().digest(password);
        BigInteger s = EdPoint.fromLe(hash).mod(EdPoint.L);
        if (s.testBit(0)) s = s.add(EdPoint.L);
        if (s.testBit(1)) s = s.add(EdPoint.L.shiftLeft(1));
        if (s.testBit(2)) s = s.add(EdPoint.L.shiftLeft(2));
        EdPoint mask = (role == Role.ALICE ? M : N).times(s);
        byte[] msg = EdPoint.BASE.times(priv).add(mask).encode();
        privateKey = priv;
        passwordScalar = s;
        passwordHash = hash;
        myMsg = msg;
        return msg.clone();
    }

    /** 返回 64 字节共享密钥；对方的点不在曲线上时抛 {@link IllegalArgumentException}。 */
    public byte[] processMessage(byte[] theirMsg) {
        if (myMsg == null) throw new IllegalStateException("generateMessage first");
        if (done) throw new IllegalStateException("already processed");
        if (theirMsg.length != 32) throw new IllegalArgumentException("peer message must be 32 bytes");
        EdPoint qStar = EdPoint.decode(theirMsg);
        if (qStar == null) throw new IllegalArgumentException("peer point not on curve");
        EdPoint peerMask = (role == Role.ALICE ? N : M).times(passwordScalar);
        byte[] shared = qStar.subtract(peerMask).times(privateKey).encode();
        MessageDigest sha = sha512();
        if (role == Role.ALICE) {
            put(sha, myName);
            put(sha, theirName);
            put(sha, myMsg);
            put(sha, theirMsg);
        } else {
            put(sha, theirName);
            put(sha, myName);
            put(sha, theirMsg);
            put(sha, myMsg);
        }
        put(sha, shared);
        put(sha, passwordHash);
        done = true;
        return sha.digest();
    }

    private static void put(MessageDigest sha, byte[] b) {
        byte[] len = new byte[8];
        long l = b.length;
        for (int i = 0; i < 8; i++) {
            len[i] = (byte) (l & 0xff);
            l >>>= 8;
        }
        sha.update(len);
        sha.update(b);
    }

    /** 由种子串推导常量点：SHA-256(种子)，解不出点就对摘要再取 SHA-256，直到落在曲线上。 */
    static EdPoint derivePoint(String seed) {
        try {
            byte[] v = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.US_ASCII));
            while (true) {
                EdPoint p = EdPoint.decode(v);
                if (p != null) return p;
                v = MessageDigest.getInstance("SHA-256").digest(v);
            }
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static MessageDigest sha512() {
        try {
            return MessageDigest.getInstance("SHA-512");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static EdPoint point(String hex) {
        EdPoint p = EdPoint.decode(EdPoint.hex(hex));
        if (p == null) throw new IllegalStateException("bad constant");
        return p;
    }
}
