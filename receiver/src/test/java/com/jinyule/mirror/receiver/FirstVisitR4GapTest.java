package com.jinyule.mirror.receiver;

import static com.jinyule.mirror.receiver.FirstVisitHubTest.ROUND_A;
import static com.jinyule.mirror.receiver.FirstVisitHubTest.ROUND_C;
import static org.junit.Assert.*;

import android.content.Intent;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;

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
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** A15：没有待接管者时，清理线程的快慢不能改变离开后的同轮重试结果。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class FirstVisitR4GapTest {
    private enum Path { HOME, SAVER, FAILED_RETRY, WITHDRAWN }

    private final FirstVisitHubTest hub = new FirstVisitHubTest();
    private FirstVisitHubTest.Handoff visit;
    private Session a;
    private ActivityController<PlayerActivity> ui;
    private final List<String> launches = new ArrayList<String>();
    private final MirrorService service = new MirrorService() {
        @Override public String getPackageName() { return "com.jinyule.mirror.receiver"; }
        @Override public void startActivity(Intent intent) {
            launches.add(intent.getComponent().getClassName());
        }
        @Override public void onSessionEnded(Session s, EndReason reason) {}
    };

    @Before public void setUp() throws Exception {
        hub.setUp();
        // Hub 重置了请求轮次，确认页的拉起限频也不能沿用上条测试的同号轮次。
        ReflectionHelpers.setStaticField(FirstVisitActivity.class, "launchedCycle", -1);
        visit = hub.startWithUnreadAck();
        ShadowLooper.idleMainLooper();
        a = MirrorHub.current();
        ui = Robolectric.buildActivity(PlayerActivity.class).create().start().resume();
        assertFalse(ui.get().isFinishing());
        MirrorHub.addListener(service);
    }

    @After public void tearDown() throws Exception {
        MirrorHub.removeListener(service);
        if (ui != null) ui.destroy();
        ReflectionHelpers.setStaticField(FirstVisitActivity.class, "launchedCycle", -1);
        hub.tearDown();
    }

    private void leave(Path path) {
        assertTrue(a.isClosed());
        assertTrue(a.endReason().isDisconnect());
        assertFalse(a.phoneHeard);
        assertTrue(MirrorHub.hasSessionForExit(a));
        if (path == Path.SAVER) {
            PlayerStaleStopTest.screenSaver(false);
            ShadowLooper.idleMainLooper(LeavePolicy.WATCH_INTERVAL_MS, TimeUnit.MILLISECONDS);
        } else {
            ui.pause().stop();
        }
        assertTrue(ui.get().isFinishing());
        assertFalse(MirrorHub.hasSessionForExit(a));
        assertFalse(a.byeWritten());
    }

    private void checkExit(Path path, boolean delayCleanup) throws Exception {
        if (path == Path.SAVER) {
            PlayerStaleStopTest.screenSaver(true);
            ui.pause().stop();
            assertFalse(ui.get().isFinishing());
        }
        if (path == Path.FAILED_RETRY) visit.failSameRoundBeforeDisconnect();
        if (path == Path.WITHDRAWN) hub.withdraw(ROUND_A);

        if (delayCleanup) {
            // 只阻塞 AudioPipeline.stop 的队列唤醒，Hub 锁保持可用。
            Object queue = ReflectionHelpers.getField(a.audio, "queue");
            synchronized (queue) {
                visit.dropSocket();
                long until = System.currentTimeMillis() + 3000;
                while (!a.isClosed() && System.currentTimeMillis() < until) Thread.sleep(5);
                assertSame(a, MirrorHub.current());
                leave(path);
            }
            visit.awaitCleanup();
        } else {
            visit.awaitCleanup();
            leave(path);
        }

        boolean withdrawn = path == Path.WITHDRAWN;
        assertEquals(0, MirrorHub.rememberedPhones());
        assertEquals(!withdrawn, MirrorHub.hasExitDeniedForTest(a.deviceId, a.remoteIp()));
        KeyValues ack = visit.retry(withdrawn ? ROUND_C : ROUND_A);
        ShadowLooper.idleMainLooper();
        assertFalse(MirrorHub.hasExitDeniedForTest(a.deviceId, a.remoteIp()));
        assertEquals(withdrawn, MirrorHub.firstVisitPrompt().visible);
        if (withdrawn) {
            assertEquals(Protocol.REASON_NEED_CONFIRM, ack.get("reason", ""));
            assertEquals(Collections.singletonList(FirstVisitActivity.class.getName()), launches);
            return;
        }
        assertEquals(Protocol.REASON_DENIED, ack.get("reason", ""));
        assertTrue(ProtocolFields.denial(ack).isIdle());
        assertTrue(launches.toString(), launches.isEmpty());
        Session next = visit.scanAgain();
        ShadowLooper.idleMainLooper();
        assertNotNull(next);
        assertSame(next, MirrorHub.current());
        assertTrue(MirrorHub.hasSessionForExit(next));
        assertFalse(MirrorHub.hasSessionForExit(a));
        assertEquals(Collections.singletonList(PlayerActivity.class.getName()), launches);
    }

    @Test public void homeAfterLostADelayed() throws Exception { checkExit(Path.HOME, true); }
    @Test public void homeEarlyFresh() throws Exception { checkExit(Path.HOME, false); }
    @Test public void saverDelayed() throws Exception { checkExit(Path.SAVER, true); }
    @Test public void saverEarlyFresh() throws Exception { checkExit(Path.SAVER, false); }
    @Test public void failedFirstDelayed() throws Exception { checkExit(Path.FAILED_RETRY, true); }
    @Test public void failedFirstEarlyFresh() throws Exception { checkExit(Path.FAILED_RETRY, false); }
    @Test public void withdrawalDelayed() throws Exception { checkExit(Path.WITHDRAWN, true); }
    @Test public void withdrawalEarly() throws Exception { checkExit(Path.WITHDRAWN, false); }
}
