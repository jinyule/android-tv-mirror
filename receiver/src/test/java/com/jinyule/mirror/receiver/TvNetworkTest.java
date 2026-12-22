package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowNetworkInfo;

import java.util.Collections;

/** 等待页左下角「电视连的网络」（第 43 轮）：网线 / Wi‑Fi 名字 / 读不到名字；名字不出现在 toString 里。4.4 / 5.0 各一遍。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21})
public class TvNetworkTest {
    private static final String NAME = "示例路由器";

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private static NetworkInfo info(int type, boolean up, String extra) {
        NetworkInfo n = ShadowNetworkInfo.newInstance(
                up ? NetworkInfo.DetailedState.CONNECTED : NetworkInfo.DetailedState.DISCONNECTED, type, 0, true, up);
        if (extra != null) Shadows.shadowOf(n).setExtraInfo(extra);
        return n;
    }

    private static void active(NetworkInfo n) {
        ConnectivityManager cm = (ConnectivityManager) ctx().getSystemService(Context.CONNECTIVITY_SERVICE);
        Shadows.shadowOf(cm).setActiveNetworkInfo(n);
    }

    private static ConnectivityManager cm() {
        return (ConnectivityManager) ctx().getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    /** 有地址，网卡名认不出：只能看系统说的当前网络。 */
    private static TvNetwork now() {
        return TvNetwork.current(ctx(), Collections.singletonList("net0"));
    }

    private static TvNetwork noAddress() {
        return TvNetwork.current(ctx(), Collections.<String>emptyList());
    }

    private static NetworkInfo state(NetworkInfo.DetailedState d, int type) {
        NetworkInfo n = ShadowNetworkInfo.newInstance(d, type, 0, true, d == NetworkInfo.DetailedState.CONNECTED
                ? NetworkInfo.State.CONNECTED : NetworkInfo.State.CONNECTING);
        Shadows.shadowOf(n).setExtraInfo("\"" + NAME + "\"");
        return n;
    }

    /** 只有系统明确说「正在拿地址」才算；Wi‑Fi、网线都问，不管它是不是系统的当前网络。 */
    @Test
    public void obtainingAddress() {
        active(null);
        for (int type : new int[] {ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_ETHERNET}) {
            boolean wifi = type == ConnectivityManager.TYPE_WIFI;
            Shadows.shadowOf(cm()).setNetworkInfo(type, state(NetworkInfo.DetailedState.OBTAINING_IPADDR, type));
            TvNetwork n = noAddress();
            assertTrue(n.obtaining);
            assertFalse(n.connected);
            assertEquals(wifi ? TvText.TV_NET_WIFI_NAMED : TvText.TV_NET_WIRED, n.template());
            assertEquals(wifi ? NAME : "", n.ssid);
            for (NetworkInfo.DetailedState d : new NetworkInfo.DetailedState[] {NetworkInfo.DetailedState.CONNECTING,
                    NetworkInfo.DetailedState.AUTHENTICATING, NetworkInfo.DetailedState.SCANNING,
                    NetworkInfo.DetailedState.DISCONNECTED, NetworkInfo.DetailedState.CONNECTED}) {
                Shadows.shadowOf(cm()).setNetworkInfo(type, state(d, type));
                n = noAddress();
                assertFalse(type + " " + d, n.obtaining || n.connected);
                assertNull(n.template());
            }
            Shadows.shadowOf(cm()).setNetworkInfo(type, null);
        }
        // 系统的当前网络就是正在拿地址的那个
        active(state(NetworkInfo.DetailedState.OBTAINING_IPADDR, ConnectivityManager.TYPE_WIFI));
        assertTrue(noAddress().obtaining);
        // 当前网络说连上了却没有 IPv4 地址（只有 IPv6 等）：照旧当没连
        active(state(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI));
        assertFalse(noAddress().obtaining || noAddress().connected);
    }

    /** 电视自己开着热点：有 wlan 网卡和地址，系统却说 Wi‑Fi 没连，不能写成连着 Wi‑Fi。 */
    @Test
    public void hotspotIsNotWifi() {
        active(null);
        Shadows.shadowOf(cm()).setNetworkInfo(ConnectivityManager.TYPE_WIFI,
                info(ConnectivityManager.TYPE_WIFI, false, null));
        assertEquals(TvText.TV_NET_OTHER, TvNetwork.current(ctx(), Collections.singletonList("wlan0")).template());
        active(info(ConnectivityManager.TYPE_ETHERNET, true, null));
        assertEquals(TvText.TV_NET_WIRED, TvNetwork.current(ctx(), java.util.Arrays.asList("eth0", "wlan0")).template());
        // 系统也说连着：两个都写
        Shadows.shadowOf(cm()).setNetworkInfo(ConnectivityManager.TYPE_WIFI, info(ConnectivityManager.TYPE_WIFI, true, null));
        assertEquals(TvText.TV_NET_WIRED_WIFI, TvNetwork.current(ctx(), java.util.Arrays.asList("eth0", "wlan0")).template());
    }

    @Test
    public void ssidCleaning() {
        assertEquals(NAME, TvNetwork.cleanSsid("\"" + NAME + "\""));
        assertEquals("名字里的引号留着", "a\"b", TvNetwork.cleanSsid("\"a\"b\""));
        assertEquals("换行不能弄乱版面", "a b", TvNetwork.cleanSsid("\"a\nb\""));
        for (String bad : new String[] {null, "", "\"\"", "<unknown ssid>", "\"<unknown ssid>\"", "0x", "c4e3bac3", "\"   \""}) {
            assertEquals(bad, "", TvNetwork.cleanSsid(bad));
        }
    }

    @Test
    public void followsNetworkChanges() {
        active(info(ConnectivityManager.TYPE_WIFI, true, "\"" + NAME + "\""));
        TvNetwork n = now();
        assertTrue(n.connected && n.wifi && !n.wired);
        assertEquals(TvText.TV_NET_WIFI_NAMED, n.template());
        assertEquals(NAME, n.ssid);
        // 换成网线
        active(info(ConnectivityManager.TYPE_ETHERNET, true, "\"" + NAME + "\""));
        n = now();
        assertEquals("网线", n.template());
        assertEquals("", n.ssid);
        // 读不到名字：只写 Wi‑Fi，告诉去哪里看
        active(info(ConnectivityManager.TYPE_WIFI, true, "<unknown ssid>"));
        assertEquals(TvText.TV_NET_WIFI_UNKNOWN, now().template());
        // 断开
        active(info(ConnectivityManager.TYPE_WIFI, false, null));
        n = noAddress();
        assertFalse(n.connected);
        assertNull(n.template());
        active(null);
        assertNull(noAddress().template());
    }

    /** 网线和 Wi‑Fi 都有地址：系统的当前网络是网线，两个都写，Wi‑Fi 名字单独问。 */
    @Test
    public void bothNics() {
        ConnectivityManager cm = (ConnectivityManager) ctx().getSystemService(Context.CONNECTIVITY_SERVICE);
        active(info(ConnectivityManager.TYPE_ETHERNET, true, null));
        Shadows.shadowOf(cm).setNetworkInfo(ConnectivityManager.TYPE_WIFI,
                info(ConnectivityManager.TYPE_WIFI, true, "\"" + NAME + "\""));
        TvNetwork n = TvNetwork.current(ctx(), java.util.Arrays.asList("wlan0", "eth0"));
        assertTrue(n.wired && n.wifi);
        assertEquals(NAME, n.ssid);
        assertEquals("只有网线有地址就只写网线", TvText.TV_NET_WIRED,
                TvNetwork.current(ctx(), Collections.singletonList("eth0")).template());
    }

    @Test
    public void bothAndOther() {
        assertEquals(TvText.TV_NET_WIRED_WIFI_NAMED, new TvNetwork(true, true, true, NAME).template());
        assertEquals(TvText.TV_NET_WIRED_WIFI, new TvNetwork(true, true, true, "").template());
        assertEquals(TvText.TV_NET_OTHER, new TvNetwork(true, false, false, "").template());
        assertNull(TvNetwork.NONE.template());
    }

    /** 日志、崩溃信息里不许有网络名：就算有人把对象拼进文字也带不出去。 */
    @Test
    public void nameNeverInToString() {
        assertFalse(new TvNetwork(true, true, true, NAME).toString().contains(NAME));
    }
}
