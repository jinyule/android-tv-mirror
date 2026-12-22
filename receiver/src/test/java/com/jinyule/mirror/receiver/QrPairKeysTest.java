package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.view.KeyEvent;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

/**
 * 第 36 轮：二维码页放行主页键。酷开 / 创维 Android 5.0 先把主页键交给前台应用、应用不处理才回主页，
 * 二维码页原来吃掉除音量以外的所有键，T52 / T53 按主页键没反应、T54 / T55 只是提前关页落到等待页。
 * 现在主页、信源、设置和音量一样交给系统（和播放页、等待页一致），返回、确认、方向、菜单照旧。sdk 19 / 21 两条路径。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21})
public class QrPairKeysTest {
    @After
    public void tearDown() {
        QrPairHub.install(null);
    }

    private static QrPairHubTest.FakePeer show(QrPairHub hub) {
        QrPairHubTest.FakePeer p = new QrPairHubTest.FakePeer();
        hub.onShow(p, new com.jinyule.mirror.proto.PairQr.Show("sid0000a", "phone-a", "iQOO 12", QrPairHubTest.QR,
                com.jinyule.mirror.proto.Protocol.PAIR_QR_TTL_MS), QrMatrix.encode(QrPairHubTest.QR, 10));
        return p;
    }

    private static boolean press(QrPairActivity a, int code) {
        boolean down = a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
        boolean up = a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
        assertEquals("按下和抬起一致：" + KeyEvent.keyCodeToString(code), down, up);
        return down;
    }

    @Test
    public void systemKeysAreTheOnesPlayerAndWaitingPass() {
        int[] pass = {KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_TV_INPUT, KeyEvent.KEYCODE_SETTINGS,
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE};
        for (int code : pass) {
            String what = KeyEvent.keyCodeToString(code);
            assertTrue(what, QrPairActivity.passToSystem(code));
            // 播放页、等待页也不处理这几个键（PlayerKeys.OTHER → super.onKeyDown）
            assertSame(what, PlayerKeys.Key.OTHER, PlayerKeys.classify(code));
        }
        int[] page = {KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_CHANNEL_UP};
        for (int code : page) {
            assertFalse(KeyEvent.keyCodeToString(code), QrPairActivity.passToSystem(code));
        }
    }

    /** T52：主页键不消费、码不撤、页面不关；之后 onStop（回到桌面）照旧撤码 why=left。确认、方向、菜单照旧吞掉。 */
    @Test
    public void homeOnQrIsNotConsumedAndLeavingWithdrawsCode() {
        QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
        QrPairHub hub = new QrPairHub(env);
        QrPairHub.install(hub);
        QrPairHubTest.FakePeer p = show(hub);
        ActivityController<QrPairActivity> c = Robolectric.buildActivity(QrPairActivity.class).setup();
        QrPairActivity a = c.get();
        assertTrue(p.last().isShown());
        int sent = p.got.size();

        for (int code : new int[] {KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_1}) {
            assertTrue("其余键吞掉：" + KeyEvent.keyCodeToString(code), press(a, code));
        }
        for (int code : new int[] {KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_TV_INPUT, KeyEvent.KEYCODE_SETTINGS,
                KeyEvent.KEYCODE_VOLUME_UP}) {
            assertFalse("交给系统：" + KeyEvent.keyCodeToString(code), press(a, code));
        }
        assertSame("码还在", QrPairHub.View.Phase.QR, hub.view().phase);
        assertFalse(a.isFinishing());
        assertEquals("没给手机发东西", sent, p.got.size());
        assertNull(shadowOf(a).getNextStartedActivity());

        // 系统回到桌面：二维码页 onStop → 撤码 why=left（手机按「电视上关了码」处理）
        c.pause().stop();
        assertTrue(p.last().isHidden());
        assertEquals(com.jinyule.mirror.proto.Protocol.PAIR_QR_WHY_LEFT, p.last().why);
        c.destroy();
    }

    /** 主页 / 信源 / 设置：按下、长按重复、抬起都交给系统（不消费）。 */
    private static void pressSystemKeys(QrPairActivity a, String what) {
        for (int code : new int[] {KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_TV_INPUT, KeyEvent.KEYCODE_SETTINGS}) {
            String k = what + "：" + KeyEvent.keyCodeToString(code);
            long t = android.os.SystemClock.uptimeMillis();
            assertFalse(k + " 按下", a.dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0)));
            assertFalse(k + " 重复", a.dispatchKeyEvent(new KeyEvent(t, t + 500, KeyEvent.ACTION_DOWN, code, 3)));
            assertFalse(k + " 抬起", a.dispatchKeyEvent(new KeyEvent(t, t + 900, KeyEvent.ACTION_UP, code, 0)));
        }
    }

    /**
     * T54：主页、信源、设置都不再当「其余键」提前关页（关了会落到等待页、不回桌面），2 秒到点照旧关；
     * 方向键照旧立即关。第 38 轮（DAY2-review6 m2）：三个键都按一遍，含长按重复。
     */
    @Test
    public void systemKeysOnPairedDoNotCloseButOtherKeyDoes() {
        for (boolean byKey : new boolean[] {true, false}) {
            QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
            QrPairHub hub = new QrPairHub(env);
            QrPairHub.install(hub);
            QrPairHubTest.FakePeer p = show(hub);
            ActivityController<QrPairActivity> c = Robolectric.buildActivity(QrPairActivity.class).setup();
            QrPairActivity a = c.get();
            hub.onHide(p, new com.jinyule.mirror.proto.PairQr.Hide("sid0000a", "phone-a",
                    com.jinyule.mirror.proto.Protocol.PAIR_QR_WHY_PAIRED));
            assertSame("T54", QrPairHub.View.Phase.PAIRED, hub.view().phase);

            pressSystemKeys(a, "T54");
            assertTrue("主页 / 信源 / 设置不关 T54", hub.view().isAfterState());
            assertFalse(a.isFinishing());
            if (byKey) {
                assertTrue(press(a, KeyEvent.KEYCODE_DPAD_RIGHT));
                assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
                assertTrue("方向键照旧立即关", a.isFinishing());
            } else {
                env.advance(TvTokens.Motion.QR_DONE_MS - 1);
                assertTrue(hub.view().isAfterState());
                env.advance(1);
                assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
                assertTrue("2 秒到点照旧关", a.isFinishing());
            }
            c.pause().stop().destroy();
            QrPairHub.install(null);
        }
    }

    /** T55 到点版 / 失败版（第 38 轮，DAY2-review6 m2）：主页、信源、设置、音量不关页，3 秒到点照旧关；数字键照旧立即关。 */
    @Test
    public void systemKeysOnGoneDoNotCloseButOtherKeyDoes() {
        for (boolean failed : new boolean[] {false, true}) {
            for (boolean byKey : new boolean[] {true, false}) {
                String what = (failed ? "T55 失败版" : "T55 到点版") + (byKey ? "、按键关" : "、到点关");
                QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
                QrPairHub hub = new QrPairHub(env);
                QrPairHub.install(hub);
                QrPairHubTest.FakePeer p = show(hub);
                ActivityController<QrPairActivity> c = Robolectric.buildActivity(QrPairActivity.class).setup();
                QrPairActivity a = c.get();
                if (failed) {
                    hub.onHide(p, new com.jinyule.mirror.proto.PairQr.Hide("sid0000a", "phone-a",
                            com.jinyule.mirror.proto.Protocol.PAIR_QR_WHY_FAILED));
                    assertSame(what, QrPairHub.View.Phase.FAILED, hub.view().phase);
                } else {
                    env.advance(com.jinyule.mirror.proto.Protocol.PAIR_QR_TTL_MS);
                    assertSame(what, QrPairHub.View.Phase.EXPIRED, hub.view().phase);
                }
                pressSystemKeys(a, what);
                assertFalse(what, press(a, KeyEvent.KEYCODE_VOLUME_DOWN));
                assertTrue(what + "：交给系统的键不关页", hub.view().isAfterState());
                assertFalse(what, a.isFinishing());
                if (byKey) {
                    assertTrue(what, press(a, KeyEvent.KEYCODE_1));
                    assertSame(what, QrPairHub.View.Phase.NONE, hub.view().phase);
                    assertTrue(what + "：其余键照旧立即关", a.isFinishing());
                } else {
                    env.advance(TvTokens.Motion.QR_GONE_MS - 1);
                    assertTrue(what, hub.view().isAfterState());
                    env.advance(1);
                    assertSame(what, QrPairHub.View.Phase.NONE, hub.view().phase);
                    assertTrue(what + "：3 秒到点照旧关", a.isFinishing());
                }
                c.pause().stop().destroy();
                QrPairHub.install(null);
            }
        }
    }

    /** 返回键照旧 = 关掉二维码（why=user）。 */
    @Test
    public void backStillClosesQr() {
        QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
        QrPairHub hub = new QrPairHub(env);
        QrPairHub.install(hub);
        QrPairHubTest.FakePeer p = show(hub);
        ActivityController<QrPairActivity> c = Robolectric.buildActivity(QrPairActivity.class).setup();
        QrPairActivity a = c.get();
        assertTrue(press(a, KeyEvent.KEYCODE_BACK));
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
        assertTrue(a.isFinishing());
        assertTrue(p.last().isHidden());
        assertEquals(com.jinyule.mirror.proto.Protocol.PAIR_QR_WHY_USER, p.last().why);
        c.pause().stop().destroy();
    }
}
