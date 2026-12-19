package com.local.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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

        // 没有会话时在通知里填了不是 6 位的：开一个会话、原地提示
        assertNull(c.submit("12", null, null, true));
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

        // 页面回来：窗口重新计时
        long before = c.session().until;
        c.touch();
        assertTrue(c.session().until >= before);

        // 会话中锁屏（POC 第二段：锁屏时系统关掉配对码弹框）：协调者收到 ACTION_SCREEN_OFF，记下来并持久化
        ctx.sendBroadcast(new Intent(Intent.ACTION_SCREEN_OFF));
        for (Looper l : ShadowLooper.getAllLoopers()) org.robolectric.Shadows.shadowOf(l).idle();
        assertTrue(c.session().locked);
        assertEquals("1", ctx.getSharedPreferences("adb_pairing_session", Context.MODE_PRIVATE).getAll().get("locked"));

        // 「不配了」
        c.end();
        assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
        assertNull(org.robolectric.Shadows.shadowOf(nm).getNotification(AdbPairingNotifier.ID));
        assertEquals(VdBuiltinSnapshot.PairSession.NONE,
                awaitSnapshot(ctx, x -> x.pairSession == VdBuiltinSnapshot.PairSession.NONE).pairSession);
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
