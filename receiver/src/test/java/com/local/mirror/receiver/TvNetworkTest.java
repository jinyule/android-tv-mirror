package com.local.mirror.receiver;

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

    private static TvNetwork now() {
        return TvNetwork.current(ctx(), Collections.<String>emptyList());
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
        n = now();
        assertFalse(n.connected);
        assertNull(n.template());
        active(null);
        assertNull(now().template());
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
