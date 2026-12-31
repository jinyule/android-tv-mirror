package com.jinyule.mirror.sender.adb;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.TransportInfo;
import android.net.wifi.WifiInfo;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/** 无线调试开关与网络标识。实时检查助手和授权，助手优先，都不可用则转引导。 */
public final class WirelessDebugSwitch {
    private static final String TAG = "镜投.无线调试";
    public static final String ADB_WIFI_ENABLED = "adb_wifi_enabled";
    private static final String PREFS = "adb_wireless_auto_on";
    private static final String KEY_BLOCKED = "blocked_networks";
    /** 读不到 BSSID 时系统给的占位值（没有定位权限时就是它）。 */
    static final String REDACTED_BSSID = "02:00:00:00:00:00";

    public interface HelperWriter {
        boolean ready();

        /** 经助手执行 {@code settings put global <key> <value>}；成功返回 true。阻塞。 */
        boolean putGlobal(String key, String value) throws Exception;
    }

    @SuppressLint("StaticFieldLeak") // 只存 Application Context
    private static volatile WirelessDebugSwitch instance;
    private static volatile HelperWriter helperWriter;

    private final Context app;
    private final WirelessDebugAutoOn autoOn;

    private WirelessDebugSwitch(Context context) {
        app = AdbPairingEnv.application(context);
        SharedPreferences p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        autoOn = new WirelessDebugAutoOn(new WirelessDebugAutoOn.Io() {
            @Override public Boolean read() { return WirelessDebugSwitch.read(app); }

            @Override public boolean write(WirelessDebugAutoOn.Writer via) throws Exception {
                return writeOn(app, via);
            }
        }, SystemClock::elapsedRealtime, Thread::sleep, new WirelessDebugAutoOn.Store() {
            @Override public String load() { return p.getString(KEY_BLOCKED, ""); }
            @Override public void save(String value) { p.edit().putString(KEY_BLOCKED, value).apply(); }
        });
    }

    public static WirelessDebugSwitch get(Context context) {
        WirelessDebugSwitch s = instance;
        if (s != null) return s;
        synchronized (WirelessDebugSwitch.class) {
            if (instance == null) instance = new WirelessDebugSwitch(context);
            return instance;
        }
    }

    public static void setHelperWriter(HelperWriter w) { helperWriter = w; }
    public WirelessDebugAutoOn policy() { return autoOn; }

    /** 仅后台调用。wants 代表自动准备开关，usable 表示设备支持无线调试。 */
    public WirelessDebugAutoOn.Outcome request(boolean wants, boolean usable) throws InterruptedException {
        WirelessDebugAutoOn.Writer via = writer();
        boolean wifi = onWifi(app);
        String net = currentKey();
        WirelessDebugAutoOn.Outcome o = autoOn.request(wants, via, usable, wifi, net);
        AdbLog.i(TAG, "自动打开无线调试：经 " + via + "，Wi‑Fi " + (wifi ? "连着" : "没连") + "，结果 " + o
                + (o == WirelessDebugAutoOn.Outcome.REFUSED && autoOn.refusal() != null ? "（" + autoOn.refusal() + "）" : ""));
        return o;
    }

    public WirelessDebugAutoOn.Writer writer() {
        HelperWriter h = helperWriter;
        return WirelessDebugAutoOn.Writer.pick(h != null && h.ready(), hasPermission(app));
    }

    public boolean notAllowedHere() { return autoOn.isBlocked(currentKey()); }
    public void onNetworkChanged() { autoOn.reset(); }
    public void onSawOn() { autoOn.sawOn(currentKey()); }

    // —— 系统读写 ——

    /** {@code adb_wifi_enabled}；读不到（被拦、键不存在）返回 null。 */
    public static Boolean read(Context context) {
        try {
            return Settings.Global.getInt(context.getContentResolver(), ADB_WIFI_ENABLED) != 0;
        } catch (Settings.SettingNotFoundException | RuntimeException e) {
            return null;
        }
    }

