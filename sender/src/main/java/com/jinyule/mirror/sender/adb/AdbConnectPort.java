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

/**
 * 找本机无线调试的连接端口并连上。按顺序试，哪个连上就停：系统属性（读得到才用）、上次连上的端口、mDNS 查到的每一个、
 * 用户填的端口。只靠 mDNS 不行：adbd 只在打开无线调试时登记一次服务，mDNS 守护进程重启后登记就没了；
 * mDNS 也可能同时查到已经失效的旧端口，所以查到几个试几个。
 *
 * <p>每个候选都告诉调用方它是从哪来的（{@link Source}）。来源只用来<b>找端口</b>，不证明对面是 adbd（复检 F1）：
 * 调用方用 {@link Verifier} 确认对端身份，确认通过才算连上、才写缓存（复检 F2）；没通过就关掉它接着试后面的候选。
 *
 * <p>集成检视 A2 / 复检 F4：同一端口 TLS 失败不再隔 300 毫秒立刻重握一次。一次遍历里每个端口最多握一次，被拒
 * （不管明确还是含糊）都接着试其余候选：只有一个端口是真的 adbd，后面的候选不会让 adbd 连续握手。最近握手失败过的端口
 * （{@link #connect(Opener, Verifier, java.util.function.IntPredicate)} 的 later）排到最后试，这样退避过后的下一次遍历
 * 不会总卡在同一个坏端口上。调用方的闸门拦下（{@link AdbConnectionException.Reason#ABORTED}）时立刻停。
 */
public final class AdbConnectPort {
    public static final String LOCALHOST = "127.0.0.1";

    /** 候选端口的来源（只用来找端口，不作身份证明，复检 F1）。 */
    public enum Source { PROPERTY, CACHE, MDNS, MANUAL }

    /** 上次连上的无线调试端口（App 私有存储）。 */
    public interface PortCache {
        Integer load();

        void save(int port);
    }

    public interface Opener<T> {
        T open(String host, int port, Source source) throws AdbConnectionException, InterruptedException;
    }

    /**
     * 连上之后确认对端（复检 F2）：返回 true 才算连上（写缓存、返回）；返回 false 时实现负责关掉 result，接着试下一个候选。
     * 剩余时间不够、要整体停下时抛 ABORTED。
     */
    public interface Verifier<T> {
        boolean verify(T result, int port, Source source) throws AdbConnectionException, InterruptedException;
    }

    private interface Ports {
        List<Integer> ports() throws InterruptedException;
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

    /** 用 open 依次试候选，返回第一个连上的结果（不另行确认对端）。 */
    public <T> T connect(Opener<T> open) throws AdbConnectionException, InterruptedException {
        return connect(open, null, null);
    }

    /**
     * 用 open 依次试候选，verify 通过的第一个就是结果（verify 为 null 时不另行确认）。later 为真的端口排到最后试（可为 null）。
     * 一个都不行时：有端口拒了我们就抛那个 UNAUTHORIZED（明确拒绝优先），否则抛最后一个错。
     */
    public <T> T connect(Opener<T> open, Verifier<T> verify, java.util.function.IntPredicate later)
            throws AdbConnectionException, InterruptedException {
        Set<Integer> tried = new HashSet<>();
        List<Integer> deferredPorts = new java.util.ArrayList<>();
        List<Source> deferredSources = new java.util.ArrayList<>();
        Attempts<T> a = new Attempts<>(open, verify);
        Source[] order = {Source.PROPERTY, Source.CACHE, Source.MDNS, Source.MANUAL};
        for (Source source : order) {
            List<Integer> ports;
            try {
                ports = ports(source).ports();
            } catch (InterruptedException e) {
                throw e;
            } catch (RuntimeException e) {
                // 读不到的来源（属性被拦、mDNS 起不来）当作没有，不算失败
                ports = Collections.emptyList();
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

    /** 一次遍历的试连和记账。 */
    private final class Attempts<T> {
        final Opener<T> open;
        final Verifier<T> verify;
        AdbConnectionException last;
        AdbConnectionException rejected;

        Attempts(Opener<T> open, Verifier<T> verify) {
            this.open = open;
            this.verify = verify;
        }

        /** 试一个候选：成功返回结果；这个端口不行返回 null（记下原因）；要整体停下时抛出。 */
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

    private Ports ports(Source source) {
        switch (source) {
            case PROPERTY: return () -> one(property.get());
            case CACHE: return () -> one(cache.load());
            case MDNS: return () -> finder.findPorts(AdbServiceFinder.CONNECT, mdnsTimeoutMs);
            default: return () -> one(manual.get());
        }
    }

    private static List<Integer> one(Integer port) {
        return port == null ? Collections.emptyList() : Collections.singletonList(port);
    }
}
