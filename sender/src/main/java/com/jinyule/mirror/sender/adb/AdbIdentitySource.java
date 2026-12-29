/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbIdentity.kt（AdbIdentitySource、AdbKeyState 部分）@c1d5ff108，Kotlin→Java。
 * 删去/改动：AdbKeyState 改为嵌套枚举 State；名字改成构造时给定的字符串；日志改用 AdbLog；其余不变。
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

import com.jinyule.mirror.sender.adb.AdbKeyStore.ClearResult;

import java.io.IOException;
import java.util.function.Supplier;

/**
 * 一个进程里的 adb 身份只有一份：配对和连接拿到的一定是同一把钥匙，不会因为某次读失败各用各的。
 * <ul>
 * <li>连接（{@link #forConnect()}）只认存着的那把：没有就抛 {@link AdbKeyUnreadableException.KeyMissing}，
 * 读不出就抛 {@link AdbKeyUnreadableException}（暂时的 / 永久的分开），都不会临时造一把未配对的钥匙去握手（检视 A8）。</li>
 * <li>配对（{@link #forPairing()}）：存着的读得出就用它；一把都没有就新建并存下；暂时读不出就抛（不动旧钥匙，稍后再试）；
 * 永久读不出才新造一把，<b>只放在内存里</b>，配对协议成功、{@link #commitPairing} 时才替换旧文件（检视 A8）。</li>
 * <li>{@link #forget} 让代次加一：之前取的配对钥匙提交不了，解除配对后不会被晚到的配对结果写回（检视 A6）。</li>
 * </ul>
 */
public final class AdbIdentitySource {
    public enum State {
        /** 这个进程里还没用过钥匙。 */
        NOT_LOADED,
        /** 读回了已存的那把。 */
        LOADED,
        /** 之前没有（或配对成功后换掉了读不出的那把），新建了一把并存下。 */
        CREATED,
        /** 存着一把却读不出来：要重新配对。 */
        UNREADABLE,
    }

    /** 配对用的钥匙和取的时候的代次；配对成功后凭它 {@link #commitPairing}。 */
    public static final class PairingKey {
        public final AdbIdentity identity;
        final long epoch;
        /** 新造的、还没存下（存着的那把永久读不出）：提交时才替换旧文件。 */
        public final boolean fresh;

        PairingKey(AdbIdentity identity, long epoch, boolean fresh) {
            this.identity = identity;
            this.epoch = epoch;
            this.fresh = fresh;
        }
    }

    private static final String TAG = "镜投.adb钥匙";

    private final AdbKeyStore store;
    private final String name;
    /** 存着、读得出（或配对成功后刚存下）的那把。 */
    private AdbIdentity cached;
    /** 存着的那把永久读不出时给配对新造的一把：配对成功前不写盘、不覆盖旧文件。 */
    private AdbIdentity pending;
    /** 解除配对一次加一。 */
    private long epoch;
    private volatile State state = State.NOT_LOADED;
    private volatile String problem;

    public AdbIdentitySource(AdbKeyStore store, String name) {
        this.store = store;
        this.name = name;
    }

    public State state() {
        return state;
    }

    /** 最近一次读不出的原因（诊断信息用）；读得出时为 null。 */
    public String problem() {
        return problem;
    }

    public synchronized long epoch() {
        return epoch;
    }

    /** 连接用：只认存着的那把；没有、读不出都抛，不新建、不覆盖。 */
    public synchronized AdbIdentity forConnect() throws AdbKeyUnreadableException {
        if (cached != null) return cached;
        AdbIdentity id = load();
        if (id == null) {
            throw new AdbKeyUnreadableException("no stored adb key", new AdbKeyUnreadableException.KeyMissing(), false);
        }
        return id;
    }

    /**
     * 配对用（会阻塞：第一次可能要生成 RSA-2048）。暂时读不出抛 {@link AdbKeyUnreadableException}（temporary），
     * 旧钥匙原样留着；写新钥匙失败抛 IOException。
     */
    public synchronized PairingKey forPairing() throws AdbKeyUnreadableException, IOException {
        if (cached != null) return new PairingKey(cached, epoch, false);
        if (pending != null) return new PairingKey(pending, epoch, true);
        try {
            AdbIdentity id = load();
            if (id != null) return new PairingKey(id, epoch, false);
            // 一把都没有：新建并存下（没有旧钥匙可丢）
            return new PairingKey(create(), epoch, false);
        } catch (AdbKeyUnreadableException e) {
            if (e.temporary) {
                AdbLog.w(TAG, "存着的 adb 钥匙暂时读不出，不换钥匙，稍后再试", e);
                throw e;
            }
            AdbLog.w(TAG, "存着的 adb 钥匙读不出，这次配对用一把新的（配对成功后才替换旧的）", e);
            pending = AdbIdentity.generate(name);
            return new PairingKey(pending, epoch, true);
        }
    }

