package com.local.mirror.receiver;

import android.content.Context;
import android.graphics.Point;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.provider.Settings;
import android.view.Display;
import android.view.WindowManager;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;

/** 本机信息：设备名、IP、屏幕、可用硬件解码器。 */
final class DeviceInfo {
    private DeviceInfo() {}

    static String deviceName(Context ctx) {
        String n = null;
        try {
            n = Settings.Global.getString(ctx.getContentResolver(), "device_name");
        } catch (Exception ignored) {
        }
        if (n == null || n.trim().isEmpty()) {
            n = Build.MANUFACTURER + " " + Build.MODEL;
        }
        return "镜投-" + n.trim();
    }

    /** 本机 IPv4 地址（优先 wlan/eth），可能有多个；没有时返回空列表。 */
    static ArrayList<String> ipv4Addresses() {
        ArrayList<String> preferred = new ArrayList<String>();
        ArrayList<String> others = new ArrayList<String>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String name = ni.getName();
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
