/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/shell/adb/AndroidAdb.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：配对名改成 jingtou@<型号>；加了已配对标记和连接端口缓存（Mika 放在 BuiltinShellManager 的 prefs 里）、service.adb.tls.port 读取（Mika 的 tlsPort）和一步连接的 connect()；其余（Keystore AES-256-GCM 包装、noBackupFilesDir/adb/adbkey.bin、导出密钥走 SSLSockets）不变。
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

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ssl.SSLSockets;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import com.jinyule.mirror.sender.adb.AdbKeyStore.ClearResult;

import java.io.File;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.net.ssl.SSLException;

/** Android 上的 adb 身份与 TLS：钥匙用 Keystore 里的 AES 密钥包装后放在 App 私有目录；导出密钥走平台 TLS。 */
public final class AndroidAdb {
    private static final String TAG = "镜投.adb";
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String WRAP_ALIAS = "jingtou_adb_key_wrap";
    private static final String PREFS = "adb_builtin";
    private static final String KEY_PAIRED = "paired";
    private static final String KEY_PAIRED_SESSION = "paired_session";
    private static final String KEY_PORT = "port";
    private static final String KEY_PAIRING_FINGERPRINTS = "pairing_fingerprints";
    private static final String TLS_PORT_PROPERTY = "service.adb.tls.port";

    private static volatile AdbIdentitySource source;

    private AndroidAdb() {}

    /** 内置配对要 Android 12：导出密钥的公开接口（SSLSockets.exportKeyingMaterial）从 API 31 起才有。 */
    public static boolean supported() { return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S; }

