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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 找本机无线调试的连接端口并连上。按顺序试，哪个连上就停：上次连上的端口、系统属性（读得到才用）、mDNS 查到的每一个、
 * 用户填的端口。只靠 mDNS 不行：adbd 只在打开无线调试时登记一次服务，mDNS 守护进程重启后登记就没了；
 * mDNS 也可能同时查到已经失效的旧端口，所以查到几个试几个。缓存的端口失效时被拒得很快，所以排第一。
 *
 * <p>TLS 上被拒（UNAUTHORIZED、TLS_FAILED）不一定是钥匙不对：有的系统让另一个服务先接住同一端口的第一次 TLS 握手，
 * 对谁的证书都拒，紧接着再连才落到 adbd。所以同一端口隔 {@link #tlsRetryDelayMs} 再试一次，还不行就接着试其余候选；
 * 只有试遍都连不上、且有端口这样拒了我们，才报 UNAUTHORIZED（要重新配对）。
 */
public final class AdbConnectPort {
    public static final String LOCALHOST = "127.0.0.1";

    /** 上次连上的无线调试端口（App 私有存储）。 */
    public interface PortCache {
        Integer load();

        void save(int port);
    }

    public interface Opener<T> {
        T open(String host, int port) throws AdbConnectionException;
    }

    private interface Source {
        List<Integer> ports() throws InterruptedException;
    }

    private final Supplier<Integer> property;
    private final AdbServiceFinder finder;
    private final PortCache cache;
    private final Supplier<Integer> manual;
    private final long mdnsTimeoutMs;
    private final long tlsRetryDelayMs;

    public AdbConnectPort(Supplier<Integer> property, AdbServiceFinder finder, PortCache cache, Supplier<Integer> manual) {
        this(property, finder, cache, manual, 3_000, 300);
    }

    AdbConnectPort(Supplier<Integer> property, AdbServiceFinder finder, PortCache cache, Supplier<Integer> manual,
            long mdnsTimeoutMs, long tlsRetryDelayMs) {
        this.property = property;
        this.finder = finder;
        this.cache = cache;
        this.manual = manual;
        this.mdnsTimeoutMs = mdnsTimeoutMs;
        this.tlsRetryDelayMs = tlsRetryDelayMs;
    }

    /** 用 open 依次试候选，返回第一个连上的结果；一个都连不上时抛有端口拒了我们的 UNAUTHORIZED，否则抛最后一个错。 */
    public <T> T connect(Opener<T> open) throws AdbConnectionException, InterruptedException {
        Set<Integer> tried = new HashSet<>();
        AdbConnectionException last = null;
        AdbConnectionException rejected = null;
        List<Source> sources = new ArrayList<>();
        // 检视 m2：系统属性在前。无线调试开关一次端口就变，缓存的旧端口可能已经被别的服务（甚至配对端口）占了
        sources.add(() -> one(property.get()));
        sources.add(() -> one(cache.load()));
        sources.add(() -> finder.findPorts(AdbServiceFinder.CONNECT, mdnsTimeoutMs));
        sources.add(() -> one(manual.get()));
        for (Source source : sources) {
            List<Integer> ports;
            try {
                ports = source.ports();
            } catch (InterruptedException e) {
                throw e;
            } catch (RuntimeException e) {
                // 读不到的来源（属性被拦、mDNS 起不来）当作没有，不算失败
                ports = Collections.emptyList();
            }
            for (Integer port : ports) {
                if (port == null || port < 1 || port > 65535 || !tried.add(port)) continue;
                boolean retried = false;
                while (true) {
                    try {
                        T result = open.open(LOCALHOST, port);
                        cache.save(port);
                        return result;
                    } catch (AdbConnectionException e) {
                        // 地址策略失败不是这个端口暂时不可用：不能换端口继续，更不能稍后自动重试。
                        if (e.reason == AdbConnectionException.Reason.NOT_LOCAL) throw e;
                        // 检视 M6：被拒的握手正是 adbd 崩溃（R1b）的触发点，UNAUTHORIZED 不在同一端口立刻再握一次；
                        // 只对 TLS_FAILED（握手本身没成，可能是别的服务接住了）隔一会儿再试一次
                        boolean tls = e.reason == AdbConnectionException.Reason.TLS_FAILED;
                        if (tls && !retried) {
                            retried = true;
                            Thread.sleep(tlsRetryDelayMs);
                            continue;
                        }
                        if (e.reason == AdbConnectionException.Reason.UNAUTHORIZED) rejected = e;
                        last = e;
                        break;
                    }
                }
            }
        }
        if (rejected != null) throw rejected;
        if (last != null) throw last;
        throw new AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "no wireless debugging port found");
    }

    private static List<Integer> one(Integer port) {
        return port == null ? Collections.emptyList() : Collections.singletonList(port);
    }
}
