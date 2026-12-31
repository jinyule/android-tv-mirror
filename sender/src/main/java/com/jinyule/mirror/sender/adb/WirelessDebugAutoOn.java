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

/** 自动打开无线调试（IMPL-SPEC §12.10.13 #24）。写后系统可能立即拨回并询问用户，按网络记住拒绝以免反复弹框。 */
public final class WirelessDebugAutoOn {
    public static final long SETTLE_MS = 3_000L;
    public static final long POLL_MS = 250L;
    public static final int MAX_WRITES = 3;
    public static final long BASE_GAP_MS = 10_000L;
    public static final long MAX_GAP_MS = 5 * 60_000L;
    public static final int MAX_NETWORKS = 16;

    public enum Writer {
        HELPER, APP, NONE;

        /** 每次实时判断（授权会被收回，不缓存）。 */
        public static Writer pick(boolean helperReady, boolean appHasPermission) {
            if (helperReady) return HELPER;
            if (appHasPermission) return APP;
            return NONE;
        }
    }

    public enum Gate {
        ACT, WAIT, DECLINED, NO_WRITER, UNSUPPORTED, NO_WIFI, NOT_ALLOWED_HERE, GAVE_UP, ALREADY_ON
    }

    public static final class Decision {
        public final Gate gate;
        public final long waitMs;

        Decision(Gate gate, long waitMs) {
            this.gate = gate;
            this.waitMs = waitMs;
        }

        @Override public String toString() { return gate + (gate == Gate.WAIT ? "（" + waitMs + " ms）" : ""); }
    }

    public enum Outcome { ON, NOT_ALLOWED, REFUSED, WAIT, SKIPPED, NO_WIFI, UNSUPPORTED }

    public interface Io {
        /** 无线调试开关；读不到为 null。 */
        Boolean read();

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

    public static long gapAfter(int writes) {
        if (writes <= 0) return 0L;
        return Math.min(BASE_GAP_MS << Math.min(writes - 1, 20), MAX_GAP_MS);
    }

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

    /** 阻塞调用。写入被拒或被拨回才记住网络，读不到时按未拨回处理。 */
    public Outcome request(boolean wants, Writer writer, boolean usable, boolean wifi, String network) throws InterruptedException {
        Decision d = gate(wants, writer, usable, wifi, network);
        if (d.gate != Gate.ACT) {
            return setLast(switch (d.gate) {
                case ALREADY_ON -> Outcome.ON;
                case WAIT -> Outcome.WAIT;
                case NO_WIFI -> Outcome.NO_WIFI;
                case UNSUPPORTED -> Outcome.UNSUPPORTED;
                case NOT_ALLOWED_HERE -> Outcome.NOT_ALLOWED;
                default -> Outcome.SKIPPED;
            });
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
        // 写后立即读一次，再每隔 POLL_MS 检查，包含最后一个边界。
        for (long waited = 0; ; waited += POLL_MS) {
            if (Boolean.FALSE.equals(io.read())) {
                block(network);
                return setLast(Outcome.NOT_ALLOWED);
            }
            if (waited >= SETTLE_MS) break;
            sleeper.sleep(POLL_MS);
        }
        return setLast(Outcome.ON);
    }

    /** 只重置限频，保留网络记录。 */
    public synchronized void reset() {
        writes = 0;
        lastWriteAt = 0;
        refusal = null;
    }

    public synchronized void sawOn(String network) {
        reset();
        if (network != null && blocked.remove(network)) persist();
    }

    /** 迁移同一网络的旧指纹，不视为换网。 */
    public synchronized boolean adopt(String network, String legacy) {
        if (network == null || network.isEmpty() || legacy == null || legacy.equals(network)) return false;
        if (!blocked.remove(legacy)) return false;
        blocked.add(network);
        persist();
        return true;
    }

    public synchronized void clearAll() {
        reset();
        blocked.clear();
        last = null;
        persist();
    }

    public synchronized boolean isBlocked(String network) { return network != null && blocked.contains(network); }

    public synchronized List<String> blockedNetworks() {
        return Collections.unmodifiableList(new ArrayList<>(blocked));
    }

    public synchronized int writes() { return writes; }
    public synchronized Outcome last() { return last; }
    public synchronized String refusal() { return refusal; }

    private synchronized Outcome setLast(Outcome o) {
        last = o;
        return o;
    }

    private synchronized void block(String network) {
        if (network == null || network.isEmpty()) return;
        blocked.remove(network);
        blocked.add(network);
        while (blocked.size() > MAX_NETWORKS) blocked.remove(blocked.iterator().next());
        persist();
    }

    private void persist() {
        if (store == null) return;
        store.save(String.join(",", blocked));
    }
}
