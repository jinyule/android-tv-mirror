package com.jinyule.mirror.sender;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import com.jinyule.mirror.proto.Discovery;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Predicate;

/**
 * UDP 发现（A21）：广播（255.255.255.255 + 子网广播）+ 向历史里每台电视单播一次（跨网段时广播收不到，A19），
 * 目标端口一律是 {@link Protocol#DISCOVERY_PORT}。第 0 和第 500 毫秒各发一轮，收包窗口共 timeoutMs。
 * 结果按应答来源 host 去重。阻塞调用，请在后台线程执行。
 */
final class DeviceDiscovery {
    private static final String TAG = "镜投.发现";
    static final long SECOND_ROUND_MS = 500;

    @FunctionalInterface
    interface SocketBinder {
        void bind(Network network, DatagramSocket socket) throws IOException;
    }

    static final class Found {
        /** 显示名（已去「镜投-」前缀，A33；取不到时用地址）。 */
        final String name;
        final String host;
        /** 电视的 TCP 端口（应答里的 port）。 */
        final int port;
        /** P6 电视标识（可选），老电视为 null。 */
        final String tvId;
        /** 能显示配对二维码的版本（应答里的 pairQr；没带 / 老电视为 0；DESIGN-qr-pairing §7.1）。 */
        final int pairQr;

        Found(String name, String host, int port, String tvId) {
            this(name, host, port, tvId, 0);
        }

        Found(String name, String host, int port, String tvId, int pairQr) {
            Target t = Target.of(name, host, port);
            this.name = t.name;
            this.host = host;
            this.port = port;
            this.tvId = tvId;
            this.pairQr = pairQr;
        }
    }

    /** 当前是否有可用网络（没有时 A21 不搜，显示「没有连接网络」）。 */
    static boolean hasNetwork(Context ctx) {
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        return cm != null && cm.getActiveNetwork() != null;
    }

    /**
     * @param unicastHosts 历史里的电视地址。IP 字面量直接单播；主机名放到单独的线程解析（检视 m5：解析可能卡住几秒，
     *                     不能拖住广播和收包窗口），窗口内解析出来就补发，应答按「解析结果 → 原主机名」记回历史里的 host
     */
    static List<Found> discover(Context ctx, int timeoutMs, List<String> unicastHosts) {
        return discover(ctx, timeoutMs, unicastHosts, f -> false);
    }

    /** @param enough 听到这一台就够了，不等收包窗口走完（桌面图标只找一台，day4-shortcut） */
    static List<Found> discover(Context ctx, int timeoutMs, List<String> unicastHosts, Predicate<Found> enough) {
        try (DatagramSocket socket = new DatagramSocket()) {
            return discover(ctx, timeoutMs, unicastHosts, socket, Network::bindSocket, enough);
        } catch (SocketException | RuntimeException e) {
            Log.w(TAG, "发现失败", e);
            return new ArrayList<>();
        }
    }

    static List<Found> discover(Context ctx, int timeoutMs, List<String> unicastHosts,
                                DatagramSocket ds, SocketBinder binder) {
        return discover(ctx, timeoutMs, unicastHosts, ds, binder, f -> false);
    }

    /**
     * 只问这几个地址，各发一个包，不广播、不重发；都答了就不等了（第 69 节的自动更新）。
     * 发包都报错（没网、没有权限）返回 null：等于没问。主机名解析不出来的不算，那是没人答。
     */
    static List<Found> ask(Context ctx, int timeoutMs, List<String> hosts) {
        try (DatagramSocket socket = new DatagramSocket()) {
            return ask(ctx, timeoutMs, hosts, socket, Network::bindSocket);
        } catch (SocketException | RuntimeException e) {
            Log.w(TAG, "单独问失败", e);
            return null;
        }
    }

