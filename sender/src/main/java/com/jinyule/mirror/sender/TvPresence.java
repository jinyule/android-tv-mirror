package com.jinyule.mirror.sender;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * 电视在不在，搜索之外的两条根据（BEHAVIOR-SPEC 第 65 节）：刚扫了它的码、刚投上过它；以及搜索没听到时，端口还连得上。
 * 有的路由器挡搜索用的 UDP，只看应答会把开着的电视说成「没找到」。
 */
final class TvPresence {
    /** 连端口最多等这么久。 */
    static final int KNOCK_MS = 800;

    interface Knocker {
        boolean connects(String host, int port, int timeoutMs);
    }

    /** 测试接缝：单测换成假的，不碰真网络。 */
    static Knocker knocker = TvPresence::connects;

    private TvPresence() {
    }

    /** 连上马上关，一个字节都不发：电视当成一次没说话的连接，不弹提示、不影响正在投的。 */
    static boolean connects(String host, int port, int timeoutMs) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * 记着的电视里，这一轮没应答、但端口还连得上的。会阻塞（最多 {@link #KNOCK_MS} 多一点），在后台线程调。
     * 那个地址上已经有别的电视应答的不连：地址换了主人。
     */
    static List<DeviceDiscovery.Found> stillOpen(List<DeviceHistory.Entry> known, List<DeviceDiscovery.Found> answered) {
        List<DeviceHistory.Entry> quiet = new ArrayList<>();
        for (DeviceHistory.Entry e : known) {
            boolean skip = false;
            for (DeviceDiscovery.Found f : answered) {
                skip |= e.tvId != null && e.tvId.equals(f.tvId) || e.host.equalsIgnoreCase(f.host);
            }
            for (DeviceHistory.Entry q : quiet) skip |= TvDelete.same(q, e.host, e.port, null);
            if (!skip) quiet.add(e);
        }
        boolean[] open = new boolean[quiet.size()];
        List<Thread> threads = new ArrayList<>();
        final Knocker k = knocker;
        for (int i = 0; i < open.length; i++) {
            final int at = i;
            Thread t = new Thread(() -> {
                boolean ok = k.connects(quiet.get(at).host, quiet.get(at).port, KNOCK_MS);
                synchronized (open) {
                    open[at] = ok;
                }
            }, "镜投-看端口");
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
        // 主机名解析不受连接超时管，到点就不等了
        long deadline = System.nanoTime() + (KNOCK_MS + 100) * 1_000_000L;
        try {
            for (Thread t : threads) t.join(Math.max(1, (deadline - System.nanoTime()) / 1_000_000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        List<DeviceDiscovery.Found> out = new ArrayList<>();
        synchronized (open) {
            for (int i = 0; i < open.length; i++) if (open[i]) out.add(found(quiet.get(i).target(), quiet.get(i).tvId));
        }
        return out;
    }

    static DeviceDiscovery.Found found(Target t, String tvId) {
        return new DeviceDiscovery.Found(t.nameIsAddress() ? null : t.name, t.host, t.port, tvId);
    }

    /** {@code found} 加上另外确认过在的（已经在里面的不重复）。 */
    static List<DeviceDiscovery.Found> with(List<DeviceDiscovery.Found> found, List<ScanAdded.Entry> confirmed) {
        List<DeviceDiscovery.Found> out = new ArrayList<>(found);
        for (ScanAdded.Entry c : confirmed) {
            boolean has = false;
            for (DeviceDiscovery.Found f : out) {
                has |= c.tvId != null && f.tvId != null ? c.tvId.equals(f.tvId)
                        : c.target.key().equals(Target.key(f.host, f.port));
            }
            if (!has) out.add(found(c.target, c.tvId));
        }
        return out;
    }
}
