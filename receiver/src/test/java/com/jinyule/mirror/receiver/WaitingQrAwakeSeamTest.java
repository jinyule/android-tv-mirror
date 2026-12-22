package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.view.WindowManager;

import com.jinyule.mirror.proto.Protocol;

import java.time.Duration;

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
 * 合并 scan-tv 0269c19 的接缝：Q1 的二维码配对请求（PAIR_QR show）到达时叫醒等待页的暗场；
 * 码显示期间（二维码页盖在等待页上、等待页 onPause）不进入暗场、不清 FLAG_KEEP_SCREEN_ON；页面关掉后重新计时。
 * 真的 MainActivity + 真的 QrPairHub（假时钟只管 hub 自己的计时），4.4 / 5.0 各一遍。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class WaitingQrAwakeSeamTest {
    private QrPairHub old;
    private QrPairHubTest.FakeEnv env;
    private QrPairHub hub;
    private ActivityController<MainActivity> ctl;
    private final Object page = new Object();

    @Before
    public void setUp() {
        old = QrPairHub.get();
        env = new QrPairHubTest.FakeEnv();
        hub = new QrPairHub(env);
        QrPairHub.install(hub);
        FixedNics.wifi();
        ctl = Robolectric.buildActivity(MainActivity.class).setup();
    }

    @After
    public void tearDown() {
        ctl.pause().stop().destroy();
        FixedNics.restore();
        QrPairHub.install(old);
        QrPairHub.setPageWatcher(null);
    }

    private boolean keepOnFlag() {
        int f = ctl.get().getWindow().getAttributes().flags;
        return (f & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0;
    }

    private boolean dimShown() {
        WaitingView v = ReflectionHelpers.getField(ctl.get(), "view");
        return v.dimShown();
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private QrPairHubTest.FakePeer show(String sid) {
        QrPairHubTest.FakePeer p = new QrPairHubTest.FakePeer();
        hub.onShow(p, QrPairHubTest.show(sid, "A", "iQOO 12"), QrPairHubTest.matrix());
        return p;
    }

    @Test
    public void qrShowWakesDimAndHoldsKeepOnWhileShown() {
        assertTrue("等待页常亮", keepOnFlag());
        idle(WaitingAwake.DIM_AFTER_MS);
        assertTrue("闲置 10 分钟变暗", dimShown());
        assertTrue(keepOnFlag());

        show("sid0000a");
        idle(0);
        assertFalse("码一到就叫醒暗场", dimShown());
        assertTrue(keepOnFlag());

        // 二维码页（半透明）盖上来：等待页 onPause；码显示期间超过放手时长也不清常亮
        ctl.pause();
        hub.uiResumed(page);
        assertTrue(keepOnFlag());
        idle(WaitingAwake.HOLD_MS + WaitingAwake.DIM_AFTER_MS);
        assertTrue("码显示期间不清常亮", keepOnFlag());

        // 二维码页关掉，等待页回到前台：不变暗，常亮，10 分钟后才变暗
        env.advance(Protocol.PAIR_QR_TTL_MS + QrPairHub.SHOWN_WAIT_MS + 60_000);
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
        ctl.resume();
        idle(0);
        assertFalse(dimShown());
        assertTrue(keepOnFlag());
        idle(WaitingAwake.DIM_AFTER_MS - 1000);
        assertFalse("关页后重新计时", dimShown());
        idle(1000);
        assertTrue(dimShown());
    }

    @Test
    public void qrPageOpenOverResumedPageNeverDims() {
        // 页面还没盖上来（拉起中）、等待页仍在前台：码开着就不进暗场、不放手
        show("sid0000a");
        idle(0);
        idle(WaitingAwake.HOLD_MS + WaitingAwake.DIM_AFTER_MS);
        assertFalse("码显示期间不进入暗场", dimShown());
        assertTrue("码显示期间不清常亮", keepOnFlag());
    }

    @Test
    public void releasedPageIsWokenByQrShow() {
        idle(WaitingAwake.HOLD_MS);
        assertFalse("闲置满 2 小时放手", keepOnFlag());
        show("sid0000a");
        idle(0);
        assertTrue("码来了重新常亮", keepOnFlag());
        assertFalse(dimShown());
    }
}
