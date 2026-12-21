package com.local.mirror.receiver;

import static org.junit.Assert.*;

import android.view.KeyEvent;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

/**
 * 第 37 轮：等待页变暗时按主页键，酷开 / 创维 Android 5.0 先把主页键交给应用，原来叫醒的那次按键整个吞掉，
 * 要按两次主页键才回桌面。现在主页、信源、设置叫醒页面的同时交给系统（不消费）；确认、方向等别的键叫醒时照旧吞掉。
 * 真的 MainActivity，4.4 / 5.0 各一遍。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class WaitingDimKeysTest {
    private QrPairHub old;
    private ActivityController<MainActivity> ctl;

    @Before
    public void setUp() {
        old = QrPairHub.get();
        QrPairHub.install(new QrPairHub(new QrPairHubTest.FakeEnv()));
        ctl = Robolectric.buildActivity(MainActivity.class).setup();
    }

    @After
    public void tearDown() {
        ctl.pause().stop().destroy();
        QrPairHub.install(old);
    }

    private boolean dimShown() {
        WaitingView v = ReflectionHelpers.getField(ctl.get(), "view");
        return v.dimShown();
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private boolean key(int action, int code) {
        return ctl.get().dispatchKeyEvent(new KeyEvent(action, code));
    }

    private DiscoveryQrRefresh qr() {
        return ReflectionHelpers.getField(ctl.get(), "qr");
    }

    private void dim() {
        idle(WaitingAwake.DIM_AFTER_MS);
        assertTrue("闲置 10 分钟变暗", dimShown());
        assertTrue("变暗时发现二维码暂停换码", qr().paused());
    }

    /**
     * 叫醒后发现二维码恢复换码（第 38 轮，DAY2-review6 m3：WOKE / WOKE_PASS 同一个断言；叫醒分支漏了 qr.resume() 时失败）。
     * 码本身要本机有 IPv4 地址才生成（DeviceInfo.ipv4Addresses 读的是跑测试的机器），所以「换了新码」只在变暗前有码时比；
     * resume 之后下一次 update 立刻换令牌由 DiscoveryQrRefresh 自己的单测管。
     */
    private void assertQrResumed(String what, String before) {
        assertFalse(what + "：发现二维码恢复换码", qr().paused());
        if (before != null) assertNotEquals(what + "：换了新码", before, qr().token());
    }

    @Test
    public void leaveKeysWakeAndAreNotConsumed() {
        for (int code : new int[] {KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_TV_INPUT, KeyEvent.KEYCODE_SETTINGS}) {
            String what = KeyEvent.keyCodeToString(code);
            dim();
            String before = qr().token();
            assertFalse(what + "：按下不消费", key(KeyEvent.ACTION_DOWN, code));
            idle(0);
            assertFalse(what + "：页面被叫醒", dimShown());
            assertQrResumed(what, before);
            assertFalse(what + "：抬起不消费", key(KeyEvent.ACTION_UP, code));
            assertFalse(what + "：等待页没关", ctl.get().isFinishing());
        }
    }

    @Test
    public void otherKeysOnlyWakeAndAreSwallowed() {
        int[] codes = {KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BACK};
        for (int code : codes) {
            String what = KeyEvent.keyCodeToString(code);
            dim();
            String before = qr().token();
            assertTrue(what + "：按下吞掉", key(KeyEvent.ACTION_DOWN, code));
            idle(0);
            assertFalse(what + "：页面被叫醒", dimShown());
            assertQrResumed(what, before);
            assertTrue(what + "：抬起吞掉", key(KeyEvent.ACTION_UP, code));
            WaitingView v = ReflectionHelpers.getField(ctl.get(), "view");
            assertFalse(what + "：叫醒那次不打开按键说明", v.helpOpen());
            assertFalse(what + "：返回只叫醒、不离开等待页", ctl.get().isFinishing());
        }
    }
}
