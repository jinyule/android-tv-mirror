/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/shell/adb/NsdAdbServiceFinder.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：协程 Channel/Mutex 改成 BlockingQueue + 同步锁的阻塞实现；解析串行化（NsdPortResolver）并进同一个类；其余规则不变（只认本机网卡地址、查到第一个后再等 400 毫秒收齐）。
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

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.SystemClock;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** mDNS 只认本机网卡地址，找到第一个端口后再等 SETTLE_MS 收齐同时发布的记录。 */
public final class NsdAdbServiceFinder implements AdbServiceFinder {
    private static final String TAG = "镜投.adb发现";
    private static final long SETTLE_MS = 400;
    private static final long RESOLVE_MS = 1_500;
    /** API 31–33 不能取消解析，超时后须等上一次回调，避免 FAILURE_ALREADY_ACTIVE。 */
    private static final long RESOLVE_MS_LEGACY = 3_000;
    private static final long WAIT_PREVIOUS_MS = 3_000;
    private static final NsdServiceInfo STOP = new NsdServiceInfo();

    interface Nsd {
        void discoverServices(String type, NsdManager.DiscoveryListener l);
        void stopServiceDiscovery(NsdManager.DiscoveryListener l);
        void resolveService(NsdServiceInfo info, NsdManager.ResolveListener l);
        boolean stopServiceResolution(NsdManager.ResolveListener l);
    }

    private final Nsd nsd;
    private final java.util.concurrent.locks.ReentrantLock resolveLock = new java.util.concurrent.locks.ReentrantLock();
    /** 旧系统上超时没回调的那次解析（受 resolveLock 保护）。 */
    private CountDownLatch pendingResolve;

    public NsdAdbServiceFinder(Context context) {
        this(system(context.getApplicationContext().getSystemService(NsdManager.class)));
    }

    NsdAdbServiceFinder(Nsd nsd) {
        this.nsd = nsd;
    }

