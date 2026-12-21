package com.local.mirror.receiver;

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
 * 第 32 轮：播放页回等待页时（这里用「onStart 时已经没有会话」触发 goWaiting），二维码页开着且等待页在下面就只关播放页、
 * 码留着、二维码页当场换成不在投屏版；没有二维码页、或播放页是任务根时照旧 CLEAR_TOP 拉起等待页。sdk 19 / 21 两条路径。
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
        hub.onShow(p, new com.local.mirror.proto.PairQr.Show("sid0000a", "phone-a", "iQOO 12", QrPairHubTest.QR,
                com.local.mirror.proto.Protocol.PAIR_QR_TTL_MS), QrMatrix.encode(QrPairHubTest.QR, 10));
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

    @Test
    public void qrPageUpButPlayerIsTaskRootClearsTop() {
        QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
        QrPairHub hub = new QrPairHub(env);
        QrPairHub.install(hub);
        showCastingQr(env, hub);
        ActivityController<PlayerActivity> c = start(true);
        Intent next = shadowOf(c.get()).getNextStartedActivity();
        assertNotNull("下面没有等待页：照旧拉起", next);
        assertTrue((next.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0);
    }
}
