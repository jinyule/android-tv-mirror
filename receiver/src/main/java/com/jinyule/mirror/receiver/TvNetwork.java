package com.jinyule.mirror.receiver;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;

import java.util.Collection;

/**
 * 电视连的是哪个网络（等待页左下角，第 43 轮）：网线 / Wi‑Fi 名字。
 *
 * <p>Wi‑Fi 名字从 {@link NetworkInfo#getExtraInfo()} 取，只要清单里已有的 ACCESS_NETWORK_STATE；4.4 / 5.0 上就是带引号的名字。
 * 新系统要定位权限才给名字，这里不申请，读不到就只写「Wi‑Fi」。
 *
 * <p><b>网络名不进日志、不进异常文字</b>：这个类不打日志，{@link #toString} 只写种类。
 */
final class TvNetwork {
    /** 电视有没有连上网络：拿到了 IPv4 地址才算（没有地址就没法扫码，也没法投）。 */
    final boolean connected;
    /** 还没有地址，但系统明确说正在向路由器要地址（{@link NetworkInfo.DetailedState#OBTAINING_IPADDR}）。 */
    final boolean obtaining;
    final boolean wired;
    final boolean wifi;
    /** Wi‑Fi 名字；没连 Wi‑Fi 或读不到时为空串。 */
    final String ssid;

    TvNetwork(boolean connected, boolean wired, boolean wifi, String ssid) {
        this(connected, false, wired, wifi, ssid);
    }

    private TvNetwork(boolean connected, boolean obtaining, boolean wired, boolean wifi, String ssid) {
        this.connected = connected;
        this.obtaining = obtaining;
        this.wired = wired;
        this.wifi = wifi;
        this.ssid = wifi && ssid != null ? ssid : "";
    }

    static final TvNetwork NONE = new TvNetwork(false, false, false, "");

    /** 正在拿地址：在哪种网络上拿。 */
    static TvNetwork obtaining(boolean wired, boolean wifi, String ssid) {
        return new TvNetwork(false, true, wired, wifi, ssid);
    }

    /**
     * 现在连的网络。有地址时以地址所在的网卡为准（和页面上写的 IP 对得上：网线、Wi‑Fi 同时连着就都算），
     * 网卡名认不出时看系统说的当前网络；wlan 网卡还要系统也说 Wi‑Fi 连着才算 Wi‑Fi（电视自己开着热点时也有这种网卡）。
     * 没有地址时，只有系统明确说正在拿地址才算 {@link #obtaining}，其余都当没连。
     *
     * @param nics 有 IPv4 地址的网卡名（{@link DeviceInfo#ipv4Addresses(Collection)}）
     */
    static TvNetwork current(Context ctx, Collection<String> nics) {
        ConnectivityManager cm = null;
        try {
            cm = (ConnectivityManager) ctx.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        } catch (RuntimeException ignored) {
            // 取不到就只按网卡名判断
        }
        NetworkInfo active = active(cm);
        NetworkInfo wifiInfo = info(cm, active, ConnectivityManager.TYPE_WIFI);
        if (nics.isEmpty()) {
            boolean wifi = obtainingIp(wifiInfo);
            boolean wired = obtainingIp(info(cm, active, ConnectivityManager.TYPE_ETHERNET));
            return wifi || wired ? obtaining(wired, wifi, wifi ? cleanSsid(wifiInfo.getExtraInfo()) : "") : NONE;
        }
        boolean wifiUp = wifiInfo != null && wifiInfo.isConnected();
        boolean wired = false;
        boolean wifi = false;
        for (String nic : nics) {
            wired |= nic.startsWith("eth");
            wifi |= nic.startsWith("wlan") && wifiUp;
        }
        if (!wired && !wifi && active != null && active.isConnected()) {
            wired = active.getType() == ConnectivityManager.TYPE_ETHERNET;
            wifi = active.getType() == ConnectivityManager.TYPE_WIFI;
        }
        return new TvNetwork(true, wired, wifi, wifi ? cleanSsid(wifiInfo.getExtraInfo()) : "");
    }

    private static boolean obtainingIp(NetworkInfo n) {
        return n != null && n.getDetailedState() == NetworkInfo.DetailedState.OBTAINING_IPADDR;
    }

    /**
     * 系统给的原始名字 → 能显示的名字：去掉两头的引号；空的、{@code <unknown ssid>}、{@code 0x}（没连上时的占位）、
     * 没带引号的（系统约定：不是 UTF-8 的名字给十六进制、不带引号）都当读不到，返回空串。
     */
    static String cleanSsid(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() < 3 || s.charAt(0) != '"' || s.charAt(s.length() - 1) != '"') return "";
        s = s.substring(1, s.length() - 1);
        if (s.equalsIgnoreCase("<unknown ssid>")) return "";
        // 换行等控制字符会把单行版面弄乱
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            b.append(Character.isISOControl(ch) ? ' ' : ch);
        }
        return b.toString().trim();
    }

    /** 显示用的模板，Wi‑Fi 名字是 {@code {phone}}（只截名字，{@link TvViews#fitName}）；没连网络时返回 null。 */
    String template() {
        if (!connected && !obtaining) return null;
        if (wired && wifi) return ssid.isEmpty() ? TvText.TV_NET_WIRED_WIFI : TvText.TV_NET_WIRED_WIFI_NAMED;
        if (wired) return TvText.TV_NET_WIRED;
        if (wifi) return ssid.isEmpty() ? TvText.TV_NET_WIFI_UNKNOWN : TvText.TV_NET_WIFI_NAMED;
        return TvText.TV_NET_OTHER;
    }

    @Override
    public String toString() {
        return "TvNetwork(connected=" + connected + ", obtaining=" + obtaining + ", wired=" + wired + ", wifi=" + wifi + ")";
    }

    private static NetworkInfo active(ConnectivityManager cm) {
        try {
            return cm == null ? null : cm.getActiveNetworkInfo();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 某一种网络的状态。网线和 Wi‑Fi 同时连着时，系统的当前网络是网线，Wi‑Fi 要单独问；正在拿地址的还不是当前网络，也要单独问。 */
    @SuppressWarnings("deprecation")
    private static NetworkInfo info(ConnectivityManager cm, NetworkInfo active, int type) {
        if (active != null && active.getType() == type) return active;
        try {
            return cm == null ? null : cm.getNetworkInfo(type);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