    static List<Found> ask(Context ctx, int timeoutMs, List<String> hosts, DatagramSocket ds, SocketBinder binder) {
        Set<String> left = new HashSet<>(hosts);
        boolean[] sent = new boolean[2];
        List<Found> found = discover(ctx, timeoutMs, hosts, ds, binder, f -> {
            left.remove(f.host);
            return left.isEmpty();
        }, false, sent);
        return sent[1] && !sent[0] ? null : found;
    }

    static List<Found> discover(Context ctx, int timeoutMs, List<String> unicastHosts,
                                DatagramSocket ds, SocketBinder binder, Predicate<Found> enough) {
        return discover(ctx, timeoutMs, unicastHosts, ds, binder, enough, true, new boolean[2]);
    }

    /**
     * @param wide true = 连广播一起，发两轮；false = 只发给 unicastHosts，一轮
     * @param sent 有包发出去了，第 0 个改成 true；有包发的时候报错，第 1 个改成 true
     */
    private static List<Found> discover(Context ctx, int timeoutMs, List<String> unicastHosts,
                                DatagramSocket ds, SocketBinder binder, Predicate<Found> enough, boolean wide, boolean[] sent) {
        Map<String, Found> result = new LinkedHashMap<>();
        long start = System.currentTimeMillis();
        long deadline = start + timeoutMs;
        // 解析出来的地址 → 历史里写的主机名
        Map<String, String> hostNames = new ConcurrentHashMap<>();
        Queue<InetAddress> resolved = new ConcurrentLinkedQueue<>();
        try {
            ds.setBroadcast(true);
            byte[] req = Discovery.buildRequest();
            ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
            Network wifi = findWifi(cm);
            if (wifi != null) {
                try {
                    binder.bind(wifi, ds);
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "发现套接字无法绑定 Wi-Fi，使用默认路由", e);
                }
            }
            List<InetAddress> targets = wide ? broadcastTargets(cm, wifi) : new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (String h : unicastHosts) {
                if (AddressParser.isIpv4Literal(h)) {
                    try {
                        InetAddress a = InetAddress.getByName(h); // 字面量，不查 DNS
                        if (!targets.contains(a)) targets.add(a);
                    } catch (Exception e) {
                        Log.w(TAG, "历史地址 " + h + " 无效，跳过: " + e);
                    }
                } else if (!names.contains(h)) {
                    names.add(h);
                }
            }
            if (!names.isEmpty()) {
                Thread t = new Thread(() -> {
                    for (String h : names) {
                        if (System.currentTimeMillis() >= deadline) break;
                        try {
                            InetAddress a = InetAddress.getByName(h);
                            hostNames.putIfAbsent(a.getHostAddress(), h);
                            resolved.add(a);
                        } catch (Exception e) {
                            Log.w(TAG, "解析历史地址 " + h + " 失败，跳过: " + e);
                        }
                    }
                }, "镜投-发现解析");
                t.setDaemon(true);
                t.start();
            }
            sendRound(ds, req, targets, sent);
            boolean secondSent = !wide;
            byte[] buf = new byte[1500];
            while (true) {
                // 窗口内新解析出来的主机名：立即补发（第二轮也会带上）
                InetAddress late;
                List<InetAddress> fresh = new ArrayList<>();
                while ((late = resolved.poll()) != null) {
                    if (!targets.contains(late)) {
                        targets.add(late);
                        fresh.add(late);
                    }
                }
                if (!fresh.isEmpty()) sendRound(ds, req, fresh, sent);
                long now = System.currentTimeMillis();
                if (!secondSent && now - start >= SECOND_ROUND_MS) {
                    // UDP 可能丢包，第 500 毫秒再发一轮
                    sendRound(ds, req, targets, sent);
                    secondSent = true;
                }
                long until = secondSent ? deadline : Math.min(deadline, start + SECOND_ROUND_MS);
                long left = until - now;
                if (left <= 0) {
                    if (secondSent) break;
                    continue;
                }
                // 还有主机名在解析时每 100 毫秒看一次有没有解析出来的
                if (!names.isEmpty()) left = Math.min(left, 100);
                ds.setSoTimeout((int) Math.max(1, left));
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    ds.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                KeyValues kv = Discovery.parseResponse(p.getData(), p.getOffset(), p.getLength());
                if (kv == null) continue;
                String ip = p.getAddress().getHostAddress();
                // 应答来源是历史里某个主机名解析出来的地址 → 按历史里的写法记，首页才能和历史条目对上（A19）
                String host = hostNames.getOrDefault(ip, ip);
                int port = kv.getInt("port", Protocol.DEFAULT_PORT);
                String tvId = ProtocolFields.tvId(kv);
                // 单独问时要看是从哪个地址答的：同一台电视从两个地址答（网线和 Wi-Fi 都连着），两份都留
                String key = tvId == null || !wide ? Target.key(host, port) : tvId;
                Found f = new Found(kv.get("name", null), host, port, tvId, ProtocolFields.pairQrVersion(kv));
                result.putIfAbsent(key, f);
                if (enough.test(f)) break;
            }
        } catch (Exception e) {
            Log.w(TAG, "发现失败", e);
        }
        return new ArrayList<>(result.values());
    }

    private static void sendRound(DatagramSocket ds, byte[] req, List<InetAddress> targets, boolean[] sent) {
        for (InetAddress target : targets) {
            try {
                ds.send(new DatagramPacket(req, req.length, target, Protocol.DISCOVERY_PORT));
                sent[0] = true;
            } catch (Exception e) {
                sent[1] = true;
                Log.w(TAG, "发现请求发到 " + target + " 失败: " + e);
            }
        }
    }

    /** 找电视走的是哪张网：有 Wi-Fi 就是它。没有网、只剩蜂窝数据为 null：没答说明不了什么。 */
    static Network current(Context ctx) {
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        Network wifi = findWifi(cm);
        if (wifi != null || cm == null) return wifi;
        Network active = cm.getActiveNetwork();
        NetworkCapabilities caps = active == null ? null : cm.getNetworkCapabilities(active);
        boolean cellular = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
        return cellular ? null : active;
    }

    /** Wi-Fi 那张网（不是 VPN）；没有为 null。{@link TvPresence} 连端口也用它。 */
    @SuppressWarnings("deprecation") // 每轮发现只取一次网络快照，无需持续监听。
    static Network findWifi(ConnectivityManager cm) {
        if (cm == null) return null;
        try {
            Network active = cm.getActiveNetwork();
            if (isWifi(cm, active)) return active;
            for (Network network : cm.getAllNetworks()) {
                if (isWifi(cm, network)) return network;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "查询 Wi-Fi 网络失败，使用默认路由", e);
        }
        return null;
    }

    private static boolean isWifi(ConnectivityManager cm, Network network) {
        NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
        // VPN 也可能报告底层的 Wi-Fi 传输类型。
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    /** 255.255.255.255 加上 Wi-Fi 的子网广播地址，没有 Wi-Fi 时用默认网络。 */
    private static List<InetAddress> broadcastTargets(ConnectivityManager cm, Network wifi) {
        List<InetAddress> out = new ArrayList<>();
        try {
            out.add(InetAddress.getByName("255.255.255.255"));
            if (cm == null) return out;
            Network n = wifi != null ? wifi : cm.getActiveNetwork();
            LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
            if (lp != null) {
                for (LinkAddress la : lp.getLinkAddresses()) {
                    if (!(la.getAddress() instanceof Inet4Address)) continue;
                    byte[] a = la.getAddress().getAddress();
                    int prefix = la.getPrefixLength();
                    int ip = ((a[0] & 0xFF) << 24) | ((a[1] & 0xFF) << 16) | ((a[2] & 0xFF) << 8) | (a[3] & 0xFF);
                    int mask = prefix == 0 ? 0 : -1 << (32 - prefix);
                    int bc = ip | ~mask;
                    out.add(InetAddress.getByAddress(new byte[] {
                            (byte) (bc >>> 24), (byte) (bc >>> 16), (byte) (bc >>> 8), (byte) bc}));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "计算广播地址失败: " + e);
        }
        return out;
    }
}
