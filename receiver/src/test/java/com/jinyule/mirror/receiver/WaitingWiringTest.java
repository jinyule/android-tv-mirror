package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.jinyule.mirror.proto.TvLabel;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowNetworkInfo;
import org.robolectric.util.ReflectionHelpers;

/**
 * 真的 {@link MainActivity}：连的网络、短号、地址有没有接到等待页上；变暗那 1 秒里二维码不换样子。
 * 网卡用固定的列表（{@link FixedNics}）。4.4 / 5.0 各一遍。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class WaitingWiringTest {
    private static final String NAME = "示例路由器";

    private QrPairHub old;
    private boolean wasListening;
    private ActivityController<MainActivity> ctl;

    @Before
    public void setUp() {
        old = QrPairHub.get();
        QrPairHub.install(new QrPairHub(new QrPairHubTest.FakeEnv()));
        wasListening = MirrorService.isListening();
        listening(true);
        FixedNics.wifi();
        wifi(NetworkInfo.DetailedState.CONNECTED);
        ctl = Robolectric.buildActivity(MainActivity.class).setup();
        idle(100);
    }

    @After
    public void tearDown() {
        ctl.pause().stop().destroy();
        FixedNics.restore();
        listening(wasListening);
        QrPairHub.install(old);
    }

    private static void listening(boolean on) {
        ReflectionHelpers.setStaticField(MirrorService.class, "listening", on);
    }

    private static void wifi(NetworkInfo.DetailedState d) {
        NetworkInfo n = ShadowNetworkInfo.newInstance(d, ConnectivityManager.TYPE_WIFI, 0, true,
                d == NetworkInfo.DetailedState.CONNECTED ? NetworkInfo.State.CONNECTED : NetworkInfo.State.CONNECTING);
        Shadows.shadowOf(n).setExtraInfo("\"" + NAME + "\"");
        ConnectivityManager cm = (ConnectivityManager) RuntimeEnvironment.getApplication()
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        Shadows.shadowOf(cm).setActiveNetworkInfo(n);
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private WaitingView view() {
        return ReflectionHelpers.getField(ctl.get(), "view");
    }

    private boolean qrShown() {
        View box = ReflectionHelpers.getField(view(), "qrBox");
        return box.getVisibility() == View.VISIBLE;
    }

    private String texts() {
        StringBuilder sb = new StringBuilder();
        texts(view().content, sb);
        return sb.toString();
    }

    private static void texts(View v, StringBuilder out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) texts(((ViewGroup) v).getChildAt(i), out);
        } else if (v instanceof TextView) {
            out.append(((TextView) v).getText()).append('\n');
        }
    }

    private void press(int code) {
        ctl.get().dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
        ctl.get().dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
    }

    @Test
    public void networkCodeAndAddressReachThePage() {
        String t = texts();
        String code = TvLabel.code(DeviceInfo.tvId(ctl.get()));
        assertFalse(code.isEmpty());
        assertTrue("短号：" + t, t.contains("-" + code + "\n"));
        assertTrue("连的网络：" + t, t.contains("Wi‑Fi「" + NAME + "」"));
        assertTrue("地址：" + t, t.contains(TvText.TV_IP_LABEL + "\n10.0.0.98"));
        assertTrue(qrShown());
        // 路由器还没给地址 → 说正在等；Wi‑Fi 断了 → 照旧说没连
        FixedNics.set();
        wifi(NetworkInfo.DetailedState.OBTAINING_IPADDR);
        idle(2100);
        t = texts();
        assertTrue(t, t.contains(TvText.TV_NOIP_EB) && t.contains(NAME) && !t.contains("10.0.0.98"));
        wifi(NetworkInfo.DetailedState.CONNECTING);
        idle(2100);
        t = texts();
        assertTrue(t, t.contains(TvText.TV_NONET_EB) && t.contains(TvText.TV_NET_NONE) && !t.contains(NAME));
    }

    /** 从变暗前到全黑，2 秒一次的刷新不管落在哪一刻，码都在、不出现「二维码马上就好」；叫醒那一刻也直接有码。 */
    @Test
    public void qrStaysWhileDimming() {
        for (int shift : new int[] {0, 700, 1300}) {
            idle(shift);
            press(KeyEvent.KEYCODE_DPAD_LEFT);
            idle(WaitingAwake.DIM_AFTER_MS - 2000);
            boolean dimmed = false;
            for (int i = 0; i < 60; i++) {
                idle(100);
                dimmed |= view().dimShown();
                assertTrue("错开 " + shift + "，第 " + i + " 步", qrShown());
                assertFalse(texts().contains(TvText.TV_QR_SOON));
            }
            assertTrue(dimmed);
            press(KeyEvent.KEYCODE_DPAD_LEFT);
            assertFalse(view().dimShown());
            assertTrue("叫醒后马上有码", qrShown());
        }
    }

    /** 到点时刷新比变暗的定时先到（两个用的时钟不同，系统睡过一会儿就可能错开）：先进暗场再说，码不先没了。 */
    @Test
    public void refreshBeforeDimTimerKeepsQr() {
        android.os.Handler h = ReflectionHelpers.getField(ctl.get(), "handler");
        h.removeCallbacks(ReflectionHelpers.<Runnable>getField(ctl.get(), "dimCheck"));
        idle(WaitingAwake.DIM_AFTER_MS + 2100);
        assertTrue("刷新自己进了暗场", view().dimShown());
        assertTrue(qrShown());
        assertFalse(texts().contains(TvText.TV_QR_SOON));
    }

    /** 变暗期间监听停了：暗着时不动，叫醒那一刻就是对的。 */
    @Test
    public void changesWhileDimShowUpOnWake() {
        idle(WaitingAwake.DIM_AFTER_MS + 3000);
        assertTrue(view().dimShown());
        listening(false);
        idle(2100);
        assertTrue(view().dimShown());
        assertTrue(qrShown());
        press(KeyEvent.KEYCODE_DPAD_LEFT);
        assertFalse(qrShown());
        assertTrue(texts(), texts().contains(TvText.TV_BOOTING_EB));
    }

    /** 手机连上来叫醒暗场：不等下一次刷新，马上是新码，不闪「二维码马上就好」。 */
    @Test
    public void phoneWakesToFreshCode() {
        idle(WaitingAwake.DIM_AFTER_MS + 3000);
        DiscoveryQrRefresh qr = ReflectionHelpers.getField(ctl.get(), "qr");
        String before = qr.token();
        ctl.get().onSessionStarted(null);
        assertFalse(view().dimShown());
        assertTrue(qrShown());
        assertNotEquals(before, qr.token());
        DiscoveryQrView shown = ReflectionHelpers.getField(view(), "qrView");
        assertTrue(shown.content(), shown.content().contains(qr.token()));
    }

    /** 暗着时回了桌面，这时手机发起扫码配对：暗场撤掉后画面上不留变暗前那张扫不了的旧码。 */
    @Test
    public void pairingWhilePausedInDimLeavesNoStaleCode() {
        idle(WaitingAwake.DIM_AFTER_MS + 30 * 60_000);
        assertTrue(view().dimShown());
        ctl.pause();
        assertTrue("回桌面那一下暗场不撤", view().dimShown());
        QrPairHub.get().onShow(new QrPairHubTest.FakePeer(), QrPairHubTest.show("sid0000a", "A", "示例手机"),
                QrPairHubTest.matrix());
        idle(0);
        assertFalse(view().dimShown());
        assertFalse("旧码不露出来", qrShown());
        assertTrue(texts(), texts().contains(TvText.TV_QR_SOON));
        ctl.resume();
        idle(0);
        assertTrue("回到前台就有新码", qrShown());
    }

    /** 配对二维码页盖上来时等待页还在前台、正暗着：叫醒的同时换成新码。 */
    @Test
    public void pairingWhileDimShowsAFreshCode() {
        idle(WaitingAwake.DIM_AFTER_MS + 30 * 60_000);
        DiscoveryQrRefresh qr = ReflectionHelpers.getField(ctl.get(), "qr");
        String before = qr.token();
        QrPairHub.get().onShow(new QrPairHubTest.FakePeer(), QrPairHubTest.show("sid0000a", "A", "示例手机"),
                QrPairHubTest.matrix());
        assertFalse(view().dimShown());
        assertTrue(qrShown());
        assertNotEquals(before, qr.token());
        DiscoveryQrView shown = ReflectionHelpers.getField(view(), "qrView");
        assertTrue(shown.content(), shown.content().contains(qr.token()));
    }
}
