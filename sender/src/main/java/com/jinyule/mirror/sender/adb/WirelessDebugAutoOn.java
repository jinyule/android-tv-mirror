/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/shell/WirelessDebuggingAutoOn.kt
 * @c1d5ff108，Kotlin→Java。
 * 删去/改动：协程 delay 换成可注入的 Sleeper（阻塞，别在主线程）；StateFlow 换成普通字段；「这个 Wi‑Fi 没被允许」改成
 * 按网络（BSSID，读不到时用网关指纹）记下并持久化（IMPL-SPEC §12.10.2 notAllowed），换到别的网络不受影响，
 * 回到记过的网络也不再反复写；写入被拒也按这个网络记下（协调者 12-19 答复）；写的路径分「经助手」「镜投自己」
 * 「都不行 → 引导」（协调者 12-19 答复）。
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

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 镜投助手要启动、无线调试却关着时，替用户把它打开（只开不关；IMPL-SPEC §12.10.13 #24，BEHAVIOR 增补稿 §5）。
 * 纯逻辑（JVM 单测见 WirelessDebugAutoOnTest），系统读写由 {@link Io} 注入（{@link WirelessDebugSwitch} 是安卓那边）。
 *
 * <p>依赖的安卓原版行为（AdbDebuggingManager 对 {@code adb_wifi_enabled} 的处理）：写成 1 后系统检查当前 Wi‑Fi，
 * 没连 Wi‑Fi、或这个网络（按 BSSID）不在「始终允许」名单里，就马上写回 0 并弹框问用户。所以写完看
 * {@link #SETTLE_MS}：这期间读到关着就当这个网络没被允许，记下它、停手（每写一次系统就弹一次框），
 * 等换网络、用户亲手打开或助手起来了（{@link #reset}）再说。
 *
 * <p>限频：两次写至少隔 10 秒，之后加倍，封顶 5 分钟；连写 {@link #MAX_WRITES} 次都没让助手起来就停手。
 */
public final class WirelessDebugAutoOn {
    /** 写完后看多久有没有被系统拨回去。 */
    public static final long SETTLE_MS = 3_000L;
    public static final long POLL_MS = 250L;
    public static final int MAX_WRITES = 3;
    public static final long BASE_GAP_MS = 10_000L;
    public static final long MAX_GAP_MS = 5 * 60_000L;
    /** 记多少个「没被允许」的网络（多了丢最早的）。 */
    public static final int MAX_NETWORKS = 16;

    /** 谁来写。 */
    public enum Writer {
        /** 镜投助手在运行：经助手写（协调者 12-19：优先）。 */
        HELPER,
        /** 助手不在，但镜投自己持有 WRITE_SECURE_SETTINGS（「重启后自动准备」开着时经助手授予过）。 */
        APP,
        /** 都不行：走引导（V50）。 */
        NONE;

        /** 每次实时判断（授权会被收回，不缓存）。 */
        public static Writer pick(boolean helperReady, boolean appHasPermission) {
            if (helperReady) return HELPER;
            if (appHasPermission) return APP;
            return NONE;
        }
    }

    /** 此刻要不要写。 */
    public enum Gate {
        /** 写。 */
        ACT,
        /** 离上一次写太近，等 {@link Decision#waitMs} 再来。 */
        WAIT,
        /** 用户关了「重启后自动准备」。 */
        DECLINED,
        /** 没有能写的路径（助手不在、镜投没授权）：走引导。 */
        NO_WRITER,
        /** 这台手机没有无线调试。 */
        UNSUPPORTED,
        /** 没连 Wi‑Fi：写了也会被拨回。 */
        NO_WIFI,
        /** 这个网络记过「没被允许」或「写入被拒」。 */
        NOT_ALLOWED_HERE,
        /** 已经连写了 {@link #MAX_WRITES} 次。 */
        GAVE_UP,
        /** 无线调试本来就开着。 */
        ALREADY_ON
    }

    public static final class Decision {
        public final Gate gate;
        public final long waitMs;

        Decision(Gate gate, long waitMs) {
            this.gate = gate;
            this.waitMs = waitMs;
        }

        @Override
        public String toString() {
            return gate + (gate == Gate.WAIT ? "（" + waitMs + " ms）" : "");
        }
    }

    /** 一次写的结果。 */
    public enum Outcome {
        /** 写开了，3 秒内没被拨回（读不到时也算）。 */
        ON,
        /** 写了但 3 秒内被系统拨回：这个网络没被「始终允许」。 */
        NOT_ALLOWED,
        /** 系统不让写（返回失败或抛异常）。 */
        REFUSED,
        /** 这次没写：限频等待中。 */
        WAIT,
        /** 这次没写：用户关了自动准备 / 没有能写的路径 / 已停手。 */
        SKIPPED,
        /** 没连 Wi‑Fi。 */
        NO_WIFI,
        /** 这台手机没有无线调试。 */
        UNSUPPORTED
    }

    /** 系统那边。 */
    public interface Io {
        /** 无线调试开关；读不到为 null。 */
        Boolean read();

        /** 写成打开；系统不让写时返回 false 或抛异常。 */
        boolean write(Writer via) throws Exception;
    }

    public interface Clock {
        long now();
    }

    public interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    /** 持久化记下的网络（逗号分隔的一串；网络标识里没有逗号）。 */
    public interface Store {
        String load();

        void save(String value);
    }

    private final Io io;
    private final Clock clock;
    private final Sleeper sleeper;
    private final Store store;
    private final LinkedHashSet<String> blocked = new LinkedHashSet<>();
    private int writes;
    private long lastWriteAt;
    private Outcome last;
    private String refusal;

    public WirelessDebugAutoOn(Io io, Clock clock, Sleeper sleeper, Store store) {
        this.io = io;
        this.clock = clock;
        this.sleeper = sleeper;
        this.store = store;
        String s = store == null ? null : store.load();
        if (s != null) for (String k : s.split(",")) if (!k.isEmpty()) blocked.add(k);
    }

    /** 写过 {@code writes} 次之后，下一次至少隔多久：第一次不等，之后 10 秒、20 秒……封顶 5 分钟。 */
    public static long gapAfter(int writes) {
        if (writes <= 0) return 0L;
        return Math.min(BASE_GAP_MS << Math.min(writes - 1, 20), MAX_GAP_MS);
    }

    /** 判定（纯函数）。顺序：用户关了 → 没有写的路径 → 没有无线调试 → 已开着 → 没 Wi‑Fi → 这个网络不行 → 写够了 → 限频。 */
    public static Decision decide(boolean wants, Writer writer, boolean usable, Boolean on, boolean wifi, boolean blockedHere,
            int writes, long sinceLastMs) {
        if (!wants) return new Decision(Gate.DECLINED, 0);
        if (writer == Writer.NONE) return new Decision(Gate.NO_WRITER, 0);
        if (!usable) return new Decision(Gate.UNSUPPORTED, 0);
        if (Boolean.TRUE.equals(on)) return new Decision(Gate.ALREADY_ON, 0);
        if (!wifi) return new Decision(Gate.NO_WIFI, 0);
        if (blockedHere) return new Decision(Gate.NOT_ALLOWED_HERE, 0);
        if (writes >= MAX_WRITES) return new Decision(Gate.GAVE_UP, 0);
        long gap = gapAfter(writes);
        if (sinceLastMs < gap) return new Decision(Gate.WAIT, gap - sinceLastMs);
        return new Decision(Gate.ACT, 0);
    }

    public synchronized Decision gate(boolean wants, Writer writer, boolean usable, boolean wifi, String network) {
        return decide(wants, writer, usable, io.read(), wifi, isBlocked(network), writes, clock.now() - lastWriteAt);
    }

    /**
     * 判定后该写就写，并等系统处理完（最长 {@link #SETTLE_MS}）。阻塞，别在主线程。
     * 被拨回或写入被拒：按 {@code network} 记下，之后在这个网络上不再写。
     */
    public Outcome request(boolean wants, Writer writer, boolean usable, boolean wifi, String network) throws InterruptedException {
        Decision d = gate(wants, writer, usable, wifi, network);
        switch (d.gate) {
            case ACT:
                break;
            case ALREADY_ON:
                return setLast(Outcome.ON);
            case WAIT:
                return setLast(Outcome.WAIT);
            case NO_WIFI:
                return setLast(Outcome.NO_WIFI);
            case UNSUPPORTED:
                return setLast(Outcome.UNSUPPORTED);
            case NOT_ALLOWED_HERE:
                return setLast(Outcome.NOT_ALLOWED);
            default:
                return setLast(Outcome.SKIPPED);
        }
        synchronized (this) {
            writes++;
            lastWriteAt = clock.now();
        }
        boolean accepted;
        try {
            accepted = io.write(writer);
            if (!accepted) synchronized (this) { refusal = "写入返回失败"; }
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            accepted = false;
            synchronized (this) { refusal = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(); }
        }
        if (!accepted) {
            block(network);
            return setLast(Outcome.REFUSED);
        }
        if (Boolean.FALSE.equals(io.read())) {
            block(network);
            return setLast(Outcome.NOT_ALLOWED);
        }
        long waited = 0;
        while (waited < SETTLE_MS) {
            sleeper.sleep(POLL_MS);
            waited += POLL_MS;
            if (Boolean.FALSE.equals(io.read())) {
                block(network);
                return setLast(Outcome.NOT_ALLOWED);
            }
        }
        return setLast(Outcome.ON);
    }

    /** 换了网络、用户点了重试、助手起来了：限频从头算（记下的网络不动）。 */
    public synchronized void reset() {
        writes = 0;
        lastWriteAt = 0;
        refusal = null;
    }

    /** 在这个网络上看到无线调试开着（用户亲手打开、勾了「始终允许」）：不再记它，限频也从头算。 */
    public synchronized void sawOn(String network) {
        reset();
        if (network != null && blocked.remove(network)) persist();
    }

    /**
     * 网络标识换了规则时的迁移（{@link WirelessDebugSwitch#keys}）：{@code legacy} 是旧规则在这个网络上算出的标识。
     * 新标识没记过、旧标识记过 → 把旧的那条改记成新标识（同一个网络，不当成换了网络）。改了返回 true。
     */
    public synchronized boolean adopt(String network, String legacy) {
        if (network == null || network.isEmpty() || legacy == null || legacy.equals(network)) return false;
        if (!blocked.remove(legacy)) return false;
        blocked.add(network);
        persist();
        return true;
    }

    /** 解除配对：全部清掉。 */
    public synchronized void clearAll() {
        reset();
        blocked.clear();
        last = null;
        persist();
    }

    public synchronized boolean isBlocked(String network) {
        return network != null && blocked.contains(network);
    }

    public synchronized List<String> blockedNetworks() {
        return Collections.unmodifiableList(new ArrayList<>(blocked));
    }

    public synchronized int writes() {
        return writes;
    }

    /** 最近一次 {@link #request} 的结果；没做过为 null。 */
    public synchronized Outcome last() {
        return last;
    }

    /** 写入被拒时系统给的原因（日志用）。 */
    public synchronized String refusal() {
        return refusal;
    }

    private synchronized Outcome setLast(Outcome o) {
        last = o;
        return o;
    }

    private synchronized void block(String network) {
        if (network == null || network.isEmpty()) return;
        blocked.remove(network);
        blocked.add(network);
        while (blocked.size() > MAX_NETWORKS) {
            String first = blocked.iterator().next();
            blocked.remove(first);
        }
        persist();
    }

    private void persist() {
        if (store == null) return;
        store.save(String.join(",", blocked));
    }
}
