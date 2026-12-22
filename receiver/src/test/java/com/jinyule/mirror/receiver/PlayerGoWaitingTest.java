package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.content.Intent;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

/**
 * 第 32 轮：播放页回等待页时（这里用「onStart 时已经没有会话」触发 goWaiting），二维码页开着就只关播放页、码留着、
 * 二维码页当场换成不在投屏版；没有二维码页时照旧 CLEAR_TOP 拉起等待页。第 34 轮：播放页是任务的根也只关自己，
 * 二维码页关掉时先拉起等待页。sdk 19 / 21 两条路径。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21})
public class PlayerGoWaitingTest {
    @After
    public void tearDown() {
        QrPairHub.install(null);
    }

    private static ActivityController<PlayerActivity> start(boolean taskRoot) {
        ActivityController<PlayerActivity> c = Robolectric.buildActivity(PlayerActivity.class).create();
        shadowOf(c.get()).setIsTaskRoot(taskRoot);
        c.start();
        return c;
    }

    private static QrPairHubTest.FakePeer showCastingQr(QrPairHubTest.FakeEnv env, QrPairHub hub) {
        env.casting = true;
        QrPairHubTest.FakePeer p = new QrPairHubTest.FakePeer();
        hub.onShow(p, new com.jinyule.mirror.proto.PairQr.Show("sid0000a", "phone-a", "iQOO 12", QrPairHubTest.QR,
                com.jinyule.mirror.proto.Protocol.PAIR_QR_TTL_MS), QrMatrix.encode(QrPairHubTest.QR, 10));
        hub.uiResumed(new Object());
        env.casting = false;
        return p;
    }

    @Test
    public void noQrPageClearsTopToWaitingAsBefore() {
        QrPairHub.install(new QrPairHub(new QrPairHubTest.FakeEnv()));
        ActivityController<PlayerActivity> c = start(false);
        Intent next = shadowOf(c.get()).getNextStartedActivity();
        assertNotNull("拉起等待页", next);
        assertEquals(MainActivity.class.getName(), next.getComponent().getClassName());
        assertTrue("CLEAR_TOP", (next.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0);
        assertTrue(c.get().isFinishing());
    }

    @Test
    public void noHubClearsTopToWaitingAsBefore() {
        ActivityController<PlayerActivity> c = start(false);
        Intent next = shadowOf(c.get()).getNextStartedActivity();
        assertNotNull(next);
        assertTrue((next.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0);
        assertTrue(c.get().isFinishing());
    }

    @Test
    public void qrPageUpOnlyFinishesPlayerAndKeepsCode() {
        QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
        QrPairHub hub = new QrPairHub(env);
        QrPairHub.install(hub);
        QrPairHubTest.FakePeer p = showCastingQr(env, hub);
        assertTrue(hub.view().casting);
        ActivityController<PlayerActivity> c = start(false);
        assertNull("不拉起等待页（等待页本来就在下面），二维码页不被清掉", shadowOf(c.get()).getNextStartedActivity());
        assertTrue("播放页自己关掉", c.get().isFinishing());
        assertSame("码还在", QrPairHub.View.Phase.QR, hub.view().phase);
        assertFalse("当场换成不在投屏版（T52）", hub.view().casting);
        assertTrue("手机只收到过 shown，没有撤码", p.last().isShown());
        assertFalse(p.closed);
    }

    /** 第 34 轮：播放页是任务的根（电视停在桌面时投屏）也只关自己，码留着（修前照旧 CLEAR_TOP，二维码页被盖住撤码）。 */
    @Test
    public void qrPageUpAndPlayerIsTaskRootAlsoOnlyFinishesPlayer() {
        QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
        QrPairHub hub = new QrPairHub(env);
        QrPairHub.install(hub);
        QrPairHubTest.FakePeer p = showCastingQr(env, hub);
        ActivityController<PlayerActivity> c = start(true);
        assertNull("不拉起等待页（会盖住二维码页）", shadowOf(c.get()).getNextStartedActivity());
        assertTrue(c.get().isFinishing());
        assertSame("码还在", QrPairHub.View.Phase.QR, hub.view().phase);
        assertFalse(hub.view().casting);
        assertTrue("手机没收到撤码", p.last().isShown());
        assertFalse(p.closed);
    }

    /**
     * 第 34 轮：真实的播放页 + 真实的二维码页，根 / 非根 × 配好 / 返回 / 到时：播放页是根的，二维码页关掉时先拉起等待页
     * （CLEAR_TOP，和没码时一样落到等待页）再关自己；等待页在下面的只关自己。
     */
    @Test
    public void qrPageClosingAfterRootPlayerGoneLaunchesWaiting() {
        String[] hows = {"配好", "返回", "到时"};
        for (boolean root : new boolean[] {false, true}) {
            for (String how : hows) {
                String what = (root ? "播放页是根" : "等待页在下面") + "、" + how;
                QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
                QrPairHub hub = new QrPairHub(env);
                QrPairHub.install(hub);
                env.casting = true;
                QrPairHubTest.FakePeer p = new QrPairHubTest.FakePeer();
                hub.onShow(p, new com.jinyule.mirror.proto.PairQr.Show("sid0000a", "phone-a", "iQOO 12", QrPairHubTest.QR,
                        com.jinyule.mirror.proto.Protocol.PAIR_QR_TTL_MS), QrMatrix.encode(QrPairHubTest.QR, 10));
                ActivityController<QrPairActivity> qc = Robolectric.buildActivity(QrPairActivity.class).setup();
                QrPairActivity qa = qc.get();
                assertTrue(what, p.last().isShown());
                env.casting = false;
                ActivityController<PlayerActivity> c = start(root);
                assertNull(what, shadowOf(c.get()).getNextStartedActivity());
                assertTrue(what, c.get().isFinishing());
                assertFalse(what + "：二维码页还开着", qa.isFinishing());
                if (how.equals("配好")) {
                    hub.onHide(p, new com.jinyule.mirror.proto.PairQr.Hide("sid0000a", "phone-a",
                            com.jinyule.mirror.proto.Protocol.PAIR_QR_WHY_PAIRED));
                    assertFalse(what + "：T54 期间页面还在", qa.isFinishing());
                    env.advance(TvTokens.Motion.QR_DONE_MS);
                } else if (how.equals("返回")) {
                    qa.dispatchKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,
                            android.view.KeyEvent.KEYCODE_BACK));
                } else {
                    env.advance(com.jinyule.mirror.proto.Protocol.PAIR_QR_TTL_MS);
                    assertFalse(what + "：T55 期间页面还在", qa.isFinishing());
                    env.advance(TvTokens.Motion.QR_GONE_MS);
                }
                assertTrue(what + "：二维码页关掉", qa.isFinishing());
                Intent next = shadowOf(qa).getNextStartedActivity();
                if (root) {
                    assertNotNull(what + "：先拉起等待页", next);
                    assertEquals(what, MainActivity.class.getName(), next.getComponent().getClassName());
                    assertTrue(what, (next.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0);
                } else {
                    assertNull(what + "：等待页本来就在下面，不拉", next);
                }
                qc.pause().stop().destroy();
                QrPairHub.install(null);
            }
        }
    }
}
