/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbIdentity.kt（AdbKeyStore、WrappedKeyFile 部分）@c1d5ff108，Kotlin→Java。
 * 删去/改动：WrappedKeyFile 改为嵌套类，包装密钥由 WrappingKey 接口提供；Mika 的 AtomicFiles 换成「写临时文件再 rename」；其余不变。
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

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 钥匙（PKCS#8）的存取。App 里用 Android Keystore 包一层加密存放。
 * {@link #read()} 没存过返回 null；存着却读不出抛 {@link AdbKeyUnreadableException}（两者要分开，后者不能当作没有）。
 */
public interface AdbKeyStore {
    byte[] read() throws AdbKeyUnreadableException;

    void write(byte[] pkcs8) throws IOException;

    enum ClearResult {
        CLEARED, ABSENT, FAILED, UNKNOWN;

        public boolean complete() {
            return this == CLEARED || this == ABSENT;
        }

        static ClearResult combine(ClearResult first, ClearResult second) {
            if (first == FAILED || second == FAILED) return FAILED;
            if (first == null || second == null || first == UNKNOWN || second == UNKNOWN) return UNKNOWN;
            return first == ABSENT && second == ABSENT ? ABSENT : CLEARED;
        }
    }

    ClearResult clear();

    interface WrappingKey {
        SecretKey get() throws GeneralSecurityException, IOException;
    }

    /**
     * 加密存放在文件里的钥匙：文件内容 = 1 字节 IV 长度 + IV + AES-GCM 密文。
     * IV 由 Cipher 自己生成（Android Keystore 的密钥不许调用方指定 IV）。
     */
    final class WrappedKeyFile implements AdbKeyStore {
        private final File file;
        private final WrappingKey wrappingKey;

        public WrappedKeyFile(File file, WrappingKey wrappingKey) {
            this.file = file;
            this.wrappingKey = wrappingKey;
        }

        @Override
        public byte[] read() throws AdbKeyUnreadableException {
            if (!file.isFile()) return null;
            try {
                byte[] b = Files.readAllBytes(file.toPath());
                if (b.length == 0) throw new AdbKeyUnreadableException.TruncatedKeyFile("key file is empty");
                int ivLen = b[0] & 0xff;
                if (b.length <= 1 + ivLen) throw new AdbKeyUnreadableException.TruncatedKeyFile("key file is truncated");
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.DECRYPT_MODE, wrappingKey.get(), new GCMParameterSpec(128, Arrays.copyOfRange(b, 1, 1 + ivLen)));
                return c.doFinal(b, 1 + ivLen, b.length - 1 - ivLen);
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                // 检视 M8：Keystore 临时故障按「暂时」上报，引擎当普通失败重试，不引导重新配对
                throw new AdbKeyUnreadableException("cannot unwrap " + file.getName(), e,
                        AdbKeyUnreadableException.isTemporary(e));
            }
        }

        @Override
        public void write(byte[] pkcs8) throws IOException {
            byte[] out;
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, wrappingKey.get());
                byte[] iv = c.getIV();
                byte[] sealed = c.doFinal(pkcs8);
                out = new byte[1 + iv.length + sealed.length];
                out[0] = (byte) iv.length;
                System.arraycopy(iv, 0, out, 1, iv.length);
                System.arraycopy(sealed, 0, out, 1 + iv.length, sealed.length);
            } catch (GeneralSecurityException e) {
                throw new IOException("cannot wrap the adb key", e);
            }
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
            File tmp = new File(file.getPath() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(out);
                fos.getFD().sync();
            }
            if (!tmp.renameTo(file)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IOException("cannot write " + file.getName());
            }
        }

        @Override
        public ClearResult clear() {
            return clearFile(file, () -> Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        }

        // delete 返回 false 也可能是本来就没有。exists 为 false 还可能是访问出错。
        static ClearResult clearFile(File file, java.util.function.BooleanSupplier confirmedAbsent) {
            try {
                if (file.delete()) return ClearResult.CLEARED;
                if (file.exists()) return ClearResult.FAILED;
                return confirmedAbsent.getAsBoolean() ? ClearResult.ABSENT : ClearResult.UNKNOWN;
            } catch (RuntimeException e) {
                return ClearResult.UNKNOWN;
            }
        }
    }
}
