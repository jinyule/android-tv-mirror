package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import android.os.SystemClock;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * DAY2 新问题 B：帮你点开始配对后镜投被 force-stop，下次进程起来会恢复会话（WAITING）并重新挂常驻的「填配对码」通知，
 * 挂到 10 分钟窗口到期。修：帮你点开的会话记下来，恢复时帮你点已不在进行就直接结束、撤通知；用户自己（第 3 步、通知）
 * 开的会话照旧恢复。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class AdbPairingAssistRestoreTest {
    private static final String PREFS = "adb_pairing_session";

    private Context ctx;
    private AdbPairingCoordinator c;
    private Runnable restoreKeys;

    /** 后台寻找：什么都找不到，慢一点别空转。 */
    private static final AdbServiceFinder NOTHING = new AdbServiceFinder() {
        @Override
        public List<Integer> findPorts(String serviceType, long timeoutMs) throws InterruptedException {
            Thread.sleep(20);
            return Collections.emptyList();
        }
    };

    @Before public void setUp() {
        ctx = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
        AdbPairingCoordinator.finderOverride = NOTHING;
        AdbPairingCoordinator.wifiProbe = app -> true;
        VdBuiltin.get(ctx);
        restoreKeys = AdbSeamAccess.useMemoryKeys(new AdbSeamAccess.MemKeys());
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit();
    }

    @After public void tearDown() throws InterruptedException {
        if (c != null) {
            c.end();
            restored(c);
        }
        AdbPairingCoordinator.finderOverride = null;
        AdbPairingCoordinator.wifiProbe = WirelessDebugSwitch::onWifi;
        restoreKeys.run();
        AdbSeamAccess.dropCoordinator();
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit();
    }

    /** 修前：会话#n WAITING 原样恢复，通知 4401 又挂出来。 */
    @Test public void assistSessionLeftByKilledProcessIsEndedOnRestore() throws InterruptedException {
        AdbPairingSession waiting = seedWaiting(true);

        c = AdbSeamAccess.freshCoordinator(ctx);
        restored(c);

        assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
        assertEquals(waiting.id, c.session().id);
        assertNull("常驻的填码通知要撤掉", notification());
        Map<String, ?> saved = prefs().getAll();
        assertEquals("IDLE", saved.get("phase"));
        assertFalse(saved.containsKey(AdbPairingCoordinator.ASSIST_KEY));
    }

    /** 用户自己开的会话（没有帮你点的记号）照旧恢复、照旧挂通知。 */
    @Test public void userSessionIsRestoredAsBefore() throws InterruptedException {
        AdbPairingSession waiting = seedWaiting(false);

        c = AdbSeamAccess.freshCoordinator(ctx);
        restored(c);

        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertEquals(waiting.id, c.session().id);
        assertNotNull(notification());
    }

    /** 记号跟着帮你点走：帮你点开会话时记下，帮你点结束（交回手动）、用户自己再点开始都清掉。 */
    @Test public void markerFollowsAssist() throws InterruptedException {
        c = AdbSeamAccess.freshCoordinator(ctx);
        restored(c);

        c.beginForAssist();
        restored(c);
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertEquals(Integer.toString(c.session().id), prefs().getAll().get(AdbPairingCoordinator.ASSIST_KEY));

        // 帮你点没点成交回手动：会话还开着，记号清掉
        c.assistEnded();
        restored(c);
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertFalse(prefs().getAll().containsKey(AdbPairingCoordinator.ASSIST_KEY));

        // 用户自己开着会话时帮你点接着用：会话还是用户的，不记
        c.beginForAssist();
        restored(c);
        assertFalse(prefs().getAll().containsKey(AdbPairingCoordinator.ASSIST_KEY));

        // 帮你点开的会话，用户自己又点了开始：归用户
        c.end();
        restored(c);
        c.beginForAssist();
        restored(c);
        assertTrue(prefs().getAll().containsKey(AdbPairingCoordinator.ASSIST_KEY));
        c.begin();
        restored(c);
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertFalse(prefs().getAll().containsKey(AdbPairingCoordinator.ASSIST_KEY));

        // 会话结束后不留记号
        c.beginForAssist();
        c.end();
        restored(c);
        assertFalse(prefs().getAll().containsKey(AdbPairingCoordinator.ASSIST_KEY));
    }

    @Test public void orphanedAssistOnlyForOpenCodeSessionsWithMatchingId() {
        AdbPairingSession.Clock now = clock();
        AdbPairingSession w = AdbPairingSession.NONE.begin(now, true, AdbPairingNotifCheck.Result.OK);
        assertTrue(AdbPairingCoordinator.orphanedAssist(w, w, w.id));
        // 没有记号 / 记的是别的会话
        assertFalse(AdbPairingCoordinator.orphanedAssist(w, w, 0));
        assertFalse(AdbPairingCoordinator.orphanedAssist(w, w, w.id + 1));
        // 中途被杀但这次已配上：照常接着准备
        AdbPairingSession preparing = w.submitted(now, true).interrupted(now, true);
        assertEquals(AdbPairingSession.Phase.PREPARING, preparing.phase);
        assertFalse(AdbPairingCoordinator.orphanedAssist(w, preparing, w.id));
        // 已经结束的会话不用管
        AdbPairingSession ended = w.cancel(now);
        assertFalse(AdbPairingCoordinator.orphanedAssist(ended, ended, w.id));
    }

    // —— 工具 ——

    private AdbPairingSession seedWaiting(boolean assist) {
        AdbPairingSession s = AdbPairingSession.NONE.begin(clock(), true, AdbPairingNotifCheck.Result.OK);
        assertEquals(AdbPairingSession.Phase.WAITING, s.phase);
        SharedPreferences.Editor e = prefs().edit().clear();
        for (Map.Entry<String, String> kv : s.toMap().entrySet()) e.putString(kv.getKey(), kv.getValue());
        if (assist) e.putString(AdbPairingCoordinator.ASSIST_KEY, Integer.toString(s.id));
        assertTrue(e.commit());
        return s;
    }

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private android.app.Notification notification() {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        return Shadows.shadowOf(nm).getNotification(AdbPairingNotifier.ID);
    }

    private static AdbPairingSession.Clock clock() {
        return new AdbPairingSession.Clock(SystemClock.elapsedRealtime(), System.currentTimeMillis());
    }

    /** 等配对线程把之前排的事做完（含读回），再推进各个 looper。 */
    private static void restored(AdbPairingCoordinator c) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        c.whenRestored(done::countDown);
        long end = System.currentTimeMillis() + 5_000;
        while (done.getCount() > 0 && System.currentTimeMillis() < end) {
            ShadowLooper.idleMainLooper();
            Thread.sleep(5);
        }
        assertTrue("配对线程没跑完", done.await(1, TimeUnit.MILLISECONDS));
        for (Looper l : ShadowLooper.getAllLoopers()) Shadows.shadowOf(l).idle();
    }
}