    public static boolean hasPermission(Context context) {
        return context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean writeOn(Context context, WirelessDebugAutoOn.Writer via) throws Exception {
        return switch (via) {
            case HELPER -> {
                HelperWriter h = helperWriter;
                if (h == null || !h.ready()) yield hasPermission(context) && putDirect(context);
                yield h.putGlobal(ADB_WIFI_ENABLED, "1");
            }
            case APP -> putDirect(context);
            case NONE -> false;
        };
    }

    private static boolean putDirect(Context context) {
        if (!hasPermission(context)) return false;
        return Settings.Global.putInt(context.getContentResolver(), ADB_WIFI_ENABLED, 1);
    }

    public static boolean onWifi(Context context) { return wifiNetwork(context) != null; }

    private static Network wifiNetwork(Context context) {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        if (cm == null) return null;
        try {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return n;
            }
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "读网络失败", e);
        }
        return null;
    }

    /** 只读。优先 BSSID，其次网关与前缀；两者均无则返回 null。 */
    public static String networkKey(Context context) {
        String[] k = networkKeys(context);
        return k == null ? null : k[0];
    }

    private static String[] networkKeys(Context context) {
        Network n = wifiNetwork(context);
        if (n == null) return null;
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        String bssid = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            TransportInfo ti = c == null ? null : c.getTransportInfo();
            if (ti instanceof WifiInfo info) bssid = info.getBSSID();
        }
        List<InetAddress> gateways = new ArrayList<>();
        List<Addr> addrs = new ArrayList<>();
        LinkProperties lp = cm.getLinkProperties(n);
        if (lp != null) {
            for (RouteInfo r : lp.getRoutes()) {
                if (r.isDefaultRoute() && r.getGateway() != null) gateways.add(r.getGateway());
            }
            for (LinkAddress a : lp.getLinkAddresses()) addrs.add(new Addr(a.getAddress(), a.getPrefixLength()));
        }
        return keys(bssid, gateways, addrs);
    }

    /** 仅此处迁移网络。旧链路本地网关可能冲突，由首个匹配的网络认领。 */
    private String currentKey() {
        String[] k = networkKeys(app);
        if (k == null) return null;
        if (k[1] != null && autoOn.adopt(k[0], k[1])) {
            AdbLog.i(TAG, "网关指纹换了规则：这个网络的旧记录已改记到新标识上");
        }
        return k[0];
    }

    static final class Addr {
        final InetAddress ip;
        final int prefix;

        Addr(InetAddress ip, int prefix) {
            this.ip = ip;
            this.prefix = prefix;
        }
    }

    /** 返回新指纹和不同的旧指纹，缺失值为 null。 */
    static String[] keys(String bssid, List<InetAddress> defaultGateways, List<Addr> addrs) {
        if (usableBssid(bssid)) return new String[] {key(bssid, null, -1), null};
        String[] gw = gatewayKeys(defaultGateways, addrs);
        if (gw[1] != null && gw[1].equals(gw[0])) gw[1] = null;
        return gw[0] == null && gw[1] == null ? null : gw;
    }

    /** 新规则优先 IPv4，其次非链路本地 IPv6，取同族前缀。旧规则沿用第一条网关和第一个接口前缀。 */
    static String[] gatewayKeys(List<InetAddress> defaultGateways, List<Addr> addrs) {
        String legacy = null;
        InetAddress v4 = null;
        InetAddress v6 = null;
        if (defaultGateways != null) {
            for (InetAddress g : defaultGateways) {
                if (g == null || g.isAnyLocalAddress()) continue;
                if (legacy == null) {
                    int p = addrs == null || addrs.isEmpty() ? -1 : addrs.get(0).prefix;
                    legacy = key(null, g.getHostAddress(), p);
                }
                if (g instanceof Inet4Address) {
                    if (v4 == null) v4 = g;
                } else if (v6 == null && usableV6(g)) {
                    v6 = g;
                }
            }
        }
        InetAddress gateway = v4 == null ? v6 : v4;
        String now = gateway == null ? null : key(null, gateway.getHostAddress(), prefixOf(addrs, v4 != null));
        return new String[] {now, legacy};
    }

    private static boolean usableV6(InetAddress a) {
        return !a.isLinkLocalAddress() && !a.isLoopbackAddress() && !a.isMulticastAddress();
    }

    private static int prefixOf(List<Addr> addrs, boolean v4) {
        if (addrs == null) return -1;
        for (Addr a : addrs) {
            if (a == null || a.ip == null) continue;
            if (v4 ? a.ip instanceof Inet4Address : (a.ip instanceof Inet6Address && usableV6(a.ip))) return a.prefix;
        }
        return -1;
    }

    private static boolean usableBssid(String bssid) {
        return bssid != null && !bssid.isEmpty() && !REDACTED_BSSID.equals(bssid);
    }

    static String key(String bssid, String gateway, int prefix) {
        if (usableBssid(bssid)) {
            return "bssid:" + bssid.toLowerCase(java.util.Locale.ROOT).replace(",", "");
        }
        if (gateway != null && !gateway.isEmpty()) return "gw:" + gateway.replace(",", "") + "/" + prefix;
        return null;
    }
}
