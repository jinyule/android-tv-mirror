package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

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

import java.util.concurrent.TimeUnit;

/** 同机接管期间用真正的播放页走到 onStop，覆盖新旧握手与清理回调的先后。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class FirstVisitRealHomeTest {
    private final FirstVisitHubTest hub = new FirstVisitHubTest();
    private FirstVisitHubTest.Handoff handoff;
    private ActivityController<PlayerActivity> ui;

    @Before public void setUp() throws Exception {
        hub.setUp();
        handoff = hub.new Handoff();
        ShadowLooper.idleMainLooper();
        ui = Robolectric.buildActivity(PlayerActivity.class).create().start().resume();
        assertFalse(ui.get().isFinishing());
        handoff.admit();
    }

    @After public void tearDown() throws Exception {
        if (ui != null) ui.destroy();
        hub.tearDown();
    }

    @Test public void homeAfterCleanup() throws Exception {
        handoff.ack();
        handoff.awaitCleanup();
        ui.pause().stop();
        assertTrue(ui.get().isFinishing());
        handoff.assertExitStopsActivation();
    }

    @Test public void homeBeforeCleanup() throws Exception {
        handoff.ack();
        ui.pause().stop();
        assertTrue(ui.get().isFinishing());
        handoff.assertExitStopsActivation();
        handoff.awaitCleanup();
    }

    @Test public void queuedStartDoesNotReopenPlayerAfterExit() throws Exception {
        Session shown = MirrorHub.current();
        handoff.ack();
        handoff.awaitCleanup();
        handoff.activate();
        // B 已经启动，主线程尚未收到启动通知。保留监听者直到消息出队，检查通知没有送达。
        MirrorHub.onTvExit();
        ShadowLooper.idleMainLooper();
        assertSame(shown, ReflectionHelpers.getField(ui.get(), "shown"));
        ui.pause().stop();
    }

    @Test public void saverEndsWhileWaitingForActivation() throws Exception {
        handoff.ack();
        handoff.awaitCleanup();
        PlayerStaleStopTest.screenSaver(true);
        ui.pause().stop();
        ShadowLooper.idleMainLooper(LeavePolicy.WATCH_INTERVAL_MS, TimeUnit.MILLISECONDS);
        assertFalse(ui.get().isFinishing());
        PlayerStaleStopTest.screenSaver(false);
        ShadowLooper.idleMainLooper(LeavePolicy.WATCH_INTERVAL_MS, TimeUnit.MILLISECONDS);
        assertTrue(ui.get().isFinishing());
        handoff.assertExitStopsActivation();
    }

    private void lostAck(boolean withdrawn) throws Exception {
        synchronized (MirrorHub.class) {
            handoff.disconnect();
            handoff.loseAck();
            if (withdrawn) handoff.withdrawRetry();
            ui.pause().stop();
            assertTrue(ui.get().isFinishing());
            handoff.cancel();
        }
        handoff.assertRetryAfterExit(withdrawn);
    }

    @Test public void lostAckThenHome() throws Exception {
        lostAck(false);
    }

    @Test public void withdrawnAckThenHome() throws Exception {
        lostAck(true);
    }
}
