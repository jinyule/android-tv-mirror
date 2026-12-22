package com.local.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;

import com.local.mirror.sender.CopyPairNotif;
import com.local.mirror.sender.vd.builtin.VdBuiltin;
import com.local.mirror.sender.vd.builtin.VdBuiltinSnapshot;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 协调者在真框架上的冒烟（Robolectric）：入口只建一份并接进引擎、填错格式时通知原地提示并持久化、「不配了」撤掉通知、
 * 频道按规格建好。找配对端口和真配对要真机（见报告「真机待确认」）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class AdbPairingCoordinatorAndroidTest {
    @Test public void singleInstanceWiredIntoEngineAndBadFormatFlow() throws Exception {
        Context ctx = RuntimeEnvironment.getApplication();
        // 引擎入口第一次起来时反射调 install；之后 get 拿到的是同一份
        VdBuiltin.get(ctx);
        AdbPairingCoordinator c = AdbPairingCoordinator.get(ctx);
        assertSame(c, AdbPairingCoordinator.install(ctx));
        assertSame(c, AdbPairingCoordinator.get(ctx));

        // 没有会话时在通知里填了不是 6 位的：开一个会话、原地提示（主线程上调：转到配对线程做，检视 A7）
        assertNull(c.submit("12", null, null, true));
        idleAll();
        AdbPairingSession s = c.session();
        assertEquals(AdbPairingSession.Phase.WAITING, s.phase);
        assertEquals(AdbPairingFailure.BAD_FORMAT, s.failure);
        Map<String, ?> saved = ctx.getSharedPreferences("adb_pairing_session", Context.MODE_PRIVATE).getAll();
        assertEquals("WAITING", saved.get("phase"));
        assertEquals("BAD_FORMAT", saved.get("failure"));

        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        Notification n = org.robolectric.Shadows.shadowOf(nm).getNotification(AdbPairingNotifier.ID);
        assertNotNull(n);
        assertEquals(CopyPairNotif.N_PAIR_QUIET_TITLE, n.extras.getCharSequence(Notification.EXTRA_TITLE).toString());
        assertEquals(CopyPairNotif.N_PAIR_BAD_FORMAT, n.extras.getCharSequence(Notification.EXTRA_TEXT).toString());
        assertEquals(2, n.actions.length);
        assertEquals(CopyPairNotif.N_PAIR_ACTION, n.actions[0].title.toString());
        assertNotNull(n.actions[0].getRemoteInputs());
        assertEquals(CopyPairNotif.N_PAIR_CANCEL, n.actions[1].title.toString());
        assertEquals("pairing_code", n.getChannelId());
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel("pairing_code").getImportance());

        // 回报给了引擎
        VdBuiltinSnapshot snap = awaitSnapshot(ctx, x -> x.pairSession == VdBuiltinSnapshot.PairSession.WAITING);
        assertEquals(VdBuiltinSnapshot.PairSession.WAITING, snap.pairSession);
        assertEquals(VdBuiltinSnapshot.PairError.BAD_FORMAT, snap.pairError);

        // 页面回来：窗口重新计时；通知内容没变也悄悄重发，系统按新的剩余时间撤（检视 M4）
        long before = c.session().until;
        ShadowLooper.idleMainLooper(5, TimeUnit.MINUTES);
        c.touch();
        idleAll();
        assertTrue(c.session().until >= before + 5 * 60_000L);
        Notification extended = org.robolectric.Shadows.shadowOf(nm).getNotification(AdbPairingNotifier.ID);
        assertNotSame(n, extended);
        long left = c.session().windowLeft(android.os.SystemClock.elapsedRealtime());
        assertTrue(extended.getTimeoutAfter() > 9 * 60_000L && extended.getTimeoutAfter() <= left);

        // 会话中锁屏（POC 第二段：锁屏时系统关掉配对码弹框）：协调者收到 ACTION_SCREEN_OFF，记下来并持久化
        ctx.sendBroadcast(new Intent(Intent.ACTION_SCREEN_OFF));
        idleAll();
        assertTrue(c.session().locked);
        assertEquals("1", ctx.getSharedPreferences("adb_pairing_session", Context.MODE_PRIVATE).getAll().get("locked"));

        // 「不配了」
        c.end();
        idleAll();
        assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
        assertNull(org.robolectric.Shadows.shadowOf(nm).getNotification(AdbPairingNotifier.ID));
        assertEquals(VdBuiltinSnapshot.PairSession.NONE,
                awaitSnapshot(ctx, x -> x.pairSession == VdBuiltinSnapshot.PairSession.NONE).pairSession);
        // 检视 m1：没开始成的结果（Robolectric 里没连 Wi‑Fi → P6）在进程里放满 10 分钟就清掉
        c.begin();
        idleAll();
        assertEquals(AdbPairingSession.Phase.FAILED, c.session().phase);
        ShadowLooper.idleMainLooper(AdbPairingCoordinator.RESULT_KEEP_MS - 60_000L, TimeUnit.MILLISECONDS);
        idleAll();
        assertEquals(AdbPairingSession.Phase.FAILED, c.session().phase);
        ShadowLooper.idleMainLooper(61_000L, TimeUnit.MILLISECONDS);
        idleAll();
        assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);

        lateResultAfterUnpairIsDropped(ctx, c);
    }

    /**
     * 检视 A6：填码后配对还在途时解除配对，晚到的结果丢掉（会话不会被写回「等填码 / 没配上」，也不写已配对标记）。
     * 拿钥匙那一步卡住来模拟「在途」。
     */
    private static void lateResultAfterUnpairIsDropped(Context ctx, AdbPairingCoordinator c) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AdbPairingCoordinator.PairingKeys old = AdbPairingCoordinator.pairingKeys;
        AdbPairingCoordinator.pairingKeys = app -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new java.io.IOException("模拟：钥匙准备失败");
        };
        try {
            Future<Boolean>[] job = new Future[1];
            // 从后台线程填码（同填码广播）：当场开始配对
            Thread t = new Thread(() -> job[0] = c.submit("123456", null, null, true));
            t.start();
            t.join();
            assertNotNull(job[0]);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertEquals(AdbPairingSession.Phase.PAIRING, c.session().phase);
            int id = c.session().id;
            int gen = c.pairGen();

            // 解除做完（这里没有 forget）由调用方结束「解除中」（集成复检 F9）
            Thread u = new Thread(() -> c.onUnpaired().close());
            u.start();
            u.join();
            assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);

            // 解除配对取消了在途的配对；配对线程随后报上来的结果代次对不上，丢掉
            release.countDown();
            assertThrows(CancellationException.class, () -> job[0].get(5, TimeUnit.SECONDS));
            Thread.sleep(200);
            idleAll();
            assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
            assertEquals(id, c.session().id);
            assertNull(c.session().failure);
            assertFalse(AndroidAdb.paired(ctx));
            // 晚到的「成功」（对方认下了钥匙，但这期间解除了配对）：也丢掉，不把已配对标记写回来
            AdbPairingCoordinator.Fallback.Result ok = new AdbPairingCoordinator.Fallback.Result(
                    AdbPairingCoordinator.Fallback.Kind.SUCCESS, 40001, null, java.util.Collections.singletonList(40001), false);
            assertFalse(c.onPairResult(id, gen, null, ok, android.os.SystemClock.elapsedRealtime(), false));
            idleAll();
            assertFalse(AndroidAdb.paired(ctx));
            assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
        } finally {
            AdbPairingCoordinator.pairingKeys = old;
        }
    }

    /**
     * 推进各个 looper，并等协调者把手上这次改状态做完：它先发布会话，再在同一把锁里存盘、换通知，只看到新阶段就去读存盘，
     * 电脑忙时会读到空的（和 AdbQrCoordinatorAndroidTest.settled 一样）。
     */
    private static void idleAll() {
        for (Looper l : ShadowLooper.getAllLoopers()) org.robolectric.Shadows.shadowOf(l).idle();
        AdbPairingCoordinator c = AdbPairingCoordinator.get(RuntimeEnvironment.getApplication());
        synchronized (c) {
            c.session(); // 只为等锁放开
        }
        for (Looper l : ShadowLooper.getAllLoopers()) org.robolectric.Shadows.shadowOf(l).idle();
    }

    /** 引擎快照在自己的线程上拼（集成检视 A7）：推进各个 looper，等到条件成立或 2 秒。 */
    private static VdBuiltinSnapshot awaitSnapshot(Context ctx, java.util.function.Predicate<VdBuiltinSnapshot> ok)
            throws InterruptedException {
        long end = System.currentTimeMillis() + 2_000;
        VdBuiltinSnapshot s = VdBuiltin.get(ctx).snapshot();
        while (!ok.test(s) && System.currentTimeMillis() < end) {
            ShadowLooper.idleMainLooper();
            Thread.sleep(10);
            s = VdBuiltin.get(ctx).snapshot();
        }
        return s;
    }
}
