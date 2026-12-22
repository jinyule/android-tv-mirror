/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/PairingAuth.kt（PairingAuth 部分）@c1d5ff108，Kotlin→Java。
 * 删去/改动：Kotlin 类改写成 Java；工厂方法改为静态方法；算法不变。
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
import java.security.SecureRandom;

/** 配对认证：SPAKE2 交换消息，得到密钥后建 {@link PairingCipher}。名字含结尾的 NUL，与设备端一致。 */
public final class PairingAuth {
    static final byte[] CLIENT_NAME = "adb pair client\u0000".getBytes(StandardCharsets.US_ASCII);
    static final byte[] SERVER_NAME = "adb pair server\u0000".getBytes(StandardCharsets.US_ASCII);

    private final Spake2 spake;
    private final byte[] message;
    private PairingCipher cipher;

    private PairingAuth(Spake2.Role role, byte[] password, byte[] seed) {
        spake = role == Spake2.Role.ALICE
                ? new Spake2(role, CLIENT_NAME, SERVER_NAME)
                : new Spake2(role, SERVER_NAME, CLIENT_NAME);
        message = seed == null ? spake.generateMessage(password, new SecureRandom()) : spake.generateMessage(password, seed);
    }

    public static PairingAuth client(byte[] password) {
        return new PairingAuth(Spake2.Role.ALICE, password, null);
    }

    public static PairingAuth server(byte[] password) {
        return new PairingAuth(Spake2.Role.BOB, password, null);
    }

    static PairingAuth client(byte[] password, byte[] seed) {
        return new PairingAuth(Spake2.Role.ALICE, password, seed);
    }

    static PairingAuth server(byte[] password, byte[] seed) {
        return new PairingAuth(Spake2.Role.BOB, password, seed);
    }

    public byte[] message() {
        return message.clone();
    }

    public void initCipher(byte[] theirMessage) {
        if (cipher != null) throw new IllegalStateException("cipher already initialized");
        cipher = new PairingCipher(spake.processMessage(theirMessage));
    }

    public byte[] encrypt(byte[] data) throws GeneralSecurityException {
        if (cipher == null) throw new IllegalStateException("initCipher first");
        return cipher.encrypt(data);
    }

    public byte[] decrypt(byte[] data) throws GeneralSecurityException {
        if (cipher == null) throw new IllegalStateException("initCipher first");
        return cipher.decrypt(data);
    }
}