    private static Nsd system(NsdManager m) {
        return new Nsd() {
            @Override public void discoverServices(String type, NsdManager.DiscoveryListener l) {
                m.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l);
            }

            @Override public void stopServiceDiscovery(NsdManager.DiscoveryListener l) {
                m.stopServiceDiscovery(l);
            }

            @Override
            @SuppressWarnings("deprecation") // resolveService 在 API 34 起有新接口；minSdk 29 仍用旧的
            public void resolveService(NsdServiceInfo info, NsdManager.ResolveListener l) {
                m.resolveService(info, l);
            }

            @Override public boolean stopServiceResolution(NsdManager.ResolveListener l) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false;
                m.stopServiceResolution(l);
                return true;
            }
        };
    }

    @Override public List<Integer> findPorts(String serviceType, long timeoutMs) throws InterruptedException {
        return find(serviceType, timeoutMs, null, null);
    }

    @Override public List<Integer> findByName(String serviceType, String name, long timeoutMs, OtherListener others)
            throws InterruptedException {
        if (name == null || name.isEmpty()) return Collections.emptyList();
        return find(serviceType, timeoutMs, name, others);
    }

    /** QR 优先解析同名服务。陌生服务只在本机地址解析成功后报告一次。 */
    private List<Integer> find(String serviceType, long timeoutMs, String wanted, OtherListener others)
            throws InterruptedException {
        java.util.concurrent.PriorityBlockingQueue<Found> services = new java.util.concurrent.PriorityBlockingQueue<>();
        AtomicInteger order = new AtomicInteger();
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override public void onServiceFound(NsdServiceInfo info) {
                boolean mine = wanted == null || AdbQrPayload.matches(info.getServiceName(), wanted);
                if (!mine && others == null) return;
                services.add(new Found(info, mine, order.incrementAndGet()));
            }

            @Override public void onServiceLost(NsdServiceInfo info) {}
            @Override public void onDiscoveryStarted(String type) {}
            @Override public void onDiscoveryStopped(String type) {}
            @Override public void onStartDiscoveryFailed(String type, int errorCode) {
                AdbLog.w(TAG, "mDNS 发现启动失败 " + type + " 错误 " + errorCode);
                services.add(new Found(STOP, true, -1));
            }

            @Override public void onStopDiscoveryFailed(String type, int errorCode) {}
        };
        nsd.discoverServices(serviceType, listener);
        LinkedHashSet<Integer> ports = new LinkedHashSet<>();
        java.util.Set<String> reported = new java.util.HashSet<>();
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        long settleUntil = Long.MAX_VALUE;
        try {
            while (true) {
                long now = SystemClock.elapsedRealtime();
                long until = Math.min(deadline, settleUntil);
                if (now >= until) break;
                Found f = services.poll(until - now, TimeUnit.MILLISECONDS);
                if (f == null || f.info == STOP) break;
                NsdServiceInfo info = f.info;
                if (!f.mine) {
                    // 陌生服务：只为了报告；是本机的才报，每个名字一次（服务名不是秘密）
                    String n = info.getServiceName();
                    if (n != null && reported.add(n) && resolve(info, deadline) != null) {
                        try {
                            others.onOther(n);
                        } catch (RuntimeException e) {
                            AdbLog.w(TAG, "报告陌生配对服务出错", e);
                        }
                    }
                    continue;
                }
                Integer port = resolve(info, deadline);
                if (port != null) {
                    ports.add(port);
                    if (settleUntil == Long.MAX_VALUE) settleUntil = SystemClock.elapsedRealtime() + SETTLE_MS;
                }
            }
        } finally {
            try {
                nsd.stopServiceDiscovery(listener);
            } catch (RuntimeException ignored) {
                // 发现没起来时停不了，忽略
            }
        }
        return new ArrayList<>(ports);
    }

    private static final class Found implements Comparable<Found> {
        final NsdServiceInfo info;
        final boolean mine;
        final int seq;

        Found(NsdServiceInfo info, boolean mine, int seq) {
            this.info = info;
            this.mine = mine;
            this.seq = seq;
        }

        @Override public int compareTo(Found o) {
            if (mine != o.mine) return mine ? -1 : 1;
            return Integer.compare(seq, o.seq);
        }
    }

    /** 锁、上一条未完成的解析和本次解析共用绝对截止时间。 */
    private Integer resolve(NsdServiceInfo info, long deadline) throws InterruptedException {
        if (!resolveLock.tryLock(left(deadline), TimeUnit.MILLISECONDS)) return null;
        try {
            boolean canStop = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE;
            if (pendingResolve != null) {
                long wait = Math.min(WAIT_PREVIOUS_MS, left(deadline));
                if (!pendingResolve.await(wait, TimeUnit.MILLISECONDS)) {
                    if (left(deadline) <= 0) return null; // 时间到了，上一次的留着给下一次等
                    AdbLog.w(TAG, "上一次 mDNS 解析还没回调，照样解析这一条（可能报 ALREADY_ACTIVE）");
                }
                pendingResolve = null;
            }
            if (left(deadline) <= 0) return null;
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Integer> result = new AtomicReference<>();
            NsdManager.ResolveListener listener = new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo i, int errorCode) {
                    if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) AdbLog.w(TAG, "mDNS 解析：上一次还没结束（ALREADY_ACTIVE）");
                    done.countDown();
                }

                @Override
                @SuppressWarnings("deprecation") // getHost 在 API 34 起有新接口；minSdk 29 仍用旧的
                public void onServiceResolved(NsdServiceInfo i) {
                    if (isLocal(i.getHost())) result.set(i.getPort());
                    done.countDown();
                }
            };
            try {
                nsd.resolveService(info, listener);
            } catch (RuntimeException e) {
                AdbLog.w(TAG, "解析 mDNS 服务失败", e);
                return null;
            }
            long wait = Math.min(canStop ? RESOLVE_MS : RESOLVE_MS_LEGACY, left(deadline));
            if (!done.await(wait, TimeUnit.MILLISECONDS)) {
                boolean stopped = false;
                if (canStop) {
                    try {
                        stopped = nsd.stopServiceResolution(listener);
                    } catch (RuntimeException ignored) {
                    }
                }
                if (!stopped) pendingResolve = done;
            }
            return result.get();
        } finally {
            resolveLock.unlock();
        }
    }

    private static long left(long deadline) { return Math.max(0, deadline - SystemClock.elapsedRealtime()); }

    static boolean isLocal(InetAddress host) {
        if (host == null) return false;
        if (host.isLoopbackAddress()) return true;
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            if (nics == null) return false;
            for (NetworkInterface nic : Collections.list(nics)) {
                for (InetAddress a : Collections.list(nic.getInetAddresses())) {
                    if (a.equals(host)) return true;
                }
            }
        } catch (Exception ignored) {
            // 读不到网卡当作不是本机
        }
        return false;
    }
}
