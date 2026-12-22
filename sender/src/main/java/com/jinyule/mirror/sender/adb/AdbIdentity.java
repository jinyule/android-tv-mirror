/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbIdentity.kt（AdbIdentity、AdbPublicKey、SelfSignedCertificate、Pkcs8Rsa 部分）@c1d5ff108，Kotlin→Java。
 * 删去/改动：证书 CN 从 Mika 改成 jingtou；lazy 属性改成同步懒加载；AdbPublicKey、SelfSignedCertificate、Pkcs8Rsa 改为嵌套静态类；算法不变。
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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * 镜投自己的 adb 身份：一把 RSA-2048 钥匙 + 自签名证书。配对时把 {@link #adbPublicKey()} 交给设备，
 * 之后每次 TLS 连接都出示 {@link #certificate()}（设备只比对证书里的公钥）。
 */
public final class AdbIdentity {
    /** 新钥匙的公开指数：F4（65537）。读回钥匙时拿不到指数就按它补，并验证补得对。 */
    static final BigInteger PUBLIC_EXPONENT = RSAKeyGenParameterSpec.F4;

    private final KeyPair keyPair;
    private final String name;
    private X509Certificate certificate;
    private String adbPublicKey;

    public AdbIdentity(KeyPair keyPair, String name) {
        this.keyPair = keyPair;
        this.name = name;
    }

    public KeyPair keyPair() {
        return keyPair;
    }

    public String name() {
        return name;
    }

    /** ADB 设备名按一行字段保存，所有空白统一成下划线。 */
    public static String normalizePairingName(String value) {
        return value == null ? null : value.replaceAll("\\s", "_");
    }

    public RSAPublicKey publicKey() {
        return (RSAPublicKey) keyPair.getPublic();
    }

    public synchronized X509Certificate certificate() {
        if (certificate == null) certificate = SelfSignedCertificate.create(keyPair);
        return certificate;
    }

    /**
     * 设备 keystore 里的一行：base64(524 字节公钥结构) + 空格 + 名字。
     * 名字里不能有空白：系统设置按空白切分这一行，名字带空格时「已配对的设备」里删不掉。
     */
    public synchronized String adbPublicKey() {
        if (adbPublicKey == null) {
            adbPublicKey = Base64.getEncoder().encodeToString(AdbPublicKey.encode(publicKey())) + " "
                    + normalizePairingName(name);
        }
        return adbPublicKey;
    }

    public static AdbIdentity generate(String name) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(new RSAKeyGenParameterSpec(2048, PUBLIC_EXPONENT));
            return new AdbIdentity(g.generateKeyPair(), name);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("cannot generate adb key", e);
        }
    }

    /**
     * 从存下的 PKCS#8 读回身份。不要求平台给的是带 CRT 参数的私钥：只要是 RSA 私钥就取模数，
     * 公开指数按 {@link #publicExponent} 找。读不出抛 {@link AdbKeyUnreadableException}。
     */
    public static AdbIdentity fromPkcs8(byte[] pkcs8, String name) throws AdbKeyUnreadableException {
        PrivateKey priv;
        KeyFactory kf;
        try {
            kf = KeyFactory.getInstance("RSA");
            priv = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new AdbKeyUnreadableException("stored key is not valid PKCS#8", e);
        }
        if (!(priv instanceof RSAPrivateKey)) {
            throw new AdbKeyUnreadableException("stored key is not RSA (" + priv.getClass().getSimpleName() + ")");
        }
        RSAPrivateKey rsa = (RSAPrivateKey) priv;
        try {
            RSAPublicKey pub = (RSAPublicKey) kf.generatePublic(new RSAPublicKeySpec(rsa.getModulus(), publicExponent(rsa, pkcs8)));
            return new AdbIdentity(new KeyPair(pub, rsa), name);
        } catch (GeneralSecurityException e) {
            throw new AdbKeyUnreadableException("cannot rebuild the public key", e);
        }
    }

    /**
     * 私钥对应的公开指数：平台给了 CRT 形式就直接用；否则从 PKCS#8 里的 RSAPrivateKey 结构读；
     * 结构里没有（写的是 0）才按 {@link #PUBLIC_EXPONENT} 补，补之前签一次名验一次，对不上就抛，不拿错的公钥去连。
     */
    static BigInteger publicExponent(RSAPrivateKey key, byte[] pkcs8) throws AdbKeyUnreadableException {
        if (key instanceof RSAPrivateCrtKey) {
            BigInteger e = ((RSAPrivateCrtKey) key).getPublicExponent();
            if (e != null && e.signum() > 0) return e;
        }
        BigInteger e = Pkcs8Rsa.publicExponent(pkcs8);
        if (e != null && e.signum() > 0) return e;
        if (!signsWith(key, PUBLIC_EXPONENT)) throw new AdbKeyUnreadableException("cannot recover the public exponent of the stored key");
        return PUBLIC_EXPONENT;
    }

    private static boolean signsWith(RSAPrivateKey key, BigInteger e) {
        try {
            java.security.PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(key.getModulus(), e));
            byte[] data = "jingtou-adb-key-check".getBytes(StandardCharsets.US_ASCII);
            Signature s = Signature.getInstance("SHA256withRSA");
            s.initSign(key);
            s.update(data);
            byte[] sig = s.sign();
            Signature v = Signature.getInstance("SHA256withRSA");
            v.initVerify(pub);
            v.update(data);
            return v.verify(sig);
        } catch (GeneralSecurityException | RuntimeException ex) {
            return false;
        }
    }

    /**
     * adb 的 RSA 公钥二进制格式（全部小端，共 524 字节）：
     * 模数字数(64)、n0inv = −1/n mod 2^32、模数 n、rr = (2^2048)^2 mod n、公开指数。
     */
    static final class AdbPublicKey {
        private static final int WORDS = 64;
        static final int SIZE = 4 + 4 + WORDS * 4 * 2 + 4;

        private AdbPublicKey() {
        }

        static byte[] encode(RSAPublicKey key) {
            BigInteger n = key.getModulus();
            if (n.bitLength() != 2048) throw new IllegalArgumentException("adb keys are RSA-2048");
            BigInteger r32 = BigInteger.ONE.shiftLeft(32);
            BigInteger n0inv = r32.subtract(n.mod(r32).modInverse(r32));
            BigInteger rr = BigInteger.ONE.shiftLeft(2048 * 2).mod(n);
            ByteBuffer buf = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN);
            buf.putInt(WORDS);
            buf.putInt(n0inv.intValue());
            buf.put(EdPoint.toLe(n, 256));
            buf.put(EdPoint.toLe(rr, 256));
            buf.putInt(key.getPublicExponent().intValue());
            return buf.array();
        }
    }

    /** 最小的自签名 X.509 v3 证书（无扩展）：CN=jingtou，1970-01-01 到 2099-12-31，SHA256withRSA。 */
    static final class SelfSignedCertificate {
        private static final byte[] SHA256_WITH_RSA = {0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x0b};
        private static final byte[] COMMON_NAME = {0x55, 0x04, 0x03};

        private SelfSignedCertificate() {
        }

        static X509Certificate create(KeyPair keyPair) {
            try {
                byte[] algId = seq(tlv(0x06, SHA256_WITH_RSA), tlv(0x05, new byte[0]));
                byte[] name = seq(tlv(0x31, seq(tlv(0x06, COMMON_NAME), tlv(0x0c, "jingtou".getBytes(StandardCharsets.US_ASCII)))));
                byte[] validity = seq(tlv(0x17, "700101000000Z".getBytes(StandardCharsets.US_ASCII)),
                        tlv(0x18, "20991231235959Z".getBytes(StandardCharsets.US_ASCII)));
                byte[] tbs = seq(
                        tlv(0xa0, tlv(0x02, new byte[] {2})),
                        tlv(0x02, new byte[] {1}),
                        algId, name, validity, name,
                        keyPair.getPublic().getEncoded());
                Signature s = Signature.getInstance("SHA256withRSA");
                s.initSign(keyPair.getPrivate());
                s.update(tbs);
                byte[] sig = s.sign();
                byte[] bits = new byte[sig.length + 1];
                System.arraycopy(sig, 0, bits, 1, sig.length);
                byte[] der = seq(tbs, algId, tlv(0x03, bits));
                return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("cannot create certificate", e);
            }
        }

        private static byte[] seq(byte[]... parts) {
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            for (byte[] p : parts) all.write(p, 0, p.length);
            return tlv(0x30, all.toByteArray());
        }

        static byte[] tlv(int tag, byte[] content) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(tag);
            int n = content.length;
            if (n < 0x80) {
                out.write(n);
            } else if (n < 0x100) {
                out.write(0x81);
                out.write(n);
            } else if (n < 0x10000) {
                out.write(0x82);
                out.write(n >>> 8);
                out.write(n & 0xff);
            } else {
                out.write(0x83);
                out.write(n >>> 16);
                out.write((n >>> 8) & 0xff);
                out.write(n & 0xff);
            }
            out.write(content, 0, content.length);
            return out.toByteArray();
        }
    }

    /**
     * 从 PKCS#8 里读 RSA 公开指数：PrivateKeyInfo ::= SEQUENCE { version, algorithm, privateKey OCTET STRING }，
     * privateKey 里是 RSAPrivateKey ::= SEQUENCE { version, modulus, publicExponent, ... }。结构不对返回 null。
     */
    static final class Pkcs8Rsa {
        private Pkcs8Rsa() {
        }

        static BigInteger publicExponent(byte[] pkcs8) {
            try {
                byte[] info = new Der(pkcs8).read(0x30);
                Der outer = new Der(info);
                outer.read(0x02);
                outer.read(0x30);
                byte[] inner = outer.read(0x04);
                Der rsa = new Der(new Der(inner).read(0x30));
                rsa.read(0x02);
                rsa.read(0x02);
                return new BigInteger(rsa.read(0x02));
            } catch (RuntimeException e) {
                return null;
            }
        }

        /** 只够读上面那几层的 DER：按顺序取指定标签的内容。 */
        private static final class Der {
            private final byte[] b;
            private int pos;

            Der(byte[] b) {
                this.b = b;
            }

            byte[] read(int tag) {
                if ((b[pos++] & 0xff) != tag) throw new IllegalArgumentException("unexpected tag");
                int len = b[pos++] & 0xff;
                if (len >= 0x80) {
                    int n = len & 0x7f;
                    if (n < 1 || n > 3) throw new IllegalArgumentException("unsupported length");
                    len = 0;
                    for (int i = 0; i < n; i++) len = (len << 8) | (b[pos++] & 0xff);
                }
                if (pos + len > b.length) throw new IllegalArgumentException("truncated");
                byte[] out = Arrays.copyOfRange(b, pos, pos + len);
                pos += len;
                return out;
            }
        }
    }
}