    /**
     * 配对协议成功后提交：取钥匙之后解除过配对（代次变了）就不提交，返回 false；新造的那把这时才写盘替换旧文件，
     * 写不进去也返回 false。提交成功后在同一把锁里执行 {@code markPaired}（写已配对标记），和 {@link #forget} 互斥。
     *
     * <p>集成复检 F13：{@code markPaired} 返回标记实际有没有落盘，没落盘也返回 false（按实际落盘的结果结算）。
     * 这时新造的钥匙已经替换了旧文件、设备也认下了它，留着；换新码再填时用的还是这一把。
     */
    public synchronized boolean commitPairing(PairingKey key, java.util.function.BooleanSupplier markPaired) {
        if (key == null || key.epoch != epoch) {
            AdbLog.w(TAG, "配对钥匙是解除配对前取的，丢掉这次配对结果");
            return false;
        }
        if (key.identity == pending) {
            try {
                store.clear();
                store.write(pending.keyPair().getPrivate().getEncoded());
            } catch (IOException e) {
                AdbLog.w(TAG, "配对成功了，但新钥匙没存下（要重新配对）", e);
                return false;
            }
            cached = pending;
            pending = null;
            state = State.CREATED;
            problem = null;
        } else if (key.identity != cached) {
            AdbLog.w(TAG, "配对钥匙已经不是现在这把，丢掉这次配对结果");
            return false;
        }
        if (markPaired != null && !markPaired.getAsBoolean()) {
            AdbLog.w(TAG, "配对成功了，但已配对标记没落盘，这次不算配好");
            return false;
        }
        return true;
    }

    /** 解除配对：代次加一、清除缓存，返回钥匙的清除结果。 */
    public ClearResult forget() {
        return forget(null);
    }

    /**
     * 同上，在清钥匙之前、同一把锁里先跑 {@code clearMark}（清已配对标记；O40）。顺序是：代次加一（之后解除前取的钥匙
     * 提交不了）→ 清标记 → 清钥匙。标记提交成功时，两步之间别的线程读到的是「没配对、钥匙还在」（和配对前一样），不会是「已配对、没钥匙」；
     * {@link #commitPairing} 和它互斥，插不进两步之间把标记写回来。{@code clearMark} 抛出也照样清钥匙。
     */
    public synchronized ClearResult forget(java.util.function.BooleanSupplier clearMark) {
        return forgetLocked(() -> {
            if (clearMark == null) return ClearResult.ABSENT;
            return clearMark.getAsBoolean() ? ClearResult.CLEARED : ClearResult.FAILED;
        }, store::clear);
    }

    /** 解除结果要同时反映两步。仅在这个入口把单步异常记为未知，原布尔接口仍向调用方抛出。 */
    synchronized ClearResult forgetForUnpair(Supplier<ClearResult> clearMark) {
        return forgetLocked(() -> attempt(clearMark), () -> attempt(store::clear));
    }

    private static ClearResult attempt(Supplier<ClearResult> clear) {
        try {
            return clear.get();
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "未能确认本机配对信息的清除步骤", e);
            return ClearResult.UNKNOWN;
        }
    }

    private ClearResult forgetLocked(Supplier<ClearResult> clearMark, Supplier<ClearResult> clearKeys) {
        epoch++;
        cached = null;
        pending = null;
        ClearResult marker;
        ClearResult keys;
        try {
            marker = clearMark.get();
        } finally {
            try {
                keys = clearKeys.get();
            } finally {
                state = State.NOT_LOADED;
                problem = null;
            }
        }
        return ClearResult.combine(marker, keys);
    }

    /** 读存着的那把；没有返回 null。 */
    private AdbIdentity load() throws AdbKeyUnreadableException {
        byte[] bytes;
        try {
            bytes = store.read();
        } catch (AdbKeyUnreadableException e) {
            throw unreadable(e);
        }
        if (bytes == null) return null;
        AdbIdentity id;
        try {
            id = AdbIdentity.fromPkcs8(bytes, name);
        } catch (AdbKeyUnreadableException e) {
            throw unreadable(e);
        }
        state = State.LOADED;
        problem = null;
        cached = id;
        return id;
    }

    private AdbIdentity create() throws IOException {
        AdbIdentity id = AdbIdentity.generate(name);
        store.write(id.keyPair().getPrivate().getEncoded());
        state = State.CREATED;
        problem = null;
        cached = id;
        return id;
    }

    private AdbKeyUnreadableException unreadable(AdbKeyUnreadableException e) {
        state = State.UNREADABLE;
        StringBuilder sb = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (sb.length() > 0) sb.append(" <- ");
            sb.append(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        }
        problem = sb.length() > 200 ? sb.substring(0, 200) : sb.toString();
        AdbLog.w(TAG, "存着的 adb 钥匙读不出" + (e.temporary ? "（暂时）" : "，需要重新配对"), e);
        return e;
    }
}
