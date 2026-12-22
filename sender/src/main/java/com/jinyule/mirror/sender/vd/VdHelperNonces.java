/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/shell/HelperHandoff.kt
 * （HandoffNonces、NonceSlots、NonceStore）和 app/src/main/java/com/wangzan101/mika/cap/phone/shell/HelperHub.kt（PrefsNonceStore）@c1d5ff108，Kotlin→Java。
 * 删去/改动：删去「用电脑启动」的 usb 口令和墙上时钟、resets 计数流；Slots/Store 改成 Java 类与接口；
 * SharedPreferences 实现改名 PrefsStore、文件名 vd_helper。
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
package com.jinyule.mirror.sender.vd;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 镜投生成、一次有效的交接口令。任何一枚被用掉，几枚都作废，并换发一枚新的 resume 口令给收下的助手；
 * 存下来是为了镜投进程被杀后，还活着的助手拿它重新交接时新进程认得。clock 量启动口令的时效（用开机以来的毫秒数）。
 */
public final class VdHelperNonces {
    /** 启动口令的时效：覆盖 App 开着流等交接（15 秒）再留些余量。 */
    public static final long LAUNCH_TTL_MS = 30_000L;

    /**
     * 持久化的两枚口令：resume 给正在跑的助手下次交接用，launch 给刚从 adbd 起的新助手用，
     * launchAt 是 launch 的签发时间。
     */
    public static final class Slots {
        public final String resume;
        public final String launch;
        public final long launchAt;

        public Slots(String resume, String launch, long launchAt) {
            this.resume = resume;
            this.launch = launch;
            this.launchAt = launchAt;
        }

        static final Slots EMPTY = new Slots(null, null, 0);
    }

    public interface Store {
        Slots load();

        void save(Slots slots);
    }

    private static final SecureRandom RNG = new SecureRandom();

    private final Store store;
    private final LongSupplier clock;
    private final Supplier<String> random;

    public VdHelperNonces(Store store, LongSupplier clock) {
        this(store, clock, VdHelperNonces::randomNonce);
    }

    VdHelperNonces(Store store, LongSupplier clock, Supplier<String> random) {
        this.store = store;
        this.clock = clock;
        this.random = random;
    }

    /** 经 adbd 起新助手前调：签发一枚启动口令（之前没用上的启动口令随之作废，resume 不动）。 */
    public synchronized String issueLaunch() {
        String n = random.get();
        store.save(new Slots(store.load().resume, n, clock.getAsLong()));
        return n;
    }

    public synchronized boolean matches(String nonce) {
        if (nonce == null) return false;
        Slots s = store.load();
        long age = clock.getAsLong() - s.launchAt;
        // 启动口令只在交接等待期内有效；没用上的过期作废，时钟倒退也不认
        String launch = age >= 0 && age <= LAUNCH_TTL_MS ? s.launch : null;
        return same(nonce, s.resume) | same(nonce, launch);
    }

    /** 口令是哪一种（集成检视 A4：启动口令和 resume 口令分开认）；都不对返回 null。 */
    public synchronized Boolean isResume(String nonce) {
        if (nonce == null) return null;
        Slots s = store.load();
        if (same(nonce, s.resume)) return Boolean.TRUE;
        long age = clock.getAsLong() - s.launchAt;
        String launch = age >= 0 && age <= LAUNCH_TTL_MS ? s.launch : null;
        return same(nonce, launch) ? Boolean.FALSE : null;
    }

    /** 换发出去的 resume 口令没送到（连接器不收这次交接）：作废它，免得下次白等宽限。只在它仍是当前那枚时动。 */
    public synchronized void revokeResume(String next) {
        Slots s = store.load();
        if (next != null && same(next, s.resume)) store.save(new Slots(null, s.launch, s.launchAt));
    }

    /** 复检 M2：连接器不收的启动口令作废（只在它仍是当前那枚时动，resume 不动）。 */
    public synchronized void revokeLaunch(String nonce) {
        Slots s = store.load();
        if (nonce != null && same(nonce, s.launch)) store.save(new Slots(s.resume, null, 0));
    }

    /** 口令对就用掉它（几枚一起作废）并返回换发的新 resume 口令，不对返回 null。 */
    public synchronized String accept(String nonce) {
        if (!matches(nonce)) return null;
        String next = random.get();
        store.save(new Slots(next, null, 0));
        return next;
    }

    /** 有没有发出去的 resume 口令（有 = 可能有助手还活着、会来重新交接；检视 M2 的交接宽限用）。 */
    public synchronized boolean hasResume() {
        return store.load().resume != null;
    }

    /** 全部作废（还活着的助手下次交接会被拒绝并退出）。 */
    public synchronized void clear() {
        store.save(Slots.EMPTY);
    }

    private static boolean same(String a, String b) {
        return b != null && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /** 32 字节随机数的十六进制。 */
    public static String randomNonce() {
        byte[] b = new byte[32];
        RNG.nextBytes(b);
        return VdHelperHandoff.hex(b);
    }

    /** 存在 App 私有 SharedPreferences 里。 */
    public static final class PrefsStore implements Store {
        private static final String PREFS = "vd_helper";
        private final SharedPreferences prefs;

        public PrefsStore(Context context) {
            prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            resolver = context.getContentResolver();
        }

        private final android.content.ContentResolver resolver;

        @Override
        public Slots load() {
            // 检视 m8：launchAt 是 elapsedRealtime，重启后归零；换了一次开机就不认旧的启动口令
            boolean sameBoot = prefs.getInt("boot", -2) == bootCount();
            return new Slots(prefs.getString("resume", null), sameBoot ? prefs.getString("launch", null) : null,
                    prefs.getLong("launchAt", 0));
        }

        private int bootCount() {
            return android.provider.Settings.Global.getInt(resolver, android.provider.Settings.Global.BOOT_COUNT, -1);
        }

        /** 同步写：助手拿到新口令后镜投可能马上被杀，新进程要认得它。 */
        @SuppressLint("ApplySharedPref")
        @Override
        public void save(Slots slots) {
            prefs.edit()
                    .putString("resume", slots.resume)
                    .putString("launch", slots.launch)
                    .putLong("launchAt", slots.launchAt)
                    .putInt("boot", bootCount())
                    .commit();
        }
    }
}
