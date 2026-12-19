package com.local.mirror.sender.adb;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.TransportInfo;
import android.net.wifi.WifiInfo;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import java.net.InetAddress;

/**
 * 无线调试开关的安卓那边（IMPL-SPEC §12.10.13 #24）：读写 {@code Settings.Global.adb_wifi_enabled}、
 * 当前网络的标识（记「这个 Wi‑Fi 没被允许」用）、以及一份进程内的 {@link WirelessDebugAutoOn}。
 *
 * <p>写的路径（协调者 12-19）：助手在运行就经助手写（{@link HelperWriter}，由 ENG-A 的引擎接上）；
 * 助手不在、镜投自己持有 WRITE_SECURE_SETTINGS 就直接写；都没有走引导（V50）。授权每次实时查，不缓存。
 */
public final class WirelessDebugSwitch {
    private static final String TAG = "镜投.无线调试";
    /** Settings.Global.ADB_WIFI_ENABLED 是隐藏常量，值就是这个。 */
    public static final String ADB_WIFI_ENABLED = "adb_wifi_enabled";
    private static final String PREFS = "adb_wireless_auto_on";
    private static final String KEY_BLOCKED = "blocked_networks";
    /** 读不到 BSSID 时系统给的占位值（没有定位权限时就是它）。 */
    static final String REDACTED_BSSID = "02:00:00:00:00:00";

    /** 经助手写设置（ENG-A 的引擎实现；助手没在运行返回 false）。 */
    public interface HelperWriter {
        /** 助手此刻在不在（就绪、Binder 通）。 */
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
        app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        SharedPreferences p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        autoOn = new WirelessDebugAutoOn(new WirelessDebugAutoOn.Io() {
            @Override
            public Boolean read() {
                return WirelessDebugSwitch.read(app);
            }

            @Override
            public boolean write(WirelessDebugAutoOn.Writer via) throws Exception {
                return writeOn(app, via);
            }
        }, SystemClock::elapsedRealtime, Thread::sleep, new WirelessDebugAutoOn.Store() {
            @Override
            public String load() {
                return p.getString(KEY_BLOCKED, "");
            }

            @Override
            public void save(String value) {
                p.edit().putString(KEY_BLOCKED, value).apply();
            }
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

    /** ENG-A 的引擎在助手就绪 / 停止时接上或拿掉（null）。 */
    public static void setHelperWriter(HelperWriter w) {
        helperWriter = w;
    }

    public WirelessDebugAutoOn policy() {
        return autoOn;
    }

    /**
     * 需要启动助手、无线调试关着时调（后台线程）：判定 → 该写就写 → 等 3 秒看结果。
     *
     * @param wants 「重启后自动准备」开着（ENG-A / UI-B 的设置）
     * @param usable 这台手机有无线调试（选路的 {@code !noWd}）
     */
    public WirelessDebugAutoOn.Outcome request(boolean wants, boolean usable) throws InterruptedException {
        WirelessDebugAutoOn.Writer via = writer();
        boolean wifi = onWifi(app);
        String net = networkKey(app);
        WirelessDebugAutoOn.Outcome o = autoOn.request(wants, via, usable, wifi, net);
        AdbLog.i(TAG, "自动打开无线调试：经 " + via + "，Wi‑Fi " + (wifi ? "连着" : "没连") + "，结果 " + o
                + (o == WirelessDebugAutoOn.Outcome.REFUSED && autoOn.refusal() != null ? "（" + autoOn.refusal() + "）" : ""));
        return o;
    }

    /** 此刻用哪条路写（实时查授权，不缓存）。 */
    public WirelessDebugAutoOn.Writer writer() {
        HelperWriter h = helperWriter;
        return WirelessDebugAutoOn.Writer.pick(h != null && h.ready(), hasPermission(app));
    }

    /** 当前网络是不是被记成「没被允许」（选路的 {@code notAllowed}）。 */
    public boolean notAllowedHere() {
        return autoOn.isBlocked(networkKey(app));
    }

    /** 网络变了：限频从头算。 */
    public void onNetworkChanged() {
        autoOn.reset();
    }

    /** 看到无线调试开着（用户亲手打开、或系统自己开了）：这个网络不再记成没被允许。 */
    public void onSawOn() {
        autoOn.sawOn(networkKey(app));
    }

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
        switch (via) {
            case HELPER: {
                HelperWriter h = helperWriter;
                if (h == null || !h.ready()) {
                    // 助手刚好没了：镜投自己有授权就自己写
                    if (hasPermission(context)) return putDirect(context);
                    return false;
                }
                return h.putGlobal(ADB_WIFI_ENABLED, "1");
            }
            case APP:
                return putDirect(context);
            case NONE:
            default:
                return false;
        }
    }

    private static boolean putDirect(Context context) {
        if (!hasPermission(context)) return false;
        return Settings.Global.putInt(context.getContentResolver(), ADB_WIFI_ENABLED, 1);
    }

    /** 当前默认网络是 Wi‑Fi（不要求能上网）。 */
    public static boolean onWifi(Context context) {
        Network n = wifiNetwork(context);
        return n != null;
    }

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

    /**
     * 当前 Wi‑Fi 的标识：能读到 BSSID 就用它（系统的「始终允许」名单也是按 BSSID 记的）；
     * 镜投没有定位权限时 BSSID 是占位值，退到「网关地址 + 网段」（同一个家里的路由器一般不变）。都读不到为 null。
     */
    public static String networkKey(Context context) {
        Network n = wifiNetwork(context);
        if (n == null) return null;
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        String bssid = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            TransportInfo ti = c == null ? null : c.getTransportInfo();
            if (ti instanceof WifiInfo) bssid = ((WifiInfo) ti).getBSSID();
        }
        String gw = null;
        int prefix = -1;
        LinkProperties lp = cm.getLinkProperties(n);
        if (lp != null) {
            for (RouteInfo r : lp.getRoutes()) {
                InetAddress g = r.getGateway();
                if (r.isDefaultRoute() && g != null && !g.isAnyLocalAddress()) {
                    gw = g.getHostAddress();
                    break;
                }
            }
            if (!lp.getLinkAddresses().isEmpty()) prefix = lp.getLinkAddresses().get(0).getPrefixLength();
        }
        return key(bssid, gw, prefix);
    }

    /** 纯函数（单测）：BSSID 优先，读不到退网关指纹。 */
    static String key(String bssid, String gateway, int prefix) {
        if (bssid != null && !bssid.isEmpty() && !REDACTED_BSSID.equals(bssid)) {
            return "bssid:" + bssid.toLowerCase(java.util.Locale.ROOT).replace(",", "");
        }
        if (gateway != null && !gateway.isEmpty()) return "gw:" + gateway.replace(",", "") + "/" + prefix;
        return null;
    }
}
