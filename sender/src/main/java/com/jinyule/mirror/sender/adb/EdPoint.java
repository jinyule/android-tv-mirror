/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/Ed25519.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：运算符重载改成 add/negate/subtract/times 方法；affine() 返回两元素数组；其余算法不变。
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
import java.util.Arrays;

/**
 * edwards25519 上的点运算（扩展齐次坐标 X:Y:Z:T，x=X/Z、y=Y/Z、xy=T/Z），公式与编码按 RFC 8032 §5.1。
 * 只给配对时的 SPAKE2 用：每次配对只做几次标量乘，BigInteger 足够快；不追求常数时间，
 * 因为私钥是一次性的，配对码在本机对话框里本来就可见。
 */
final class EdPoint {
    // 不用 BigInteger.TWO：安卓 13 才有这个字段，安卓 12 上类一加载就抛 NoSuchFieldError
    private static final BigInteger TWO = BigInteger.valueOf(2);
    static final BigInteger P = TWO.pow(255).subtract(BigInteger.valueOf(19));
    /** 素数阶子群的阶。 */
    static final BigInteger L = TWO.pow(252).add(new BigInteger("27742317777372353535851937790883648493"));
    private static final BigInteger D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger D2 = D.multiply(TWO).mod(P);
    private static final BigInteger SQRT_M1 = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);

    static final EdPoint IDENTITY = new EdPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO);
    static final EdPoint BASE = require(decode(hex("5866666666666666666666666666666666666666666666666666666666666666")));

    private final BigInteger x;
    private final BigInteger y;
    private final BigInteger z;
    private final BigInteger t;

    private EdPoint(BigInteger x, BigInteger y, BigInteger z, BigInteger t) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.t = t;
    }

    EdPoint add(EdPoint o) {
        BigInteger a = y.subtract(x).multiply(o.y.subtract(o.x)).mod(P);
        BigInteger b = y.add(x).multiply(o.y.add(o.x)).mod(P);
        BigInteger c = t.multiply(D2).mod(P).multiply(o.t).mod(P);
        BigInteger d = z.multiply(TWO).multiply(o.z).mod(P);
        BigInteger e = b.subtract(a);
        BigInteger f = d.subtract(c);
        BigInteger g = d.add(c);
        BigInteger h = b.add(a);
        return new EdPoint(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P));
    }

    EdPoint negate() {
        return new EdPoint(P.subtract(x.mod(P)), y, z, P.subtract(t.mod(P)));
    }

    EdPoint subtract(EdPoint o) {
        return add(o.negate());
    }

    /** k·this，k ≥ 0。 */
    EdPoint times(BigInteger k) {
        if (k.signum() < 0) throw new IllegalArgumentException("negative scalar");
        EdPoint acc = IDENTITY;
        for (int i = k.bitLength() - 1; i >= 0; i--) {
            acc = acc.add(acc);
            if (k.testBit(i)) acc = acc.add(this);
        }
        return acc;
    }

    /** 仿射坐标 {x, y}，都在 [0, p) 内。 */
    BigInteger[] affine() {
        BigInteger zi = z.mod(P).modInverse(P);
        return new BigInteger[] {x.multiply(zi).mod(P), y.multiply(zi).mod(P)};
    }

    /** 32 字节：y 小端，最高位放 x 的奇偶。 */
    byte[] encode() {
        BigInteger zi = z.mod(P).modInverse(P);
        BigInteger ax = x.multiply(zi).mod(P);
        BigInteger ay = y.multiply(zi).mod(P);
        byte[] out = toLe(ay, 32);
        if (ax.testBit(0)) out[31] = (byte) (out[31] | 0x80);
        return out;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof EdPoint)) return false;
        EdPoint o = (EdPoint) other;
        return x.multiply(o.z).subtract(o.x.multiply(z)).mod(P).signum() == 0
                && y.multiply(o.z).subtract(o.y.multiply(z)).mod(P).signum() == 0;
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(encode());
    }

    /** RFC 8032 §5.1.3；不在曲线上或编码不规范时返回 null。 */
    static EdPoint decode(byte[] bytes) {
        if (bytes == null || bytes.length != 32) return null;
        byte[] raw = bytes.clone();
        int sign = (raw[31] >>> 7) & 1;
        raw[31] = (byte) (raw[31] & 0x7f);
        BigInteger y = fromLe(raw);
        if (y.compareTo(P) >= 0) return null;
        BigInteger yy = y.multiply(y).mod(P);
        BigInteger u = yy.subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(yy).add(BigInteger.ONE).mod(P);
        BigInteger v3 = v.multiply(v).mod(P).multiply(v).mod(P);
        BigInteger v7 = v3.multiply(v3).mod(P).multiply(v).mod(P);
        BigInteger x = u.multiply(v3).mod(P)
                .multiply(u.multiply(v7).mod(P).modPow(P.subtract(BigInteger.valueOf(5)).shiftRight(3), P)).mod(P);
        BigInteger vxx = v.multiply(x).mod(P).multiply(x).mod(P);
        if (vxx.equals(u)) {
            // x 就是平方根
        } else if (vxx.equals(P.subtract(u).mod(P))) {
            x = x.multiply(SQRT_M1).mod(P);
        } else {
            return null;
        }
        if (x.signum() == 0 && sign == 1) return null;
        if (x.testBit(0) != (sign == 1)) x = P.subtract(x);
        return new EdPoint(x, y, BigInteger.ONE, x.multiply(y).mod(P));
    }

    static BigInteger fromLe(byte[] b) {
        byte[] be = new byte[b.length];
        for (int i = 0; i < b.length; i++) be[i] = b[b.length - 1 - i];
        return new BigInteger(1, be);
    }

    static byte[] toLe(BigInteger n, int len) {
        byte[] be = n.toByteArray();
        byte[] out = new byte[len];
        for (int i = 0; i < Math.min(len, be.length); i++) out[i] = be[be.length - 1 - i];
        for (int i = 0; i < be.length - len; i++) {
            if (be[i] != 0) throw new IllegalArgumentException("value too large");
        }
        return out;
    }

    static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte v : b) sb.append(String.format("%02x", v & 0xff));
        return sb.toString();
    }

    private static EdPoint require(EdPoint p) {
        if (p == null) throw new IllegalStateException("bad constant point");
        return p;
    }
}
