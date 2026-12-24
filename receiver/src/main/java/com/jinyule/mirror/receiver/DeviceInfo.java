package com.jinyule.mirror.receiver;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Point;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.provider.Settings;
import android.view.Display;
import android.view.WindowManager;

import com.jinyule.mirror.proto.ProtocolFields;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** 本机信息：设备名、IP、屏幕、可用硬件解码器。 */
final class DeviceInfo {
    private DeviceInfo() {}

    /**
     * 电视名（A33：不再加「镜投-」前缀）：用户在电视设置里起的名字（{@link TvOwnName}）、系统设置里的设备名、厂商 + 型号，
     * 前面的没有才用后面的（第 66 节）。等待页、搜索应答、连接应答都从这里取，每次现取。
     */
    static String deviceName(Context ctx) {
        String n = null;
        try {
            n = Settings.Global.getString(ctx.getContentResolver(), "device_name");
        } catch (Exception ignored) {
        }
        return displayName(TvOwnName.get(), n, Build.MANUFACTURER, Build.MODEL);
    }

    /** 电视名最多这么多个字，多的截掉。 */
    static final int MAX_TV_NAME_CHARS = 24;
    /** 创维 / 酷开第一次开机时系统自己填的设备名，后面是随机数。 */
    private static final Pattern AUTO_NAME = Pattern.compile("Living Room 1_[0-9]{0,4}");

    /** 纯逻辑（便于单测）：前两个依次看是不是用户起的，都不是就用厂商 + 型号。 */
    static String displayName(String ownName, String deviceName, String manufacturer, String model) {
        String fallback = (manufacturer + " " + model).trim();
        for (String raw : new String[] {ownName, deviceName}) {
            String n = TakeoverPolicy.cleanName(raw, "", MAX_TV_NAME_CHARS, "");
            if (!n.isEmpty() && !isDefaultName(n, fallback, model)) return n;
        }
        return fallback;
    }

    /** 没起过名：系统自动填的、占位的、就是型号。「客厅电视」照样算名字，电视的设置页上写的也是它。 */
    private static boolean isDefaultName(String n, String fallback, String model) {
        return AUTO_NAME.matcher(n).matches() || "未命名".equals(n) || "Untitled".equalsIgnoreCase(n)
                || n.equalsIgnoreCase(fallback) || n.equalsIgnoreCase(model);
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

    /** 本机的 IPv4 地址从哪里来：每项 {网卡名, 地址}。正式代码只用 {@link #SYSTEM_NICS}，单测换成固定的列表。 */
    interface NicSource {
        void list(List<String[]> out) throws Exception;
    }

    /** 问系统：开着的、不是回环的网卡上的 IPv4 地址。 */
    static final NicSource SYSTEM_NICS = new NicSource() {
        @Override
        public void list(List<String[]> out) throws Exception {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    out.add(new String[] {ni.getName(), a.getHostAddress()});
                }
            }
        }
    };

    static volatile NicSource nicSource = SYSTEM_NICS;

    /** 同上；nics 不为 null 时把这些地址所在的网卡名（wlan0 / eth0 …）加进去，和取地址用同一次枚举。 */
    static ArrayList<String> ipv4Addresses(Collection<String> nics) {
        ArrayList<String[]> found = new ArrayList<String[]>();
        try {
            nicSource.list(found);
        } catch (Exception ignored) {
            // 中途出错：已经问到的照用
        }
        ArrayList<String> preferred = new ArrayList<String>();
        ArrayList<String> others = new ArrayList<String>();
        for (String[] f : found) {
            if (nics != null) nics.add(f[0]);
            if (f[0].startsWith("wlan") || f[0].startsWith("eth")) preferred.add(f[1]);
            else others.add(f[1]);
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

    /** 一个硬件解码器都没认出来时报的。 */
    static final String DEFAULT_DECODERS = "avc";

    /**
     * 返回 "avc,hevc" 这样的硬件解码器列表（排除 OMX.google 软件解码器）。
     * 系统媒体服务死锁时一直不返回，只能由 {@link MediaCheck} 在它自己的线程上调。
     */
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
        if (!avc && !hevc) return DEFAULT_DECODERS;
        if (avc && hevc) return "avc,hevc";
        return avc ? "avc" : "hevc";
    }
}
