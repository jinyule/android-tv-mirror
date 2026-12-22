/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbIdentity.kt（AdbKeyUnreadableException 部分）@c1d5ff108，Kotlin→Java。
 * 删去/改动：无。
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

/** 已存的钥匙在，却读不出来（解不开或解析不了）。不能悄悄换新的：设备只认配对时那一把。 */
public final class AdbKeyUnreadableException extends Exception {
    /**
     * 暂时读不出（Keystore 还没就绪、keystore2 临时故障、读文件出错）：按普通连接失败重试，不能当成「钥匙坏了」
     * 引导用户重新配对（检视 M8；开机恢复时最容易碰上）。false = 永久读不出（密文校验失败、密钥已失效、文件被截断、解析不了）。
     */
    public final boolean temporary;

    public AdbKeyUnreadableException(String message) {
        this(message, null, false);
    }

    public AdbKeyUnreadableException(String message, Throwable cause) {
        this(message, cause, false);
    }

    public AdbKeyUnreadableException(String message, Throwable cause, boolean temporary) {
        super(message, cause);
        this.temporary = temporary;
    }

    /**
     * 按异常类型分「暂时」和「永久」：AEAD 校验失败、Keystore 密钥永久失效、密钥取不回、文件为空或截断是永久的；
     * KeyStoreException、ProviderException（keystore2 临时错误）、其他 IO 错误是暂时的；看不清的当永久。
     */
    public static boolean isTemporary(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            String n = c.getClass().getName();
            if (c instanceof javax.crypto.AEADBadTagException
                    || n.equals("android.security.keystore.KeyPermanentlyInvalidatedException")
                    || c instanceof java.security.UnrecoverableKeyException
                    || c instanceof TruncatedKeyFile || c instanceof KeyMissing) return false;
            if (c instanceof java.security.KeyStoreException || c instanceof java.security.ProviderException
                    || n.equals("android.security.KeyStoreException")) return true;
            if (c instanceof java.io.IOException && c.getCause() == null) return true;
        }
        return false;
    }

    /** 连接时一把钥匙都没存（已配对标记在、文件却没了）：永久，要重新配对，不临时造一把去握手（检视 A8）。 */
    public static final class KeyMissing extends java.io.IOException {
        public KeyMissing() {
            super("adb key file is missing");
        }
    }

    /** 是不是「没有钥匙」（而不是读不出）。 */
    public boolean missing() {
        return getCause() instanceof KeyMissing;
    }

    /** 钥匙文件为空或被截断（永久）。 */
    public static final class TruncatedKeyFile extends java.io.IOException {
        public TruncatedKeyFile(String message) {
            super(message);
        }
    }
}
