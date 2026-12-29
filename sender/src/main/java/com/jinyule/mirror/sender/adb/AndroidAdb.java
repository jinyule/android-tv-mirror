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
    /** 安卓原版 adbd 把无线调试的连接端口写在这个系统属性里。 */
    private static final String TLS_PORT_PROPERTY = "service.adb.tls.port";

    private static volatile AdbIdentitySource source;

    private AndroidAdb() {
    }

    /** 内置配对要 Android 12：导出密钥的公开接口（SSLSockets.exportKeyingMaterial）从 API 31 起才有。 */
    public static boolean supported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S;
    }

    /** 设备端导出时不带 context；TLS 1.3 里空 context 与不带 context 的结果相同（RFC 8446 §7.5）。 */
    public static final AdbTls.Exporter EXPORTER = (socket, label, length) -> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) throw new SSLException("keying material export needs Android 12");
        byte[] out = SSLSockets.exportKeyingMaterial(socket, label, new byte[0], length);
        if (out == null) throw new SSLException("keying material export failed");
        return out;
    };

    static String pairingName() {
        return AdbIdentity.normalizePairingName("jingtou@" + Build.MODEL);
    }

    /** 名称用于从系统诊断文本中精确筛选镜投记录。 */
    public static String pairingNameForCleanup() {
        return pairingName();
    }

    /** 本进程唯一的一份身份来源：配对和连接都从这里拿，拿到的是同一把钥匙。 */
    public static AdbIdentitySource identities(Context context) {
        AdbIdentitySource s = source;
        if (s != null) return s;
        synchronized (AndroidAdb.class) {
            if (source == null) source = new AdbIdentitySource(keyStore(context), pairingName());
            return source;
        }
    }

    /** 单测：换掉身份来源（JVM 上没有 AndroidKeyStore），返回原来的；传回原来的即恢复。 */
    static AdbIdentitySource swapIdentitiesForTest(AdbIdentitySource s) {
        synchronized (AndroidAdb.class) {
            AdbIdentitySource old = source;
            source = s;
            return old;
        }
    }

    /**
     * 连接用的身份：只认存着的那把。没有（{@link AdbKeyUnreadableException#missing()}）或读不出都抛，
     * 不悄悄换钥匙、也不临时造一把（设备只认配对时那一把；检视 A8）。
     */
    public static AdbIdentity identity(Context context) throws AdbKeyUnreadableException {
        return identities(context).forConnect();
    }

    /**
     * 配对用的钥匙（会阻塞）：暂时读不出抛 AdbKeyUnreadableException，旧钥匙不动；永久读不出给一把只在内存里的新钥匙，
     * 配对成功后 {@link #commitPairing} 才替换旧的（检视 A8）。
     */
    public static AdbIdentitySource.PairingKey pairingKey(Context context) throws AdbKeyUnreadableException, IOException {
        return identities(context).forPairing();
    }

    /**
     * 配对协议成功后提交钥匙并同步写已配对标记（和 {@link #forget} 互斥）。取钥匙之后解除过配对、或新钥匙存不下，
     * 返回 false，不写标记（检视 A6、A8）。标记连同写它的配对会话号一起写（{@link #setPairedFor}，集成检视 a4）。
     */
    public static boolean commitPairing(Context context, AdbIdentitySource.PairingKey key, int sessionId) {
        return identities(context).commitPairing(key, () -> {
            rememberFingerprint(context, AdbPairingCleanup.fingerprint(key.identity.adbPublicKey()));
            return pairedMarker.write(context, sessionId);
        });
    }

    /**
     * 同上，只在 {@code inTime} 为真时才算提交（今晚夜检 Major 1）：写标记前查一次；同步落盘的过程中跨过了截止或被撤掉
     * （填码 / 二维码广播结束时 abandon 先撤截止时间、不等锁），写完再查一次，不算的话把标记改回写之前的、返回 false。
     * 钥匙那边换上的新钥匙不动（设备多认一把无害，同标记没落盘的处理）。
     */
    public static boolean commitPairing(Context context, AdbIdentitySource.PairingKey key, int sessionId,
            java.util.function.BooleanSupplier inTime) {
        return identities(context).commitPairing(key, () -> {
            rememberFingerprint(context, AdbPairingCleanup.fingerprint(key.identity.adbPublicKey()));
            if (!inTime.getAsBoolean()) {
                AdbLog.i(TAG, "配对成功了，但写已配对标记前已过截止（或被撤掉）：不写");
                return false;
            }
            PairedState before = PairedState.read(context);
            if (!pairedMarker.write(context, sessionId)) return false;
            if (inTime.getAsBoolean()) return true;
            AdbLog.i(TAG, "写已配对标记的过程中过了截止（或被撤掉）：改回写之前的，这次不算配好");
            before.restore(context);
            return false;
        });
    }

    /** 已配对标记和写它的会话号此刻的值（没落盘、跨过截止时改回去用）。 */
    private static final class PairedState {
        final boolean had;
        final boolean was;
        final boolean hadSession;
        final int wasSession;

        private PairedState(SharedPreferences p) {
            had = p.contains(KEY_PAIRED);
            was = p.getBoolean(KEY_PAIRED, false);
            hadSession = p.contains(KEY_PAIRED_SESSION);
            wasSession = p.getInt(KEY_PAIRED_SESSION, -1);
        }

        static PairedState read(Context context) {
            return new PairedState(prefs(context));
        }

        /** 改回（同步写）；返回是否落盘。 */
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

    /** 写已配对标记（单测换掉，模拟落盘失败；集成复检 F13）。返回是否落盘。 */
    interface PairedMarker {
        boolean write(Context context, int sessionId);
    }

    static volatile PairedMarker pairedMarker = AndroidAdb::setPairedFor;

    public static AdbTls tls(AdbIdentity identity) {
        return new AdbTls(identity, EXPORTER);
    }

    /** 删除钥匙、已配对标记和端口缓存（「忘记配对」用）；设备那边的授权记录要由用户在系统设置里撤销。 */
    public static ClearResult forget(Context context) {
        // 复检 m1：和连 adbd 的握手串行。连接器整轮候选遍历都拿着这把锁（取锁时查过已配对），解除插不进候选之间，
        // 清掉钥匙之后不会再用先前装入的身份去握手；正在进行的那次握手做完才清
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
            // O40：先清已配对标记、再清钥匙，两步在钥匙来源的同一把锁里（代次先加一，配对提交插不进来写回标记）。
            // 两步之间别的线程（握手前复核、引擎读配对状态）看到的是「没配对」，不会是「已配对、钥匙没了」。
            // 同步写：之后马上会结束配对会话、收回授权，标记不能晚于钥匙落盘（检视 A6）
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
        // 复检 M3：「解除中」不在这里结束，由解除配对做完（引擎 finally 里 close）时结束
    }

    /** 清钥匙最多等正在进行的握手这么久（一轮连接有自己的截止时间，正常远小于这个）。 */
    static final long FORGET_LOCK_WAIT_MS = 15_000L;

    /** 和 adbd 握手共用的锁（ENG-A 的 VdBuiltinLocks.HANDSHAKE；单测可换）。 */
    static volatile java.util.concurrent.locks.ReentrantLock handshakeLock =
            com.jinyule.mirror.sender.vd.builtin.VdBuiltinLocks.HANDSHAKE;

    public static boolean paired(Context context) {
        return prefs(context).getBoolean(KEY_PAIRED, false);
    }

    /** 配对成功过的镜投钥匙指纹，跨解除配对保留，用来识别旧记录。 */
    public static Set<String> pairingFingerprints(Context context) {
        Set<String> saved = prefs(context).getStringSet(KEY_PAIRING_FINGERPRINTS, null);
        return saved == null ? new LinkedHashSet<>() : new LinkedHashSet<>(saved);
    }

    /** 把当前已读出的镜投钥匙登记为历史指纹，供删除前核对归属。 */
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

    /**
     * 配对成功：已配对标记和「是哪次配对会话写的」一起同步写（commit：配对成功后进程随时可能被冻住或杀掉，检视
     * REVIEW-p1-base-poc M9；集成检视 a4：会话推进前被杀，恢复时凭会话号认这次成功）。只经 {@link #commitPairing} 调。
     *
     * <p>返回是否落盘（集成复检 F13）。没落盘时 SharedPreferences 的内存里已经是新值，这里改回原来的，
     * 免得本进程读到的和磁盘上的不一样（改回也写不进磁盘的话，磁盘上本来就还是原来的）。
     */
    public static boolean setPairedFor(Context context, int sessionId) {
        SharedPreferences p = prefs(context);
        PairedState before = new PairedState(p);
        if (p.edit().putBoolean(KEY_PAIRED, true).putInt(KEY_PAIRED_SESSION, sessionId).commit()) return true;
        AdbLog.w(TAG, "已配对标记没写进去，这次配对不算配好");
        before.restore(context);
        return false;
    }

    /** 写已配对标记的那次配对会话；没有为 -1。 */
    public static int pairedSession(Context context) {
        return prefs(context).getInt(KEY_PAIRED_SESSION, -1);
    }

    public static AdbConnectPort.PortCache portCache(Context context) {
        SharedPreferences p = prefs(context);
        return new AdbConnectPort.PortCache() {
            @Override
            public Integer load() {
                int v = p.getInt(KEY_PORT, 0);
                return v > 0 ? v : null;
            }

            @Override
            public void save(int port) {
                p.edit().putInt(KEY_PORT, port).apply();
            }
        };
    }

    /** service.adb.tls.port；读不到（被拦或没开无线调试）返回 null。 */
    @SuppressLint("PrivateApi") // android.os.SystemProperties 是隐藏类；读不到就靠缓存、mDNS 和手填端口
    public static Integer tlsPortProperty() {
        try {
            Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, TLS_PORT_PROPERTY);
            if (!(v instanceof String)) return null;
            int port = Integer.parseInt(((String) v).trim());
            return port > 0 && port <= 65535 ? port : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /**
     * 连接过程中每个候选的把关（集成检视 A2、A3）：TCP 连上后、握手前问一次（拦下就抛
     * {@link AdbConnectionException.Reason#ABORTED}）；每次失败马上回报，由调用方按类别记账。
     */
    public interface ConnectGuard {
        void beforeHandshake(int port, AdbConnectPort.Source source) throws AdbConnectionException;

        void onFailure(int port, AdbConnectPort.Source source, AdbConnectionException e);
    }

    /** 连上的结果：连接本身 + 端口 + 端口从哪来的（集成检视 A1 判断要不要另行确认对端）。 */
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

    /** 一步到位：按 AdbConnectPort 找端口并连上本机 adbd（阻塞，别在主线程）。guard 可为 null。 */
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
            @Override
            public byte[] read() throws AdbKeyUnreadableException {
                return file.read();
            }

            @Override
            public void write(byte[] pkcs8) throws IOException {
                file.write(pkcs8);
            }

            @Override
            public ClearResult clear() {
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
        if (k instanceof SecretKey) return (SecretKey) k;
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        gen.init(new KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }
}
