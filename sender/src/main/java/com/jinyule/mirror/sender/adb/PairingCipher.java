/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/PairingAuth.kt（PairingCipher 部分）@c1d5ff108，Kotlin→Java。
 * 删去/改动：Kotlin 类改写成 Java；加解密异常改为声明 GeneralSecurityException；算法不变。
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

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 配对通道上的 AES-128-GCM：密钥 = HKDF(SPAKE2 密钥, 无 salt, "adb pairing_auth aes-128-gcm key", 16)；
 * 12 字节 nonce 的前 8 字节放各自方向的序号（小端，从 0 起每条消息加一），其余为零；无附加数据，16 字节标签附在密文后。
 */
public final class PairingCipher {
    private static final byte[] INFO = "adb pairing_auth aes-128-gcm key".getBytes(StandardCharsets.US_ASCII);

    private final SecretKeySpec key;
    private long encSeq;
    private long decSeq;

    public PairingCipher(byte[] keyMaterial) {
        key = new SecretKeySpec(Hkdf.sha256(keyMaterial, null, INFO, 16), "AES");
    }

    public byte[] encrypt(byte[] plain) throws GeneralSecurityException {
        return run(Cipher.ENCRYPT_MODE, encSeq++, plain);
    }

    /** 认证失败抛 {@link javax.crypto.AEADBadTagException}。 */
    public byte[] decrypt(byte[] sealed) throws GeneralSecurityException {
        byte[] out = run(Cipher.DECRYPT_MODE, decSeq, sealed);
        decSeq++;
        return out;
    }

    private byte[] run(int mode, long seq, byte[] data) throws GeneralSecurityException {
        byte[] nonce = new byte[12];
        for (int i = 0; i < 8; i++) nonce[i] = (byte) (seq >>> (8 * i));
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, key, new GCMParameterSpec(128, nonce));
        return c.doFinal(data);
    }
}
