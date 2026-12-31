/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbConnectPort.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：协程改成阻塞调用；删去扫本机端口（LocalPortScan）、候选个数上报（ConnectCandidates）和 TCPIP_PORT；其余顺序与重试规则不变。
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

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/** 按 Source 声明顺序寻找本机 adbd。来源不证明身份，每个端口最多握手一次，被退避的端口排到最后。 */
public final class AdbConnectPort {
    public static final String LOCALHOST = "127.0.0.1";

    public enum Source { PROPERTY, CACHE, MDNS, MANUAL }

    public interface PortCache {
        Integer load();

        void save(int port);
    }

    public interface Opener<T> {
        T open(String host, int port, Source source) throws AdbConnectionException, InterruptedException;
    }

    /** 验证通过才写缓存。返回 false 时实现负责关闭结果，抛 ABORTED 停止整轮。 */
    public interface Verifier<T> {
        boolean verify(T result, int port, Source source) throws AdbConnectionException, InterruptedException;
    }

    private final Supplier<Integer> property;
    private final AdbServiceFinder finder;
    private final PortCache cache;
    private final Supplier<Integer> manual;
    private final long mdnsTimeoutMs;

    public AdbConnectPort(Supplier<Integer> property, AdbServiceFinder finder, PortCache cache, Supplier<Integer> manual) {
        this(property, finder, cache, manual, 3_000);
    }

    public AdbConnectPort(Supplier<Integer> property, AdbServiceFinder finder, PortCache cache, Supplier<Integer> manual,
            long mdnsTimeoutMs) {
        this.property = property;
        this.finder = finder;
        this.cache = cache;
        this.manual = manual;
        this.mdnsTimeoutMs = mdnsTimeoutMs;
    }

    public <T> T connect(Opener<T> open) throws AdbConnectionException, InterruptedException {
        return connect(open, null, null);
    }

    /** 全部失败时优先报告 UNAUTHORIZED（明确拒绝优先），否则抛最后一个错。 */
    public <T> T connect(Opener<T> open, Verifier<T> verify, java.util.function.IntPredicate later)
            throws AdbConnectionException, InterruptedException {
        Set<Integer> tried = new HashSet<>();
        List<Integer> deferredPorts = new java.util.ArrayList<>();
        List<Source> deferredSources = new java.util.ArrayList<>();
        Attempts<T> a = new Attempts<>(open, verify);
        for (Source source : Source.values()) {
            List<Integer> ports;
            try {
                ports = ports(source);
            } catch (RuntimeException unavailable) {
                continue;
            }
            for (Integer port : ports) {
                if (port == null || port < 1 || port > 65535 || !tried.add(port)) continue;
                if (later != null && later.test(port)) {
                    deferredPorts.add(port);
                    deferredSources.add(source);
                    continue;
                }
                T r = a.attempt(port, source);
                if (r != null) return r;
            }
        }
        for (int k = 0; k < deferredPorts.size(); k++) {
            T r = a.attempt(deferredPorts.get(k), deferredSources.get(k));
            if (r != null) return r;
        }
        if (a.rejected != null) throw a.rejected;
        if (a.last != null) throw a.last;
        throw new AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "no wireless debugging port found");
    }

    private final class Attempts<T> {
        final Opener<T> open;
        final Verifier<T> verify;
        AdbConnectionException last;
        AdbConnectionException rejected;

        Attempts(Opener<T> open, Verifier<T> verify) {
            this.open = open;
            this.verify = verify;
        }

        T attempt(int port, Source source) throws AdbConnectionException, InterruptedException {
            T result;
            try {
                result = open.open(LOCALHOST, port, source);
            } catch (AdbConnectionException e) {
                // 地址策略失败不是这个端口暂时不可用：不能换端口继续，更不能稍后自动重试。闸门拦下也立刻停。
                if (e.reason == AdbConnectionException.Reason.NOT_LOCAL
                        || e.reason == AdbConnectionException.Reason.ABORTED) throw e;
                if (e.reason == AdbConnectionException.Reason.UNAUTHORIZED && (rejected == null || (e.definite
                        && !rejected.definite))) {
                    rejected = e;
                }
                last = e;
                return null;
            }
            if (verify != null && !verify.verify(result, port, source)) {
                last = new AdbConnectionException(AdbConnectionException.Reason.PROTOCOL,
                        "port " + port + " (" + source + "): peer identity not confirmed");
                return null;
            }
            cache.save(port);
            return result;
        }
    }

    private List<Integer> ports(Source source) throws InterruptedException {
        return switch (source) {
            case PROPERTY -> one(property.get());
            case CACHE -> one(cache.load());
            case MDNS -> finder.findPorts(AdbServiceFinder.CONNECT, mdnsTimeoutMs);
            case MANUAL -> one(manual.get());
        };
    }

    private static List<Integer> one(Integer port) {
        return port == null ? Collections.emptyList() : Collections.singletonList(port);
    }
}
