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
package com.local.mirror.sender.adb;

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
 * <p>每个候选都告诉调用方它是从哪来的（{@link Source}）：只有系统属性是 adbd 自己写的，其余几种只能证明「这是本机的一个
 * 端口」，不能证明对面是 adbd（集成检视 A1，由调用方另行确认对端）。
 *
 * <p>集成检视 A2：同一端口 TLS 失败不再隔 300 毫秒立刻重握一次——每次握手失败都由调用方马上记进退避，下一次握手等退避过了
 * 再说；对方在 TLS 里<b>明确</b>拒绝了证书（{@link AdbConnectionException#definite}）时不再试别的候选；调用方的闸门拦下
 * （{@link AdbConnectionException.Reason#ABORTED}）时也立刻停。含糊的拒绝（TLS 后直接断开）可能是别的服务占了旧端口，
 * 记下后接着试其余候选；只有试遍都连不上、且有端口这样拒了我们，才报 UNAUTHORIZED（要重新配对）。
 */
public final class AdbConnectPort {
    public static final String LOCALHOST = "127.0.0.1";

    /** 候选端口的来源。只有 {@link #PROPERTY} 可信（系统属性只有 adbd / init 能写）。 */
    public enum Source { PROPERTY, CACHE, MDNS, MANUAL }

    /** 上次连上的无线调试端口（App 私有存储）。 */
    public interface PortCache {
        Integer load();

        void save(int port);
    }

    public interface Opener<T> {
        T open(String host, int port, Source source) throws AdbConnectionException, InterruptedException;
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

    AdbConnectPort(Supplier<Integer> property, AdbServiceFinder finder, PortCache cache, Supplier<Integer> manual,
            long mdnsTimeoutMs) {
        this.property = property;
        this.finder = finder;
        this.cache = cache;
        this.manual = manual;
        this.mdnsTimeoutMs = mdnsTimeoutMs;
    }

    /** 用 open 依次试候选，返回第一个连上的结果；一个都连不上时抛有端口拒了我们的 UNAUTHORIZED，否则抛最后一个错。 */
    public <T> T connect(Opener<T> open) throws AdbConnectionException, InterruptedException {
        Set<Integer> tried = new HashSet<>();
        AdbConnectionException last = null;
        AdbConnectionException rejected = null;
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
                try {
                    T result = open.open(LOCALHOST, port, source);
                    cache.save(port);
                    return result;
                } catch (AdbConnectionException e) {
                    // 地址策略失败不是这个端口暂时不可用：不能换端口继续，更不能稍后自动重试。闸门拦下也立刻停。
                    if (e.reason == AdbConnectionException.Reason.NOT_LOCAL
                            || e.reason == AdbConnectionException.Reason.ABORTED) throw e;
                    if (e.reason == AdbConnectionException.Reason.UNAUTHORIZED) {
                        if (e.definite) throw e;
                        rejected = e;
                    }
                    last = e;
                }
            }
        }
        if (rejected != null) throw rejected;
        if (last != null) throw last;
        throw new AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "no wireless debugging port found");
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