    /** 设备端导出时不带 context；TLS 1.3 里空 context 与不带 context 的结果相同（RFC 8446 §7.5）。 */
    public static final AdbTls.Exporter EXPORTER = (socket, label, length) -> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) throw new SSLException("keying material export needs Android 12");
        byte[] out = SSLSockets.exportKeyingMaterial(socket, label, new byte[0], length);
        if (out == null) throw new SSLException("keying material export failed");
        return out;
    };

    static String pairingName() { return AdbIdentity.normalizePairingName("jingtou@" + Build.MODEL); }
    public static String pairingNameForCleanup() { return pairingName(); }

    public static AdbIdentitySource identities(Context context) {
        AdbIdentitySource s = source;
        if (s != null) return s;
        synchronized (AndroidAdb.class) {
            if (source == null) source = new AdbIdentitySource(keyStore(context), pairingName());
            return source;
        }
    }

    static AdbIdentitySource swapIdentitiesForTest(AdbIdentitySource s) {
        synchronized (AndroidAdb.class) {
            AdbIdentitySource old = source;
            source = s;
            return old;
        }
    }

    /** 连接只认已存身份，缺失或不可读时抛错，绝不临时换钥匙。 */
    public static AdbIdentity identity(Context context) throws AdbKeyUnreadableException {
        return identities(context).forConnect();
    }

    /** 临时故障保留旧钥匙并抛错，永久不可读时先在内存生成，配对成功才提交。 */
    public static AdbIdentitySource.PairingKey pairingKey(Context context) throws AdbKeyUnreadableException, IOException {
        return identities(context).forPairing();
    }

    /** 与 forget 互斥，钥匙代次仍有效且已落盘才同步写标记和会话号。 */
    public static boolean commitPairing(Context context, AdbIdentitySource.PairingKey key, int sessionId) {
        return identities(context).commitPairing(key, () -> {
            rememberFingerprint(context, AdbPairingCleanup.fingerprint(key.identity.adbPublicKey()));
            return pairedMarker.write(context, sessionId);
        });
    }

    /** 落盘前后复查截止时间，过期只恢复原标记和会话号，保留新钥匙。 */
    public static boolean commitPairing(Context context, AdbIdentitySource.PairingKey key, int sessionId,
            java.util.function.BooleanSupplier inTime) {
        return identities(context).commitPairing(key, () -> {
            rememberFingerprint(context, AdbPairingCleanup.fingerprint(key.identity.adbPublicKey()));
            if (!inTime.getAsBoolean()) {
                AdbLog.i(TAG, "配对成功了，但写已配对标记前已过截止（或被撤掉）：不写");
                return false;
            }
            PairedState before = new PairedState(prefs(context));
            if (!pairedMarker.write(context, sessionId)) return false;
            if (inTime.getAsBoolean()) return true;
            AdbLog.i(TAG, "写已配对标记的过程中过了截止（或被撤掉）：改回写之前的，这次不算配好");
            before.restore(context);
            return false;
        });
    }

    private record PairedState(boolean had, boolean was, boolean hadSession, int wasSession) {
        PairedState(SharedPreferences p) {
            this(p.contains(KEY_PAIRED), p.getBoolean(KEY_PAIRED, false),
                    p.contains(KEY_PAIRED_SESSION), p.getInt(KEY_PAIRED_SESSION, -1));
        }

        boolean restore(Context context) {
            SharedPreferences.Editor back = prefs(context).edit();
            if (had) back.putBoolean(KEY_PAIRED, was);
            else back.remove(KEY_PAIRED);
            if (hadSession) back.putInt(KEY_PAIRED_SESSION, wasSession);
            else back.remove(KEY_PAIRED_SESSION);
            if (back.commit()) return true;
            AdbLog.w(TAG, "已配对标记改回原值也没写进去（磁盘上仍是原值）");
            return false;
        }
    }

    interface PairedMarker {
        boolean write(Context context, int sessionId);
    }

    static volatile PairedMarker pairedMarker = AndroidAdb::setPairedFor;

    public static AdbTls tls(AdbIdentity identity) { return new AdbTls(identity, EXPORTER); }

    /** 清理本机配对，解除计数由引擎 finally 关闭，设备端授权需另行撤销。 */
    public static ClearResult forget(Context context) {
        // 串行等待整轮候选握手，避免清理后用已加载的旧身份连接。
        java.util.concurrent.locks.ReentrantLock lock = handshakeLock;
        boolean locked = false;
        try {
            locked = lock.tryLock(FORGET_LOCK_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!locked) AdbLog.w(TAG, "等了 " + FORGET_LOCK_WAIT_MS / 1000 + " 秒还在握手，照样清钥匙");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            AdbLog.w(TAG, "等握手锁被打断，照样清钥匙");
        }
        try {
            // 同一身份锁内先更新代次、同步清标记，再删钥匙，防止旧提交写回。
            return identities(context).forgetForUnpair(() -> {
                boolean ok = prefs(context).edit().remove(KEY_PAIRED).remove(KEY_PAIRED_SESSION).remove(KEY_PORT).commit();
                if (!ok) AdbLog.w(TAG, "已配对标记没清掉");
                return ok ? ClearResult.CLEARED : ClearResult.FAILED;
            });
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "未能确认清除本机配对信息", e);
            return ClearResult.UNKNOWN;
        } finally {
            if (locked) lock.unlock();
        }
    }

    static final long FORGET_LOCK_WAIT_MS = 15_000L;

    static volatile java.util.concurrent.locks.ReentrantLock handshakeLock =
            com.jinyule.mirror.sender.vd.builtin.VdBuiltinLocks.HANDSHAKE;

    public static boolean paired(Context context) { return prefs(context).getBoolean(KEY_PAIRED, false); }

    /** 配对成功过的镜投钥匙指纹，跨解除配对保留，用来识别旧记录。 */
    public static Set<String> pairingFingerprints(Context context) {
        Set<String> saved = prefs(context).getStringSet(KEY_PAIRING_FINGERPRINTS, null);
        return saved == null ? new LinkedHashSet<>() : new LinkedHashSet<>(saved);
    }

    public static void rememberCurrentFingerprint(Context context) {
        try {
            rememberFingerprint(context, currentFingerprint(context));
        } catch (AdbKeyUnreadableException ignored) {
            // 没有可读钥匙时不创建删除候选。
        }
    }

    private static void rememberFingerprint(Context context, String fingerprint) {
        if (fingerprint == null) return;
        Set<String> all = pairingFingerprints(context);
        if (!all.add(fingerprint)) return;
        // 保留最近 32 把，避免极端重复配对让偏好无限增长。
        while (all.size() > 32) all.remove(all.iterator().next());
        prefs(context).edit().putStringSet(KEY_PAIRING_FINGERPRINTS, all).apply();
    }

    public static String currentFingerprint(Context context) throws AdbKeyUnreadableException {
        return AdbPairingCleanup.fingerprint(identity(context).adbPublicKey());
    }

    /** 同步写会话号供进程恢复核验。落盘失败时也要回滚 SharedPreferences 内存值。 */
    public static boolean setPairedFor(Context context, int sessionId) {
        SharedPreferences p = prefs(context);
        PairedState before = new PairedState(p);
        if (p.edit().putBoolean(KEY_PAIRED, true).putInt(KEY_PAIRED_SESSION, sessionId).commit()) return true;
        AdbLog.w(TAG, "已配对标记没写进去，这次配对不算配好");
        before.restore(context);
        return false;
    }

    public static int pairedSession(Context context) { return prefs(context).getInt(KEY_PAIRED_SESSION, -1); }

    public static AdbConnectPort.PortCache portCache(Context context) {
        SharedPreferences p = prefs(context);
        return new AdbConnectPort.PortCache() {
            @Override public Integer load() {
                int v = p.getInt(KEY_PORT, 0);
                return v > 0 ? v : null;
            }

            @Override public void save(int port) { p.edit().putInt(KEY_PORT, port).apply(); }
        };
    }

    @SuppressLint("PrivateApi") // android.os.SystemProperties 是隐藏类；读不到就靠缓存、mDNS 和手填端口
    public static Integer tlsPortProperty() {
        try {
            Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, TLS_PORT_PROPERTY);
            if (!(v instanceof String value)) return null;
            int port = Integer.parseInt(value.trim());
            return port > 0 && port <= 65535 ? port : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** TCP 连上后、握手前核验，ABORTED 终止整轮。其他失败逐候选回报。 */
    public interface ConnectGuard {
        void beforeHandshake(int port, AdbConnectPort.Source source) throws AdbConnectionException;

        void onFailure(int port, AdbConnectPort.Source source, AdbConnectionException e);
    }

    public static final class Connected {
        public final AdbConnection connection;
        public final int port;
        public final AdbConnectPort.Source source;

        Connected(AdbConnection connection, int port, AdbConnectPort.Source source) {
            this.connection = connection;
            this.port = port;
            this.source = source;
        }
    }

    public static Connected connect(Context context, AdbServiceFinder finder, Supplier<Integer> manualPort, int timeoutMs,
            ConnectGuard guard) throws AdbConnectionException, AdbKeyUnreadableException, InterruptedException {
        AdbTls tls = tls(identity(context));
        AdbConnectPort port = new AdbConnectPort(AndroidAdb::tlsPortProperty, finder, portCache(context),
                manualPort != null ? manualPort : () -> null);
        return port.connect((host, p, source) -> {
            try {
                AdbConnection c = AdbConnection.open(host, p, tls, timeoutMs,
                        guard == null ? null : () -> guard.beforeHandshake(p, source));
                AdbLog.i(TAG, "已连上本机 adbd，端口 " + p + "（" + source + "）");
                return new Connected(c, p, source);
            } catch (AdbConnectionException e) {
                if (guard != null && e.reason != AdbConnectionException.Reason.ABORTED) guard.onFailure(p, source, e);
                throw e;
            }
        });
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 钥匙文件 + 包装它的 Keystore 密钥：清掉时两样一起删。 */
    private static AdbKeyStore keyStore(Context context) {
        AdbKeyStore.WrappedKeyFile file = new AdbKeyStore.WrappedKeyFile(
                new File(context.getApplicationContext().getNoBackupFilesDir(), "adb/adbkey.bin"), AndroidAdb::wrappingKey);
        return new AdbKeyStore() {
            @Override public byte[] read() throws AdbKeyUnreadableException { return file.read(); }

            @Override public void write(byte[] pkcs8) throws IOException { file.write(pkcs8); }

            @Override public ClearResult clear() {
                return clearKeys(file, () -> {
                    KeyStore ks = KeyStore.getInstance(KEYSTORE);
                    ks.load(null);
                    ks.deleteEntry(WRAP_ALIAS);
                    return ks.containsAlias(WRAP_ALIAS) ? ClearResult.FAILED : ClearResult.CLEARED;
                });
            }
        };
    }

    interface ClearAlias {
        ClearResult run() throws GeneralSecurityException, IOException;
    }

    static ClearResult clearKeys(AdbKeyStore file, ClearAlias alias) {
        ClearResult key;
        try {
            key = file.clear();
        } catch (RuntimeException e) {
            key = ClearResult.UNKNOWN;
        }
        ClearResult wrap;
        try {
            wrap = alias.run();
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            AdbLog.w(TAG, "未能确认删除 Keystore 包装密钥", e);
            wrap = ClearResult.UNKNOWN;
        }
        return ClearResult.combine(key, wrap);
    }

    private static SecretKey wrappingKey() throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance(KEYSTORE);
        ks.load(null);
        Key k = ks.getKey(WRAP_ALIAS, null);
        if (k instanceof SecretKey secret) return secret;
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        gen.init(new KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }
}
