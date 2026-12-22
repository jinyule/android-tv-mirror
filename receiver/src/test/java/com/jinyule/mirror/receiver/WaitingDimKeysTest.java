package com.jinyule.mirror.receiver;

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
 * 要按两次主页键才回桌面；改成主页、信源、设置不消费、交给系统。第 39 轮：主页键也不先叫醒——否则回桌面前会闪一下等待页；
 * 松手后过 {@link WaitingAwake#HOME_WAKE_MS} 页面还在前台（系统没接走）才叫醒；信源、设置照旧立刻叫醒。确认、方向等别的键照旧只叫醒、吞掉。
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
        FixedNics.wifi();
        ctl = Robolectric.buildActivity(MainActivity.class).setup();
    }

    @After
    public void tearDown() {
        ctl.pause().stop().destroy();
        FixedNics.restore();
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
     * 叫醒后发现二维码恢复换码（第 38 轮，DAY2-review6 m3：按键叫醒和 1 秒后叫醒同一个断言；叫醒分支漏了 qr.resume() 时失败）。
     * 码本身要本机有 IPv4 地址才生成（DeviceInfo.ipv4Addresses 读的是跑测试的机器），所以「换了新码」只在变暗前有码时比；
     * resume 之后下一次 update 立刻换令牌由 DiscoveryQrRefresh 自己的单测管。
     */
    private void assertQrResumed(String what, String before) {
        assertFalse(what + "：发现二维码恢复换码", qr().paused());
        if (before != null) assertNotEquals(what + "：换了新码", before, qr().token());
    }

    /** 信源、设置不离开等待页（真机：信源只盖一层浮层，设置没反应）：立刻叫醒，同时不消费。 */
    @Test
    public void inputAndSettingsWakeAndAreNotConsumed() {
        for (int code : new int[] {KeyEvent.KEYCODE_TV_INPUT, KeyEvent.KEYCODE_SETTINGS}) {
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

    private boolean homeRepeat(int n) {
        return ctl.get().dispatchKeyEvent(new KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME, n));
    }

    /** 系统没接走主页键：按下、抬起都不消费，暗场留着；从抬起算满 1 秒才叫醒、恢复换码。 */
    @Test
    public void homePassesWithoutWakingThenWakesIfStillHere() {
        dim();
        String before = qr().token();
        assertFalse("按下不消费", key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME));
        idle(0);
        assertTrue("按下不叫醒", dimShown());
        assertTrue("发现二维码还停着", qr().paused());
        idle(300);
        assertFalse("抬起不消费", key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME));
        idle(WaitingAwake.HOME_WAKE_MS - 1);
        assertTrue("抬起后不到 1 秒不叫醒", dimShown());
        idle(1);
        assertFalse("抬起满 1 秒还在前台，叫醒", dimShown());
        assertQrResumed("主页", before);
        assertFalse("等待页没关", ctl.get().isFinishing());
    }

    /** 按住主页键不放（DAY3-review1 m1）：多久都不叫醒，长按重复也不消费；松手后才开始算 1 秒。 */
    @Test
    public void holdingHomeNeverWakesUntilReleased() {
        dim();
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME);
        for (int n = 1; n <= 20; n++) {
            idle(WaitingAwake.HOME_HELD_WAKE_MS / 5);
            assertFalse("长按重复不消费", homeRepeat(n));
            assertTrue("按住 " + n + " 秒不叫醒", dimShown());
        }
        idle(400);
        assertFalse("抬起不消费", key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME));
        idle(WaitingAwake.HOME_WAKE_MS - 1);
        assertTrue(dimShown());
        idle(1);
        assertFalse("松手满 1 秒还在前台，叫醒", dimShown());
    }

    /** 抬起一直没来（被系统拿走）：从最后一次按下算 5 秒兜底叫醒，不会一直黑着。 */
    @Test
    public void homeWithoutUpStillWakes() {
        dim();
        String before = qr().token();
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME);
        idle(500);
        homeRepeat(1);
        idle(WaitingAwake.HOME_HELD_WAKE_MS - 1);
        assertTrue(dimShown());
        idle(1);
        assertFalse("没收到抬起也叫醒", dimShown());
        assertQrResumed("主页", before);
    }

    /** 系统接走过一次、回来又变暗（DAY3-review1 m3）：上一次按键的等待不留下来，第二次系统没接走照样 1 秒后叫醒。 */
    @Test
    public void homeFallbackWorksAgainAfterLeavingAndReturning() {
        dim();
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME);
        ctl.pause().stop();
        idle(WaitingAwake.HOME_HELD_WAKE_MS * 2);
        ctl.restart().start().resume();
        assertFalse(dimShown());
        dim();
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME);
        key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME);
        idle(WaitingAwake.HOME_WAKE_MS - 1);
        assertTrue(dimShown());
        idle(1);
        assertFalse("第二次照样叫醒", dimShown());
    }

    /** 系统接走了主页键：onPause 到 onStop 之间（桌面还没画出来）暗场也不撤，之后不再叫醒；回到等待页时是亮的。 */
    @Test
    public void homeKeepsDimThroughPause() {
        dim();
        key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME);
        key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME);
        ctl.pause();
        idle(0);
        assertTrue("onPause 不撤暗场", dimShown());
        idle(WaitingAwake.HOME_WAKE_MS * 3);
        assertTrue("离开前台后不叫醒", dimShown());
        ctl.stop();
        idle(WaitingAwake.HOME_WAKE_MS * 3);
        assertTrue("onStop 后不叫醒", dimShown());
        ctl.restart().start().resume();
        assertFalse("回到等待页是亮的", dimShown());
    }

    /** 等叫醒的那 1 秒里又按了别的键：照旧立刻叫醒、吞掉。 */
    @Test
    public void otherKeyWhileWaitingForHomeStillWakesAtOnce() {
        dim();
        assertFalse(key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME));
        assertFalse(key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME));
        idle(100);
        assertTrue(key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER));
        idle(0);
        assertFalse(dimShown());
        assertTrue(key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER));
        idle(WaitingAwake.HOME_WAKE_MS);
        assertFalse(dimShown());
    }

    /** 暗场留在 onPause 之后，二维码配对页这时出来：下面的等待页照旧恢复成亮的。 */
    @Test
    public void qrPageWhilePausedClearsDim() {
        dim();
        ctl.pause();
        assertTrue(dimShown());
        QrPairHub.PageWatcher w = ReflectionHelpers.getField(ctl.get(), "qrPage");
        w.onQrPage(true);
        assertFalse(dimShown());
        w.onQrPage(false);
        ctl.resume();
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
