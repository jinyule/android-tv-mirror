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
        String net = currentKey();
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
        return autoOn.isBlocked(currentKey());
    }

    /** 网络变了：限频从头算。 */
    public void onNetworkChanged() {
        autoOn.reset();
    }

    /** 看到无线调试开着（用户亲手打开、或系统自己开了）：这个网络不再记成没被允许。 */
    public void onSawOn() {
        autoOn.sawOn(currentKey());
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
     * 网关指纹的规则见 {@link #gatewayKeys}；只读不迁移，记录的迁移在 {@link #currentKey()} 里做。
     */
    public static String networkKey(Context context) {
        String[] k = networkKeys(context);
        return k == null ? null : k[0];
    }

    /** {@code [新规则的标识, 旧规则的标识或 null]}；没连 Wi‑Fi 为 null。 */
    private static String[] networkKeys(Context context) {
        Network n = wifiNetwork(context);
        if (n == null) return null;
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        String bssid = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            TransportInfo ti = c == null ? null : c.getTransportInfo();
            if (ti instanceof WifiInfo) bssid = ((WifiInfo) ti).getBSSID();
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

    /**
     * 此刻的网络标识，并把这个网络按旧规则记下的「没被允许」改记到新标识上（迁移只在这里做，见 {@link #keys}）。
     */
    private String currentKey() {
        String[] k = networkKeys(app);
        if (k == null) return null;
        if (k[1] != null && autoOn.adopt(k[0], k[1])) {
            AdbLog.i(TAG, "网关指纹换了规则：这个网络的旧记录已改记到新标识上");
        }
        return k[0];
    }

    /** 一个接口地址（{@code LinkAddress} 的纯数据版，单测用）。 */
    static final class Addr {
        final InetAddress ip;
        final int prefix;

        Addr(InetAddress ip, int prefix) {
            this.ip = ip;
            this.prefix = prefix;
        }
    }

    /**
     * 纯函数（单测）：{@code [新标识, 旧标识]}。读得到 BSSID 时两者相同，旧标识给 null；读不到时按网关指纹
     * （{@link #gatewayKeys}）。
     *
     * <p><b>迁移规则</b>（P1 走查 #29）：旧规则在这台手机、这个网络上算出来的标识，就是旧版本当时记下的那一条。
     * 所以只要「新标识没记过、旧标识记过」，就说明旧版本在这个网络上记过「没被允许」——把那条改记到新标识上
     * （{@link WirelessDebugAutoOn#adopt}），不当成换了网络。旧记录里的 {@code fe80::} 网关本来就会在不同的家之间撞上，
     * 迁移时第一个对得上的网络认领它，之后按新标识记，不再撞；没对上的旧记录照旧排队，满 16 条时最早的先被挤掉。
     */
    static String[] keys(String bssid, List<InetAddress> defaultGateways, List<Addr> addrs) {
        if (usableBssid(bssid)) return new String[] {key(bssid, null, -1), null};
        String[] gw = gatewayKeys(defaultGateways, addrs);
        String now = gw[0];
        String legacy = gw[1];
        if (legacy != null && legacy.equals(now)) legacy = null;
        return now == null && legacy == null ? null : new String[] {now, legacy};
    }

    /**
     * 网关指纹（纯函数，单测）：{@code [新规则, 旧规则]}，各自读不到为 null。
     * <ul>
     *   <li>新规则：优先 IPv4 默认网关，网段取第一个 IPv4 地址的前缀长度；没有 IPv4 网关才看 IPv6，
     *       跳过 {@code fe80::/10} 链路本地网关（{@code fe80::1} 是很多路由器的通用默认值，不同的家会撞上），
     *       网段取第一个非链路本地的 IPv6 地址。格式不变：{@code gw:<网关>/<前缀长度>}，所以第一条默认路由本来就是
     *       IPv4、第一个地址也是 IPv4 的手机，新旧标识完全一样。</li>
     *   <li>旧规则（P1，只用来迁移）：第一条带网关的默认路由，不分地址族；前缀取第一个接口地址的。</li>
     * </ul>
     */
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
        String now = null;
        if (v4 != null) {
            now = key(null, v4.getHostAddress(), prefixOf(addrs, true));
        } else if (v6 != null) {
            now = key(null, v6.getHostAddress(), prefixOf(addrs, false));
        }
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

    /** 纯函数（单测）：BSSID 优先，读不到退网关指纹。 */
    static String key(String bssid, String gateway, int prefix) {
        if (usableBssid(bssid)) {
            return "bssid:" + bssid.toLowerCase(java.util.Locale.ROOT).replace(",", "");
        }
        if (gateway != null && !gateway.isEmpty()) return "gw:" + gateway.replace(",", "") + "/" + prefix;
        return null;
    }
}
