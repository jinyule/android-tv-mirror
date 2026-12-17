package com.local.mirror.sender;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.util.Log;

import com.local.mirror.proto.Discovery;
import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Protocol;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** UDP 广播发现（只在同网段有效；跨网段请手动输入 IP）。阻塞调用，请在后台线程执行。 */
final class DeviceDiscovery {
    private static final String TAG = "镜投.发现";

    static final class Found {
        final String name;
        final String host;
        final int port;

        Found(String name, String host, int port) {
            this.name = name;
            this.host = host;
            this.port = port;
        }
    }

    static List<Found> discover(Context ctx, int timeoutMs) {
        List<Found> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        try (DatagramSocket ds = new DatagramSocket()) {
            ds.setBroadcast(true);
            byte[] req = Discovery.buildRequest();
            for (InetAddress target : broadcastTargets(ctx)) {
                try {
                    ds.send(new DatagramPacket(req, req.length, target, Protocol.DISCOVERY_PORT));
                } catch (Exception e) {
                    Log.w(TAG, "广播到 " + target + " 失败: " + e);
                }
            }
            long deadline = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[1500];
            while (true) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                ds.setSoTimeout((int) left);
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    ds.receive(p);
                } catch (SocketTimeoutException e) {
                    break;
                }
                KeyValues kv = Discovery.parseResponse(p.getData(), p.getOffset(), p.getLength());
                if (kv == null) continue;
                String host = p.getAddress().getHostAddress();
                int port = kv.getInt("port", Protocol.DEFAULT_PORT);
                if (seen.add(host + ":" + port)) {
                    result.add(new Found(kv.get("name", host), host, port));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "发现失败", e);
        }
        return result;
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
