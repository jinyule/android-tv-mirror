package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.net.InetAddress;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 今晚复检 REVIEW-tonight-engine M1（配对部分）：mDNS 解析的每一段等待（等上一次没回调的解析、等这一次的回调）都不超过整次
 * 寻找的截止时间，不各自按固定的 1.5 / 3 秒重新计时。系统 mDNS 换成假的：发现马上报一条，解析一直不回调。
 */
@RunWith(RobolectricTestRunner.class)
public class NsdAdbServiceFinderTest {
    /** 假的系统 mDNS：发现时马上报 {@code found} 里的服务；解析按 {@code resolveTo} 回调，为 null 时一直不回调。 */
    private static final class FakeNsd implements NsdAdbServiceFinder.Nsd {
        List<NsdServiceInfo> found = Collections.singletonList(info("adb-x-pairing"));
        Integer resolveTo;
        final AtomicInteger resolves = new AtomicInteger();

        @Override
        public void discoverServices(String type, NsdManager.DiscoveryListener l) {
            for (NsdServiceInfo i : found) l.onServiceFound(i);
        }

        @Override
        public void stopServiceDiscovery(NsdManager.DiscoveryListener l) {
        }

        @Override
        @SuppressWarnings("deprecation")
        public void resolveService(NsdServiceInfo info, NsdManager.ResolveListener l) {
            resolves.incrementAndGet();
            if (resolveTo == null) return;
            NsdServiceInfo r = info(info.getServiceName());
            r.setHost(InetAddress.getLoopbackAddress());
            r.setPort(resolveTo);
            l.onServiceResolved(r);
        }

        @Override
        public boolean stopServiceResolution(NsdManager.ResolveListener l) {
            return android.os.Build.VERSION.SDK_INT >= 34;
        }
    }

    private static NsdServiceInfo info(String name) {
        NsdServiceInfo i = new NsdServiceInfo();
        i.setServiceName(name);
        i.setServiceType(AdbServiceFinder.PAIRING);
        return i;
    }

    @Test
    @Config(sdk = 36)
    public void resolveWaitIsBoundedByTheSearchDeadline() throws Exception {
        FakeNsd nsd = new FakeNsd();
        NsdAdbServiceFinder f = new NsdAdbServiceFinder(nsd);
        long t = System.nanoTime();
        List<Integer> ports = f.findPorts(AdbServiceFinder.PAIRING, 300);
        long ms = (System.nanoTime() - t) / 1_000_000;
        assertTrue(ports.isEmpty());
        assertEquals(1, nsd.resolves.get());
        // 修之前这一次解析固定等 1.5 秒
        assertTrue("找 300 ms 用了 " + ms + " ms", ms < 1_000);
    }

    /** API 31–33：停不掉超时的解析，下一次先等它回调——这段等待也按截止时间算（修之前固定 3 秒 + 解析 3 秒）。 */
    @Test
    @Config(sdk = 33)
    public void legacyPendingResolveWaitIsBounded() throws Exception {
        FakeNsd nsd = new FakeNsd();
        NsdAdbServiceFinder f = new NsdAdbServiceFinder(nsd);
        long t = System.nanoTime();
        assertTrue(f.findPorts(AdbServiceFinder.PAIRING, 300).isEmpty());
        assertTrue(f.findPorts(AdbServiceFinder.PAIRING, 300).isEmpty());
        long ms = (System.nanoTime() - t) / 1_000_000;
        assertTrue("两次各找 300 ms 用了 " + ms + " ms", ms < 2_500);
    }

    @Test
    @Config(sdk = 36)
    public void resolvedLocalServiceGivesItsPort() throws Exception {
        FakeNsd nsd = new FakeNsd();
        nsd.resolveTo = 37971;
        NsdAdbServiceFinder f = new NsdAdbServiceFinder(nsd);
        assertEquals(Collections.singletonList(37971), f.findPorts(AdbServiceFinder.PAIRING, 2_000));
    }
}
