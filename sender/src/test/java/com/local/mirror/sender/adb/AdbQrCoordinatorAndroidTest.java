package com.local.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;

import com.local.mirror.proto.Protocol;
import com.local.mirror.sender.CopyPairNotif;
import com.local.mirror.sender.vd.builtin.VdBuiltin;
import com.local.mirror.sender.vd.builtin.VdBuiltinActions;
import com.local.mirror.sender.vd.builtin.VdBuiltinSnapshot;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 二维码配对的协调者（Robolectric；DESIGN-qr-pairing §5.2、§6、§8.1）：假电视、假 mDNS，逐个验撤销时序——
 * 配好、超时作废、用户取消、手机断开（进程被杀后补发 / 连接断了）、电视切页、改用配对码；每一种都要
 * 电视上的码撤掉（发 hide 或连接关掉）、N11 同时撤 / 换掉、密码清零。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class AdbQrCoordinatorAndroidTest {
    /** 假电视：记下 show / hide，以及 hide 那一刻通知栏上是什么（验证「先 hide 再换通知」）。 */
    static final class FakeTv implements QrDisplay {
        final List<String> hides = new CopyOnWriteArrayList<>();
        final List<String> titleAtHide = new CopyOnWriteArrayList<>();
        volatile Events events;
        volatile String qr;
        volatile long ttlMs;
        volatile boolean closed;
        volatile String sid;

        @Override
        public void show(String sid, String phoneId, String phoneName, String qr, long ttlMs, Events ev) {
            this.sid = sid;
            this.qr = qr;
            this.ttlMs = ttlMs;
            this.events = ev;
        }

        @Override
        public void hide(String why) {
            titleAtHide.add(String.valueOf(currentTitle()));
            hides.add(why);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    static final class FakeTvs implements QrDisplay.Factory {
        final List<FakeTv> opened = new CopyOnWriteArrayList<>();
        final List<String> hideOnce = new CopyOnWriteArrayList<>();

        @Override
        public QrDisplay open(String host, int port) {
            FakeTv t = new FakeTv();
            opened.add(t);
            return t;
        }

        @Override
        public void hideOnce(String host, int port, String sid, String phoneId, String why) {
            hideOnce.add(sid + "/" + why);
        }

        FakeTv last() {
            return opened.get(opened.size() - 1);
        }
    }

    /** 假 mDNS：扫了码（{@link #scanned}）才找得到。 */
    static final class FakeFinder implements AdbServiceFinder {
        volatile Integer scanned;
        volatile String foreign;

        @Override
        public List<Integer> findPorts(String serviceType, long timeoutMs) {
            return Collections.emptyList();
        }

        @Override
        public List<Integer> findByName(String type, String name, long timeoutMs, OtherListener others)
                throws InterruptedException {
            String f = foreign;
            if (f != null && others != null) others.onOther(f);
            Integer p = scanned;
            if (p != null) return Collections.singletonList(p);
            Thread.sleep(20); // 真时间：别让后台寻找空转
            return Collections.emptyList();
        }
    }

    private static Context ctx;
    private FakeTvs tvs;
    private FakeFinder finder;
    private AdbPairingCoordinator c;
    private Runnable restoreKeys;
    private CountDownLatch keyRelease;

    @Before public void setUp() {
        ctx = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
        tvs = new FakeTvs();
        finder = new FakeFinder();
        AdbPairingCoordinator.qrDisplays = tvs;
        AdbPairingCoordinator.finderOverride = finder;
        AdbPairingCoordinator.wifiProbe = app -> true;
        VdBuiltin.get(ctx);
        restoreKeys = AdbSeamAccess.useMemoryKeys(new AdbSeamAccess.MemKeys());
        // 配对停在拿钥匙那一步（模拟「正在配对」）；放行后报失败
        keyRelease = new CountDownLatch(1);
        AdbPairingCoordinator.pairingKeys = app -> {
            try {
                keyRelease.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new java.io.IOException("模拟：钥匙准备失败");
        };
        c = AdbSeamAccess.freshCoordinator(ctx);
        idle();
    }

    @After public void tearDown() {
        keyRelease.countDown();
        if (c != null) c.end();
        idle();
        restoreKeys.run();
        AdbPairingCoordinator.qrDisplays = AdbQrTvLink.FACTORY;
        AdbPairingCoordinator.finderOverride = null;
        AdbPairingCoordinator.wifiProbe = WirelessDebugSwitch::onWifi;
        AdbSeamAccess.dropCoordinator();
    }

    private static VdBuiltinActions.QrTarget target() {
        return new VdBuiltinActions.QrTarget("10.0.0.96", 27183, "示例电视", "tv-1", "示例手机", "phone-1");
    }

    private static void idle() {
        AdbSeamAccess.idleAll();
    }

    private static Notification notification() {
        return Shadows.shadowOf(ctx.getSystemService(NotificationManager.class)).getNotification(AdbPairingNotifier.ID);
    }

    private static CharSequence currentTitle() {
        Notification n = notification();
        return n == null ? null : n.extras.getCharSequence(Notification.EXTRA_TITLE);
    }

    /** 开始 → 电视回「已显示」：会话 WAITING，N11 静静放好。 */
    private FakeTv showQr(long ttlMs) {
        // 从后台线程调（同引擎的配对线程）：当场做
        runOffMain(() -> c.beginQr(target()));
        assertEquals(String.valueOf(c.session()), AdbPairingSession.Phase.TV_PENDING, c.session().phase);
        assertNull("等电视显示时没有通知", notification());
        FakeTv tv = tvs.last();
        assertNotNull(tv.qr);
        assertTrue(tv.qr.startsWith("WIFI:T:ADB;S:" + AdbQrPayload.PREFIX));
        assertEquals("手机发的显示期一律 5 分钟", 300_000L, tv.ttlMs);
        assertTrue(c.qrPasswordHeld());
        runOffMain(() -> tv.events.onShown(ttlMs));
        idle();
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        return tv;
    }

    private static void runOffMain(Runnable r) {
        Thread t = new Thread(r);
        t.start();
        try {
            t.join(5_000);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    @Test public void shownPostsQuietN11AlignedToTvDeadline() {
        FakeTv tv = showQr(300_000L);
        Notification n = notification();
        assertNotNull(n);
        assertEquals(CopyPairNotif.N_PAIR_QR_TITLE, n.extras.getCharSequence(Notification.EXTRA_TITLE).toString());
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility);
        // 和电视同一个到点时刻：setTimeoutAfter ≈ 5 分钟（不滑动）
        assertTrue(n.getTimeoutAfter() > 299_000L && n.getTimeoutAfter() <= 300_000L);
        assertTrue("点正文是广播（我已扫码）", Shadows.shadowOf(n.contentIntent).isBroadcastIntent());
        assertEquals(AdbQrPairReceiver.ACTION_KICK, Shadows.shadowOf(n.contentIntent).getSavedIntent().getAction());
        assertEquals(2, n.actions.length);
        assertEquals(CopyPairNotif.N_PAIR_QR_TOCODE, n.actions[0].title.toString());
        assertEquals(CopyPairNotif.N_PAIR_CANCEL, n.actions[1].title.toString());
        // Intent 里没有秘密
        assertNull(Shadows.shadowOf(n.contentIntent).getSavedIntent().getExtras());
        // 回到页面不延长（二维码模式不滑动）
        long until = c.session().until;
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS);
        c.touch();
        idle();
        assertEquals(until, c.session().until);
        // 引擎快照带上了二维码字段
        VdBuiltinSnapshot snap = VdBuiltin.get(ctx).snapshot();
        assertEquals(VdBuiltinSnapshot.PairMode.QR, snap.pairMode);
        assertEquals(VdBuiltinSnapshot.PairSession.WAITING, snap.pairSession);
        assertEquals("示例电视", snap.qrTvName);
        assertEquals(c.session().qrDeadline(), snap.qrDeadline);
        assertTrue(tv.hides.isEmpty());
    }

    @Test public void pairedHidesFirstThenSwapsNoticeAndWipesPassword() throws Exception {
        FakeTv tv = showQr(300_000L);
        ShadowLooper.idleMainLooper(22, TimeUnit.SECONDS);
        finder.scanned = 40001;
        // 后台寻找找到自己的服务 → 正在配对（N6）
        for (int i = 0; i < 100 && c.session().phase != AdbPairingSession.Phase.PAIRING; i++) Thread.sleep(20);
        idle();
        assertEquals(AdbPairingSession.Phase.PAIRING, c.session().phase);
        assertEquals(CopyPairNotif.N_PAIR_WORKING, String.valueOf(currentTitle()));
        // 配对成功
        AdbIdentitySource.PairingKey key = AndroidAdb.pairingKey(AdbSeamAccess.appOf(c));
        assertTrue(AdbSeamAccess.deliverSuccess(c, c.session().id, AdbSeamAccess.pairGen(c), key));
        idle();
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
        assertEquals(Collections.singletonList(Protocol.PAIR_QR_WHY_PAIRED), tv.hides);
        assertEquals("先发 hide，再换通知", CopyPairNotif.N_PAIR_WORKING, tv.titleAtHide.get(0));
        assertEquals(CopyPairNotif.N_PAIR_PREPARING, String.valueOf(currentTitle()));
        assertFalse("配好即作废：密码清零", c.qrPasswordHeld());
        assertNull(c.qrLink());
    }

    @Test public void timeoutHidesAndCancelsN11AtTheSameDeadline() {
        FakeTv tv = showQr(300_000L);
        ShadowLooper.idleMainLooper(299, TimeUnit.SECONDS);
        idle();
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertNotNull(notification());
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        idle();
        assertEquals(AdbPairingSession.Phase.FAILED, c.session().phase);
        assertEquals(AdbPairingFailure.TIMEOUT, c.session().failure);
        assertEquals(Collections.singletonList(Protocol.PAIR_QR_WHY_TIMEOUT), tv.hides);
        assertNull("超时只撤 N11，不发新通知", notification());
        assertFalse(c.qrPasswordHeld());
        assertEquals(VdBuiltinSnapshot.PairError.TIMEOUT, VdBuiltin.get(ctx).snapshot().pairError);
    }

    @Test public void userCancelHidesAndCancelsN11() {
        FakeTv tv = showQr(300_000L);
        // 顶栏返回 / 通知「不配了」/ 解除配对都走 end()
        runOffMain(() -> c.end());
        idle();
        assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
        assertEquals(Collections.singletonList(Protocol.PAIR_QR_WHY_CANCEL), tv.hides);
        assertNull(notification());
        assertFalse(c.qrPasswordHeld());
        VdBuiltinSnapshot snap = VdBuiltin.get(ctx).snapshot();
        assertEquals(VdBuiltinSnapshot.PairSession.NONE, snap.pairSession);
        assertEquals(VdBuiltinSnapshot.PairMode.QR, snap.pairMode);
    }

    @Test public void tvLeftPageEndsSessionAndCancelsN11() {
        FakeTv tv = showQr(300_000L);
        runOffMain(() -> tv.events.onHidden(Protocol.PAIR_QR_WHY_LEFT));
        idle();
        assertEquals(AdbPairingSession.Phase.FAILED, c.session().phase);
        assertEquals(AdbPairingFailure.QR_TV_CLOSED, c.session().failure);
        assertTrue("电视已经撤了，不用再发 hide", tv.hides.isEmpty());
        assertTrue(tv.closed);
        assertNull(notification());
        assertFalse(c.qrPasswordHeld());
        assertEquals(VdBuiltinSnapshot.PairError.QR_TV_CLOSED, VdBuiltin.get(ctx).snapshot().pairError);
    }

    @Test public void phoneDisconnectLinkLostEndsSession() {
        FakeTv tv = showQr(300_000L);
        runOffMain(() -> tv.events.onFailed(QrDisplay.Failure.LOST));
        idle();
        assertEquals(AdbPairingFailure.QR_TV_CLOSED, c.session().failure);
        assertNull(notification());
        assertFalse(c.qrPasswordHeld());
    }

    @Test public void phoneLeftWifiHidesCancelAndCancelsN11() {
        FakeTv tv = showQr(300_000L);
        AdbPairingCoordinator.wifiProbe = app -> false;
        c.checkWifiForTest();
        idle();
        assertEquals(AdbPairingFailure.NO_WIFI, c.session().failure);
        assertEquals(Collections.singletonList(Protocol.PAIR_QR_WHY_CANCEL), tv.hides);
        assertFalse("N11 不再挂着", CopyPairNotif.N_PAIR_QR_TITLE.contentEquals(String.valueOf(currentTitle())));
        assertFalse(c.qrPasswordHeld());
    }

    @Test public void processKilledThenRestoredSendsHideOnceAndCancelsN11() throws Exception {
        FakeTv tv = showQr(300_000L);
        String sid = tv.sid;
        assertNotNull(notification());
        // 进程被杀：内存里的协调者没了，持久化的会话还在（没有密码）
        java.util.Map<String, ?> saved = ctx.getSharedPreferences("adb_pairing_session", Context.MODE_PRIVATE).getAll();
        assertEquals("WAITING", saved.get("phase"));
        for (Object v : saved.values()) assertFalse("落盘的字段里没有二维码内容", String.valueOf(v).contains("WIFI:"));
        AdbSeamAccess.dropCoordinator();
        c = AdbSeamAccess.freshCoordinator(ctx);
        idle();
        for (int i = 0; i < 100 && tvs.hideOnce.isEmpty(); i++) Thread.sleep(20);
        assertEquals(AdbPairingSession.Phase.FAILED, c.session().phase);
        assertEquals(AdbPairingFailure.QR_FAILED, c.session().failure);
        assertEquals(Collections.singletonList(sid + "/" + Protocol.PAIR_QR_WHY_FAILED), tvs.hideOnce);
        assertNull("重启后撤掉 N11（不补发 N12）", notification());
    }

    @Test public void tvRefusedOrOldTvFailsBeforeShowing() {
        runOffMain(() -> c.beginQr(target()));
        FakeTv tv = tvs.last();
        runOffMain(() -> tv.events.onRefused(Protocol.PAIR_QR_WHY_BUSY));
        idle();
        assertEquals(AdbPairingFailure.QR_TV_BUSY, c.session().failure);
        assertNull(notification());
        assertFalse(c.qrPasswordHeld());
        runOffMain(() -> c.beginQr(target()));
        FakeTv tv2 = tvs.last();
        runOffMain(() -> tv2.events.onFailed(QrDisplay.Failure.UNSUPPORTED));
        idle();
        assertEquals(AdbPairingFailure.QR_TV_UNSUPPORTED, c.session().failure);
        // 电视一直不回：8.5 秒兜底按连不上
        runOffMain(() -> c.beginQr(target()));
        FakeTv tv3 = tvs.last();
        ShadowLooper.idleMainLooper(9, TimeUnit.SECONDS);
        idle();
        assertEquals(AdbPairingFailure.QR_TV_UNREACHABLE, c.session().failure);
        assertTrue(tv3.hides.contains(Protocol.PAIR_QR_WHY_CANCEL));
    }

    @Test public void switchToCodeHidesFallbackAndPostsN1() {
        FakeTv tv = showQr(300_000L);
        runOffMain(() -> c.switchToCode());
        idle();
        assertEquals(Collections.singletonList(Protocol.PAIR_QR_WHY_FALLBACK), tv.hides);
        assertFalse(c.session().isQr());
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertEquals(CopyPairNotif.N_PAIR_QUIET_TITLE, String.valueOf(currentTitle()));
        assertFalse(c.qrPasswordHeld());
    }

    @Test public void kickNotFoundShowsRetryThenFoundStartsPairing() throws Exception {
        showQr(300_000L);
        List<Future<Boolean>> got = new ArrayList<>();
        runOffMain(() -> got.add(c.kickQr(new AdbPairingDeadline(android.os.SystemClock.elapsedRealtime() + AdbQrPairReceiver.HOLD_MS))));
        idle();
        assertNull(got.get(0));
        assertEquals(1, c.session().qr.kicks);
        Notification n = notification();
        assertEquals(CopyPairNotif.N_PAIR_QR_RETRY, n.extras.getCharSequence(Notification.EXTRA_TEXT).toString());
        finder.scanned = 40002;
        got.clear();
        runOffMain(() -> got.add(c.kickQr(new AdbPairingDeadline(android.os.SystemClock.elapsedRealtime() + AdbQrPairReceiver.HOLD_MS))));
        idle();
        assertEquals(AdbPairingSession.Phase.PAIRING, c.session().phase);
        assertNotNull(got.get(0));
    }

    @Test public void screenLockAndForeignServiceAreFlagsOnly() throws Exception {
        showQr(300_000L);
        finder.foreign = "studio-someoneelse";
        for (int i = 0; i < 100 && !c.session().qr.foreign; i++) Thread.sleep(20);
        assertTrue(c.session().qr.foreign);
        ctx.sendBroadcast(new android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF));
        idle();
        for (int i = 0; i < 50 && !c.session().locked; i++) {
            Thread.sleep(20);
            idle();
        }
        assertTrue(c.session().locked);
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertEquals(CopyPairNotif.N_PAIR_QR_LOCKED,
                notification().extras.getCharSequence(Notification.EXTRA_TEXT).toString());
        VdBuiltinSnapshot snap = VdBuiltin.get(ctx).snapshot();
        assertTrue(snap.qrForeign);
        assertTrue(snap.qrLocked);
    }

    // —— 今晚总集成接缝：二维码会话遇到「解除配对」（集成复检 F9 的解除中）和「停止」 ——

    /** 解除配对时二维码会话开着：电视撤码（cancel）、N11 撤掉、会话结束；解除做完之前再点二维码配对不连电视，做完才开始。 */
    @Test public void unpairEndsQrSessionAndDefersNewQrUntilForgotten() {
        FakeTv tv = showQr(300_000L);
        AdbPairingCoordinator.Unpairing[] h = new AdbPairingCoordinator.Unpairing[1];
        runOffMain(() -> h[0] = c.onUnpaired());
        idle();
        assertEquals(Collections.singletonList(Protocol.PAIR_QR_WHY_CANCEL), tv.hides);
        assertNull("N11 撤掉", notification());
        assertFalse(c.session().phase.open());
        assertFalse("解除时密码清零", c.qrPasswordHeld());
        assertTrue(c.unpairing());

        int opened = tvs.opened.size();
        runOffMain(() -> c.beginQr(target()));
        idle();
        assertTrue(c.qrDeferred());
        assertEquals("解除中不连电视出码", opened, tvs.opened.size());
        assertFalse(c.session().phase.open());

        // 解除做完（AndroidAdb.forget 之后）：接着开始推迟的那次
        AdbPairingCoordinator.onForgotten();
        idle();
        assertFalse(c.qrDeferred());
        assertEquals(opened + 1, tvs.opened.size());
        assertEquals(AdbPairingSession.Phase.TV_PENDING, c.session().phase);
        h[0].close();
    }

    /** 解除中点了二维码配对、又点了停止：推迟的不做了，引擎快照里乐观写上的「等电视」改回没有会话。 */
    @Test public void stopWhileQrDeferredDropsItAndClearsEngineSnapshot() throws Exception {
        AdbPairingCoordinator.Unpairing[] h = new AdbPairingCoordinator.Unpairing[1];
        runOffMain(() -> h[0] = c.onUnpaired());
        idle();
        int opened = tvs.opened.size();
        // 走引擎入口（界面就是这么调的）：快照马上是 TV_PENDING，配对线程上推迟
        VdBuiltin.get(ctx).beginQrPairing(target());
        for (int i = 0; i < 100 && !c.qrDeferred(); i++) Thread.sleep(20);
        assertTrue(c.qrDeferred());
        assertEquals(VdBuiltinSnapshot.PairSession.TV_PENDING, awaitSnapshot(VdBuiltinSnapshot.PairSession.TV_PENDING));

        runOffMain(c::end);
        idle();
        assertFalse(c.qrDeferred());
        assertEquals(VdBuiltinSnapshot.PairSession.NONE, awaitSnapshot(VdBuiltinSnapshot.PairSession.NONE));

        h[0].close();
        idle();
        assertEquals("停止以后解除做完也不再开始", opened, tvs.opened.size());
        assertFalse(c.session().phase.open());
    }

    /** 解除中先点二维码、再点配对码：只留最后一次（配对码），二维码不做。 */
    @Test public void laterCodeBeginReplacesDeferredQr() {
        AdbPairingCoordinator.Unpairing[] h = new AdbPairingCoordinator.Unpairing[1];
        runOffMain(() -> h[0] = c.onUnpaired());
        idle();
        int opened = tvs.opened.size();
        runOffMain(() -> c.beginQr(target()));
        assertTrue(c.qrDeferred());
        runOffMain(c::begin);
        assertFalse(c.qrDeferred());
        h[0].close();
        idle();
        assertEquals(opened, tvs.opened.size());
        assertFalse(c.session().isQr());
    }

    /** 引擎快照在自己的线程上拼（集成检视 A7）：等到会话是 want 或 2 秒。 */
    private static VdBuiltinSnapshot.PairSession awaitSnapshot(VdBuiltinSnapshot.PairSession want) throws InterruptedException {
        VdBuiltinSnapshot.PairSession got = VdBuiltin.get(ctx).snapshot().pairSession;
        for (int i = 0; i < 100 && got != want; i++) {
            Thread.sleep(20);
            ShadowLooper.idleMainLooper();
            got = VdBuiltin.get(ctx).snapshot().pairSession;
        }
        return got;
    }
}
