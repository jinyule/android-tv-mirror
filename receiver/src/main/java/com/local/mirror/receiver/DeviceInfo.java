package com.local.mirror.receiver;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Point;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.provider.Settings;
import android.view.Display;
import android.view.WindowManager;

import com.local.mirror.proto.ProtocolFields;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.UUID;

/** 本机信息：设备名、IP、屏幕、可用硬件解码器。 */
final class DeviceInfo {
    private DeviceInfo() {}

    /** 电视名（A33：不再加「镜投-」前缀）：系统设置里的设备名，取不到时用厂商 + 型号。 */
    static String deviceName(Context ctx) {
        String n = null;
        try {
            n = Settings.Global.getString(ctx.getContentResolver(), "device_name");
        } catch (Exception ignored) {
        }
        return displayName(n, Build.MANUFACTURER + " " + Build.MODEL);
    }

    /** 纯逻辑（便于单测）：设备名为空时退回厂商 + 型号，去首尾空白。 */
    static String displayName(String deviceName, String fallback) {
        String n = deviceName;
        if (n == null || n.trim().isEmpty()) n = fallback;
        return n == null ? "" : n.trim();
    }

    private static final String PREFS = "tv_identity";
    private static final String KEY_TV_ID = "tvId";

    /**
     * P6：电视首次启动生成的持久 UUID（存在 SharedPreferences，清数据 / 重装才变）。
     * 手机据此在电视换 IP 后仍认得是同一台（A19 / A21 / A33）。
     */
    static synchronized String tvId(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String id = sp.getString(KEY_TV_ID, null);
        if (ProtocolFields.isValidTvId(id)) return id;
        id = UUID.randomUUID().toString();
        sp.edit().putString(KEY_TV_ID, id).apply();
        return id;
    }

    /** 本机 IPv4 地址（优先 wlan/eth），可能有多个；没有时返回空列表。 */
    static ArrayList<String> ipv4Addresses() {
        return ipv4Addresses(null);
    }

    /** 同上；nics 不为 null 时把这些地址所在的网卡名（wlan0 / eth0 …）加进去，和取地址用同一次枚举。 */
    static ArrayList<String> ipv4Addresses(Collection<String> nics) {
        ArrayList<String> preferred = new ArrayList<String>();
        ArrayList<String> others = new ArrayList<String>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String name = ni.getName();
                    if (nics != null) nics.add(name);
                    if (name.startsWith("wlan") || name.startsWith("eth")) preferred.add(a.getHostAddress());
                    else others.add(a.getHostAddress());
                }
            }
        } catch (Exception ignored) {
        }
        preferred.addAll(others);
        return preferred;
    }

    static String screen(Context ctx) {
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        Display d = wm.getDefaultDisplay();
        Point p = new Point();
        d.getRealSize(p);
        int w = Math.max(p.x, p.y);
        int h = Math.min(p.x, p.y);
        return w + "x" + h;
    }

    /** 返回 "avc,hevc" 这样的硬件解码器列表（排除 OMX.google 软件解码器）。 */
    static String decoders() {
        boolean avc = false;
        boolean hevc = false;
        try {
            int n = MediaCodecList.getCodecCount();
            for (int i = 0; i < n; i++) {
                MediaCodecInfo info = MediaCodecList.getCodecInfoAt(i);
                if (info.isEncoder()) continue;
                String name = info.getName();
                if (name.startsWith("OMX.google.") || name.startsWith("c2.android.")) continue;
                for (String t : info.getSupportedTypes()) {
                    if ("video/avc".equalsIgnoreCase(t)) avc = true;
                    if ("video/hevc".equalsIgnoreCase(t)) hevc = true;
                }
            }
        } catch (Exception ignored) {
        }
        if (!avc && !hevc) return "avc";
        if (avc && hevc) return "avc,hevc";
        return avc ? "avc" : "hevc";
    }
}
