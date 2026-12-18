package com.local.mirror.sender;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;

import com.local.mirror.proto.Discovery;
import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Protocol;
import com.local.mirror.proto.ProtocolFields;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * UDP 发现（A21）：广播（255.255.255.255 + 子网广播）+ 向历史里每台电视单播一次（跨网段时广播收不到，A19），
 * 目标端口一律是 {@link Protocol#DISCOVERY_PORT}。第 0 和第 500 毫秒各发一轮，收包窗口共 timeoutMs。
 * 结果按应答来源 host 去重。阻塞调用，请在后台线程执行。
 */
final class DeviceDiscovery {
    private static final String TAG = "镜投.发现";
    static final long SECOND_ROUND_MS = 500;

    static final class Found {
        /** 显示名（已去「镜投-」前缀，A33；取不到时用地址）。 */
        final String name;
        final String host;
        /** 电视的 TCP 端口（应答里的 port）。 */
        final int port;
        /** P6 电视标识（可选），老电视为 null。 */
        final String tvId;

        Found(String name, String host, int port, String tvId) {
            Target t = Target.of(name, host, port);
            this.name = t.name;
            this.host = host;
            this.port = port;
            this.tvId = tvId;
        }
    }

    /** 当前是否有可用网络（没有时 A21 不搜，显示「没有连接网络」）。 */
    static boolean hasNetwork(Context ctx) {
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        return cm != null && cm.getActiveNetwork() != null;
    }

    /** @param unicastHosts 历史里的电视地址（可以是主机名，解析在本线程做、受总窗口限制，失败就跳过） */
    static List<Found> discover(Context ctx, int timeoutMs, List<String> unicastHosts) {
        Map<String, Found> result = new LinkedHashMap<>();
        long start = System.currentTimeMillis();
        long deadline = start + timeoutMs;
        try (DatagramSocket ds = new DatagramSocket()) {
            ds.setBroadcast(true);
            byte[] req = Discovery.buildRequest();
            List<InetAddress> targets = broadcastTargets(ctx);
            for (String h : unicastHosts) {
                if (System.currentTimeMillis() >= deadline - 200) break;
                try {
                    InetAddress a = InetAddress.getByName(h);
                    if (!targets.contains(a)) targets.add(a);
                } catch (Exception e) {
                    Log.w(TAG, "解析历史地址 " + h + " 失败，跳过: " + e);
                }
            }
            sendRound(ds, req, targets);
            boolean secondSent = false;
            byte[] buf = new byte[1500];
            while (true) {
                long now = System.currentTimeMillis();
                if (!secondSent && now - start >= SECOND_ROUND_MS) {
                    // UDP 可能丢包，第 500 毫秒再发一轮
                    sendRound(ds, req, targets);
                    secondSent = true;
                }
                long until = secondSent ? deadline : Math.min(deadline, start + SECOND_ROUND_MS);
                long left = until - now;
                if (left <= 0) {
                    if (secondSent) break;
                    continue;
                }
                ds.setSoTimeout((int) Math.max(1, left));
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    ds.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                KeyValues kv = Discovery.parseResponse(p.getData(), p.getOffset(), p.getLength());
                if (kv == null) continue;
                String host = p.getAddress().getHostAddress();
                int port = kv.getInt("port", Protocol.DEFAULT_PORT);
                if (!result.containsKey(host)) {
                    result.put(host, new Found(kv.get("name", null), host, port, ProtocolFields.tvId(kv)));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "发现失败", e);
        }
        return new ArrayList<>(result.values());
    }

    private static void sendRound(DatagramSocket ds, byte[] req, List<InetAddress> targets) {
        for (InetAddress target : targets) {
            try {
                ds.send(new DatagramPacket(req, req.length, target, Protocol.DISCOVERY_PORT));
            } catch (Exception e) {
                Log.w(TAG, "发现请求发到 " + target + " 失败: " + e);
            }
        }
    }

    /** 255.255.255.255 加上当前网络的子网广播地址。 */
    private static List<InetAddress> broadcastTargets(Context ctx) {
        List<InetAddress> out = new ArrayList<>();
        try {
            out.add(InetAddress.getByName("255.255.255.255"));
            ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
            Network n = cm.getActiveNetwork();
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
