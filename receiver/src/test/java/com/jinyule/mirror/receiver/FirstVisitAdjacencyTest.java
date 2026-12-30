package com.jinyule.mirror.receiver;

import static com.jinyule.mirror.receiver.FirstVisitHubTest.ROUND_A;
import static com.jinyule.mirror.receiver.FirstVisitHubTest.ROUND_B;
import static org.junit.Assert.*;

import android.content.Intent;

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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Hub 清理、接管与主线程收消息之间离开。用真实服务的启动逻辑，只截获 Intent，不开监听端口。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class FirstVisitAdjacencyTest {
    private final FirstVisitHubTest hub = new FirstVisitHubTest();
    private FirstVisitHubTest.Handoff handoff;
    private ActivityController<PlayerActivity> ui;
    private Session shown;
    private PlayerModel model;
    private final List<Intent> starts = new ArrayList<Intent>();
    private final MirrorService service = new MirrorService() {
        @Override public String getPackageName() { return "com.jinyule.mirror.receiver"; }
        @Override public void startActivity(Intent intent) {
            assertFalse(Thread.holdsLock(MirrorHub.class));
            starts.add(intent);
        }
        @Override public void onSessionEnded(Session s, EndReason reason) {}
        @Override public void onTakeoverPrompt(String name) {}
    };

    @Before public void setUp() throws Exception {
        hub.setUp();
        handoff = hub.new Handoff();
        ShadowLooper.idleMainLooper();
        shown = MirrorHub.current();
        ui = Robolectric.buildActivity(PlayerActivity.class).create().start().resume();
        assertFalse(ui.get().isFinishing());
        model = ReflectionHelpers.getField(ui.get(), "model");
        MirrorHub.addListener(service);
    }

    @After public void tearDown() throws Exception {
        MirrorHub.removeListener(service);
        if (ui != null) ui.destroy();
        hub.tearDown();
    }

    private void deliverEndCard() throws Exception {
        // current 已清空，清理线程可能还没来得及把结束消息入队。
        long until = System.currentTimeMillis() + 3000;
        while (!model.endCard() && System.currentTimeMillis() < until) {
            ShadowLooper.idleMainLooper();
            if (!model.endCard()) Thread.sleep(5);
        }
        assertTrue(model.endCard());
    }

    private void home(boolean endCard) throws Exception {
        if (endCard) deliverEndCard();
        assertEquals(endCard, model.endCard());
        assertSame(shown, ReflectionHelpers.getField(ui.get(), "shown"));
        assertNull(MirrorHub.current());
        ui.pause().stop();
        assertTrue(ui.get().isFinishing());
        assertFalse(MirrorHub.hasSessionForExit(shown));
    }

    private void assertNoStart() {
        ShadowLooper.idleMainLooper();
        assertNull(MirrorHub.current());
        assertTrue(starts.toString(), starts.isEmpty());
    }

    private void pendingAtHome(String tag, boolean endCard) throws Exception {
        handoff.awaitCleanup();
        handoff.admit(tag);
        handoff.ack();
        home(endCard);
        handoff.assertExitStopsActivation();
        assertNoStart();
    }

    @Test public void homeCleanFirst() throws Exception {
        pendingAtHome(ROUND_B, false);
    }

    @Test public void sameCleanFirst() throws Exception {
        pendingAtHome(ROUND_A, false);
    }

    @Test public void homeAfterEndCard() throws Exception {
        pendingAtHome(ROUND_B, true);
    }

    @Test public void activeRetryBeforeEndCardDismissal() throws Exception {
        handoff.awaitCleanup();
        deliverEndCard();
        handoff.admit();
        handoff.ack();
        handoff.activate();
        Session retry = MirrorHub.current();
        assertTrue(model.endCard());
        ui.pause().stop();
        assertTrue(retry.isClosed());
        handoff.endRetry(false);
        assertNoStart();
    }

    @Test public void homeControl() throws Exception {
        handoff.admit();
        handoff.awaitCleanup();
        handoff.ack();
        home(false);
        handoff.assertExitStopsActivation();
        assertNoStart();
    }

    private void saver(boolean cleanFirst) throws Exception {
        PlayerStaleStopTest.screenSaver(true);
        ui.pause().stop();
        if (cleanFirst) handoff.awaitCleanup();
        handoff.admit();
        if (!cleanFirst) handoff.awaitCleanup();
        handoff.ack();
        ShadowLooper.idleMainLooper(LeavePolicy.WATCH_INTERVAL_MS, TimeUnit.MILLISECONDS);
        assertFalse(ui.get().isFinishing());
        assertTrue(MirrorHub.hasSessionForExit(shown));
        PlayerStaleStopTest.screenSaver(false);
        ShadowLooper.idleMainLooper(LeavePolicy.WATCH_INTERVAL_MS, TimeUnit.MILLISECONDS);
        assertTrue(ui.get().isFinishing());
        handoff.assertExitStopsActivation();
        assertNoStart();
    }

    @Test public void saverCleanFirst() throws Exception {
        saver(true);
    }

    @Test public void saverControl() throws Exception {
        saver(false);
    }

    private void refundBeforeHome(boolean endCard) throws Exception {
        handoff.admit();
        handoff.awaitCleanup();
        handoff.loseAck();
        handoff.cancel();
        home(endCard);
        handoff.assertDeniedOnce(ROUND_B);
        assertNoStart();
    }

    @Test public void failedBeforeStop() throws Exception {
        refundBeforeHome(false);
    }

    @Test public void failedBeforeStopAfterEndCard() throws Exception {
        refundBeforeHome(true);
    }

    @Test public void homeAfterLostA() throws Exception {
        handoff.awaitCleanup();
        home(false);
        handoff.assertDeniedOnce(ROUND_A);
        assertNoStart();
    }

    private void queueStart() throws Exception {
        handoff.admit();
        handoff.awaitCleanup();
        handoff.ack();
        handoff.activate();
    }

    @Test public void homeChain() throws Exception {
        queueStart();
        handoff.endRetry(true); // C 已经接管 B，页面还显示 A
        home(false);
        handoff.assertExitStopsActivation();
        assertNoStart();
    }

    @Test public void endedBeforeDelivery() throws Exception {
        queueStart();
        handoff.endRetry(false);
        home(false);
        assertNoStart();
    }

    @Test public void endedBeforeDeliveryWithoutHome() throws Exception {
        queueStart();
        handoff.endRetry(false);
        assertNoStart(); // 没有退出代次变化，单靠代次不能挡住已结束的 B
        assertTrue(MirrorHub.hasSessionForExit(shown));
        ui.pause().stop();
    }

    @Test public void closedButStillCurrentWhenStartDequeued() throws Exception {
        queueStart();
        synchronized (MirrorHub.class) {
            Session retry = MirrorHub.current();
            retry.close(EndReason.connectionError("B 断线"), false);
            ShadowLooper.idleMainLooper();
            assertSame(retry, MirrorHub.current());
            assertTrue(starts.isEmpty());
        }
        handoff.endRetry(false);
        ui.pause().stop();
    }

    @Test public void nextCastStartsOnceAfterExit() throws Exception {
        handoff.awaitCleanup();
        home(false);
        handoff.assertDeniedOnce(ROUND_A);
        Session next = handoff.scanAgain();
        assertNotNull(next);
        ShadowLooper.idleMainLooper();
        assertFalse(MirrorHub.hasSessionForExit(shown));
        assertTrue(MirrorHub.hasSessionForExit(next));
        assertSame(next, MirrorHub.current());
        assertEquals(1, starts.size());
        assertEquals(PlayerActivity.class.getName(), starts.get(0).getComponent().getClassName());
    }
}
