package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;

import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.sender.CopyPairNotif;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;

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
        /** show 那一刻二维码内容的副本（只在单测里转成 String）。 */
        volatile String qr;
        /** 协调者交过来的那个数组本身：show 返回后应已清零（O39）。 */
        volatile char[] qrArg;
        volatile long ttlMs;
        volatile boolean closed;
        volatile String sid;
        /** 是用 reattach 发的（断线后同 sid 重连，第 29 轮）。 */
        volatile boolean reattach;

        @Override
        public void reattach(String sid, String phoneId, String phoneName, char[] qr, long ttlMs, Events ev) {
            reattach = true;
            show(sid, phoneId, phoneName, qr, ttlMs, ev);
        }

        @Override
        public void show(String sid, String phoneId, String phoneName, char[] qr, long ttlMs, Events ev) {
            this.sid = sid;
            this.qr = new String(qr);
            this.qrArg = qr;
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
        /** 不为 null 时只有这个线程找得到（别让后台寻找抢在「我已扫码」前面）。 */
        volatile Thread only;
        /** {@link #only} 那个线程找了几次。 */
        final java.util.concurrent.atomic.AtomicInteger onlyFinds = new java.util.concurrent.atomic.AtomicInteger();
        /** 不为 null 时：这次找到前先把钟拨过去这么久（找的过程跨过了显示截止）。 */
        volatile java.time.Duration lateBy;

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
            Thread o = only;
            if (o != null && o == Thread.currentThread()) onlyFinds.incrementAndGet();
            if (p != null && (o == null || o == Thread.currentThread())) {
                java.time.Duration late = lateBy;
                lateBy = null;
                if (late != null) org.robolectric.shadows.ShadowSystemClock.advanceBy(late);
                return Collections.singletonList(p);
            }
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
    private AdbPairingCoordinator.Handshake oldHandshake;
    private AdbPairingCoordinator.PortPairer oldPairer;
    private AdbPairingCoordinator.PairingKeys oldKeys;

    @Before public void setUp() {
        ctx = RuntimeEnvironment.getApplication();
        oldHandshake = AdbPairingCoordinator.handshake;
        oldPairer = AdbPairingCoordinator.portPairer;
        oldKeys = AdbPairingCoordinator.pairingKeys;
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
        AdbPairingCoordinator.handshake = oldHandshake;
        AdbPairingCoordinator.portPairer = oldPairer;
        AdbPairingCoordinator.pairingKeys = oldKeys;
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
        // Intent 里没有秘密：只有会话号（复检 m5）
        android.os.Bundle extras = Shadows.shadowOf(n.contentIntent).getSavedIntent().getExtras();
        assertEquals(Collections.singleton(AdbPairingNotifier.EXTRA_SESSION), extras.keySet());
        assertEquals(c.session().id, extras.getInt(AdbPairingNotifier.EXTRA_SESSION));
        // 回到页面不延长（二维码模式不滑动）
        long until = c.session().until;
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS);
        c.touch();
        idle();
        assertEquals(until, c.session().until);
        // 引擎快照带上了二维码字段
        VdBuiltinSnapshot snap = engineSnapshot();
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
        awaitPhaseNoTimer(AdbPairingSession.Phase.PAIRING);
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

    /**
     * 引擎收到的每次回报带的 qrPaired（包住真引擎，其余照常转给它）。返回值 run 一下就把真引擎装回去。
     */
    private static Runnable recordQrPaired(List<Boolean> out) throws Exception {
        return recordQrPaired(out, () -> { });
    }

    /** 同上；每次回报时（在协调者线程上、回报当场）先跑 {@code onReport}。 */
    private static Runnable recordQrPaired(List<Boolean> out, Runnable onReport) throws Exception {
        VdBuiltinActions real = VdBuiltin.get(ctx);
        Class<?> reports = Class.forName("com.jinyule.mirror.sender.vd.builtin.VdBuiltin$Reports");
        Object proxy = java.lang.reflect.Proxy.newProxyInstance(reports.getClassLoader(),
                new Class<?>[] {VdBuiltinActions.class, reports}, (self, m, args) -> {
                    if (m.getName().equals("update") && args != null && args.length == 2) {
                        onReport.run();
                        out.add((Boolean) args[1]);
                    }
                    m.setAccessible(true);
                    try {
                        return m.invoke(real, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        org.robolectric.util.ReflectionHelpers.setStaticField(VdBuiltin.class, "instance", proxy);
        return () -> org.robolectric.util.ReflectionHelpers.setStaticField(VdBuiltin.class, "instance", real);
    }

    /** 二维码配到 PAIRING 那一步（后台寻找找到自己的服务）。 */
    private void reachQrPairing() throws Exception {
        showQr(300_000L);
        finder.scanned = 40001;
        awaitPhaseNoTimer(AdbPairingSession.Phase.PAIRING);
        idle();
        assertEquals(AdbPairingSession.Phase.PAIRING, c.session().phase);
    }

    /** 今晚热修 M1：二维码这一轮配好（PAIRING → PREPARING）时，回报给引擎的 qrPaired 是 true（第一次准备按前台预算）。 */
    @Test public void qrSuccessReportsQrPairedToEngine() throws Exception {
        reachQrPairing();
        List<Boolean> seen = new CopyOnWriteArrayList<>();
        Runnable restore = recordQrPaired(seen);
        try {
            AdbIdentitySource.PairingKey key = AndroidAdb.pairingKey(AdbSeamAccess.appOf(c));
            assertTrue(AdbSeamAccess.deliverSuccess(c, c.session().id, AdbSeamAccess.pairGen(c), key));
            idle();
        } finally {
            restore.run();
        }
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
        assertTrue("配好那次回报带 qrPaired：" + seen, seen.contains(Boolean.TRUE));
    }

    /**
     * 今晚复检 M3 × 热修 M1：解除配对已经开始（引擎 unpair 一开头，还没封住）时二维码这一轮恰好配上：
     * 不带 qrPaired，引擎不按前台预算绕过闸门去起助手（和填码那条 successCurrentLocked 的规则一致）。
     */
    @Test public void qrSuccessDuringUnpairDoesNotReportQrPaired() throws Exception {
        reachQrPairing();
        List<Boolean> seen = new CopyOnWriteArrayList<>();
        Runnable restore = recordQrPaired(seen);
        AdbPairingCoordinator.Unpairing h = c.beginUnpairing();
        try {
            AdbIdentitySource.PairingKey key = AndroidAdb.pairingKey(AdbSeamAccess.appOf(c));
            AdbSeamAccess.deliverSuccess(c, c.session().id, AdbSeamAccess.pairGen(c), key);
            idle();
        } finally {
            restore.run();
            runOffMain(h::seal);
            runOffMain(h::close);
            idle();
        }
        assertFalse("解除中配上的不带 qrPaired：" + seen, seen.contains(Boolean.TRUE));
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
        assertEquals(VdBuiltinSnapshot.PairError.TIMEOUT, engineSnapshot().pairError);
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
        VdBuiltinSnapshot snap = engineSnapshot();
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
        assertEquals(VdBuiltinSnapshot.PairError.QR_TV_CLOSED, engineSnapshot().pairError);
    }

    /** 第 29 轮 N1：连接断了（OriginOS 冻结时被重置）先用同一个 sid 重连电视接着管，不结束会话。 */
    @Test public void linkLostReattachesWithSameSidAndKeepsSession() {
        FakeTv tv = showQr(300_000L);
        String sid = tv.sid;
        String qr = tv.qr;
        ShadowLooper.idleMainLooper(40, TimeUnit.SECONDS);
        runOffMain(() -> tv.events.onFailed(QrDisplay.Failure.LOST));
        idle();
        assertEquals("会话照旧在等扫码", AdbPairingSession.Phase.WAITING, c.session().phase);
        assertEquals(2, tvs.opened.size());
        FakeTv again = tvs.last();
        assertTrue(again.reattach);
        assertEquals("同一个 sid", sid, again.sid);
        assertEquals("同一个码", qr, again.qr);
        assertTrue("显示期给剩下的那段", again.ttlMs <= 260_000L && again.ttlMs > 250_000L);
        assertTrue(tv.closed);
        assertTrue(c.qrPasswordHeld());
        assertEquals("N11 还在", CopyPairNotif.N_PAIR_QR_TITLE, String.valueOf(currentTitle()));
        runOffMain(() -> again.events.onShown(260_000L));
        idle();
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertSame(again, c.qrLink());
        // 接着管：用户取消 → hide 走新连接
        runOffMain(() -> c.end());
        idle();
        assertEquals(Collections.singletonList(Protocol.PAIR_QR_WHY_CANCEL), again.hides);
        assertTrue(tv.hides.isEmpty());
    }

    @Test public void reattachedLinkCarriesPairedHide() throws Exception {
        FakeTv tv = showQr(300_000L);
        runOffMain(() -> tv.events.onFailed(QrDisplay.Failure.LOST));
        idle();
        FakeTv again = tvs.last();
        runOffMain(() -> again.events.onShown(250_000L));
        finder.scanned = 40001;
        awaitPhaseNoTimer(AdbPairingSession.Phase.PAIRING);
        idle();
        assertEquals(AdbPairingSession.Phase.PAIRING, c.session().phase);
        AdbIdentitySource.PairingKey key = AndroidAdb.pairingKey(AdbSeamAccess.appOf(c));
        assertTrue(AdbSeamAccess.deliverSuccess(c, c.session().id, AdbSeamAccess.pairGen(c), key));
        idle();
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
        assertEquals("电视出 T54 靠这条", Collections.singletonList(Protocol.PAIR_QR_WHY_PAIRED), again.hides);
        assertTrue(tvs.hideOnce.isEmpty());
    }

    @Test public void reattachFailsEndsAsLinkLostNotTvClosed() {
        FakeTv tv = showQr(300_000L);
        runOffMain(() -> tv.events.onFailed(QrDisplay.Failure.LOST));
        idle();
        FakeTv again = tvs.last();
        runOffMain(() -> again.events.onFailed(QrDisplay.Failure.UNREACHABLE));
        idle();
        assertEquals("只重连一次", 2, tvs.opened.size());
        assertEquals(AdbPairingSession.Phase.FAILED, c.session().phase);
        assertEquals("不冤枉用户按了返回", AdbPairingFailure.QR_TV_LOST, c.session().failure);
        assertEquals(VdBuiltinSnapshot.PairError.QR_TV_LOST, engineSnapshot().pairError);
        assertNull("撤 N11", notification());
        assertFalse(c.qrPasswordHeld());
    }

    @Test public void reattachRefusedEndsAsLinkLost() {
        FakeTv tv = showQr(300_000L);
        runOffMain(() -> tv.events.onFailed(QrDisplay.Failure.LOST));
        idle();
        runOffMain(() -> tvs.last().events.onRefused(Protocol.PAIR_QR_WHY_BUSY));
        idle();
        assertEquals(AdbPairingFailure.QR_TV_LOST, c.session().failure);
        assertNull(notification());
    }

    @Test public void reattachToldTvBackWasPressedEndsTvClosed() {
        FakeTv tv = showQr(300_000L);
        runOffMain(() -> tv.events.onFailed(QrDisplay.Failure.LOST));
        idle();
        // 断着的时候电视上按了返回：电视记着，重连时照实回 hidden user
        runOffMain(() -> tvs.last().events.onHidden(Protocol.PAIR_QR_WHY_USER));
        idle();
        assertEquals(AdbPairingFailure.QR_TV_CLOSED, c.session().failure);
        assertNull(notification());
        // 断着的时候到点了：按超时
        FakeTv tv2 = showQr(300_000L);
        runOffMain(() -> tv2.events.onFailed(QrDisplay.Failure.LOST));
        idle();
        runOffMain(() -> tvs.last().events.onHidden(Protocol.PAIR_QR_WHY_TTL));
        idle();
        assertEquals(AdbPairingFailure.TIMEOUT, c.session().failure);
    }

    @Test public void lostAgainAfterReattachReattachesAgain() {
        FakeTv tv = showQr(300_000L);
        runOffMain(() -> tv.events.onFailed(QrDisplay.Failure.LOST));
        idle();
        FakeTv second = tvs.last();
        runOffMain(() -> second.events.onShown(250_000L));
        idle();
        // 又被冻了一次
        runOffMain(() -> second.events.onFailed(QrDisplay.Failure.LOST));
        idle();
        assertEquals(3, tvs.opened.size());
        assertTrue(tvs.last().reattach);
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
    }

    @Test public void reattachFailedWhilePairingHidesOnNewConnectionAtEnd() throws Exception {
        reachQrPairing();
        FakeTv tv = tvs.last();
        runOffMain(() -> tv.events.onFailed(QrDisplay.Failure.LOST));
        idle();
        FakeTv again = tvs.last();
        assertTrue("配对中也重连（配完要发 hide paired）", again.reattach);
        runOffMain(() -> again.events.onFailed(QrDisplay.Failure.UNREACHABLE));
        idle();
        assertEquals("正在配对不打断", AdbPairingSession.Phase.PAIRING, c.session().phase);
        AdbIdentitySource.PairingKey key = AndroidAdb.pairingKey(AdbSeamAccess.appOf(c));
        assertTrue(AdbSeamAccess.deliverSuccess(c, c.session().id, AdbSeamAccess.pairGen(c), key));
        idle();
        for (int i = 0; i < 100 && tvs.hideOnce.isEmpty(); i++) Thread.sleep(20);
        assertEquals("电视也许还留着码：新开连接补发", Collections.singletonList(again.sid + "/" + Protocol.PAIR_QR_WHY_PAIRED),
                tvs.hideOnce);
    }

    @Test public void linkLostAfterDeadlineDoesNotReattach() {
        FakeTv tv = showQr(300_000L);
        ShadowLooper.idleMainLooper(0, TimeUnit.SECONDS);
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(301));
        runOffMain(() -> tv.events.onFailed(QrDisplay.Failure.LOST));
        idle();
        assertEquals(1, tvs.opened.size());
        assertEquals(AdbPairingSession.Phase.FAILED, c.session().phase);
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
        settled();
        assertTrue(c.session().qr.foreign);
        ctx.sendBroadcast(new android.content.Intent(android.content.Intent.ACTION_SCREEN_OFF));
        idle();
        for (int i = 0; i < 50 && !c.session().locked; i++) {
            Thread.sleep(20);
            idle();
        }
        settled();
        assertTrue(c.session().locked);
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertEquals(CopyPairNotif.N_PAIR_QR_LOCKED,
                notification().extras.getCharSequence(Notification.EXTRA_TEXT).toString());
        VdBuiltinSnapshot snap = engineSnapshot();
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

        // 解除做完（引擎在 finally 里 close；今晚复检 M3 起 forget 不再结束解除中）：接着开始推迟的那次
        h[0].close();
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

    /**
     * 读引擎快照：协调者改完状态才回报，引擎再到自己的线程上拼。一轮 {@link #idle} 里各个 looper 谁先谁后不定，引擎那个可能先跑完、
     * 后面才收到回报；所以先等状态改完，再推进一轮，让已经回报的都拼进去。
     */
    private VdBuiltinSnapshot engineSnapshot() {
        settled();
        return VdBuiltin.get(ctx).snapshot();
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

    // —— 复检 REVIEW-tonight-engine：M5、M6、m5、m6 ——

    /** 真的配一次：真钥匙、握手锁直接跑、配对层连本机假配对服务（单下握手最多 2 秒）。 */
    private void useRealPairing() {
        AdbPairingCoordinator.pairingKeys = AndroidAdb::pairingKey;
        AdbPairingCoordinator.handshake = body -> body.call();
        AdbPairingCoordinator.portPairer = (identity, port, code, t, d) ->
                new AdbPairing(TestTls.tls(TestTls.CLIENT)).pair("127.0.0.1", port, code, Math.min(t, 2_000), d);
    }

    private void awaitPhase(AdbPairingSession.Phase phase) throws InterruptedException {
        for (int i = 0; i < 250 && c.session().phase != phase; i++) {
            Thread.sleep(20);
            idle();
        }
        settled();
        assertEquals(String.valueOf(c.session()), phase, c.session().phase);
    }

    /**
     * 等配对线程把这次改状态做完：applyLocked 先发布会话、再在同一把锁里换通知，只看到新阶段就断言通知会偶发看到旧的
     * （合并 qr-fix3 时在 p1-int 上撞到过：peerClosingBeforeKeyExchangeIsHijack 看到「正在配对…」）。
     */
    private void settled() {
        synchronized (c) {
            // 只为等锁放开
            c.session();
        }
        idle();
    }

    /** 冻住协调者的计时线程（模拟镜投被冻住：到点检查不跑）；返回放开用的 latch。 */
    private CountDownLatch freezeTimer() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch blocked = new CountDownLatch(1);
        c.timerForTest().post(() -> {
            blocked.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // 放开
            }
        });
        assertTrue(blocked.await(5, TimeUnit.SECONDS));
        return release;
    }

    /**
     * 不跑计时器，只等会话变成 {@code phase}，并等这次改状态在锁里整个做完（会话先发布、通知后换，见 {@link #settled}）。
     * 后台线程改的状态都用它等，别自己写「看到新阶段就往下走」的循环；计时器被冻住（到点检查还没跑）时也能用。
     */
    private void awaitPhaseNoTimer(AdbPairingSession.Phase phase) throws InterruptedException {
        for (int i = 0; i < 250 && c.session().phase != phase; i++) Thread.sleep(20);
        synchronized (c) {
            // 等这次改状态（发布会话 + 换通知）在锁里做完；不 idle（计时线程是冻住的）
            c.session();
        }
        assertEquals(String.valueOf(c.session()), phase, c.session().phase);
    }

    /** M6：找到了自己的服务，连上后对方在密钥交换完成前就关了 → 可能被抢先（N12 hijack），不是普通的没配上。 */
    @Test public void peerClosingBeforeKeyExchangeIsHijack() throws Exception {
        FakeTv tv = showQr(300_000L);
        useRealPairing();
        try (TestTls.FakePairingServer server = new TestTls.FakePairingServer("x", TestTls.FakePairingServer.Behavior.CLOSE_BEFORE_SPAKE)) {
            finder.scanned = server.port();
            awaitPhase(AdbPairingSession.Phase.FAILED);
        }
        assertEquals(AdbPairingFailure.QR_HIJACK, c.session().failure);
        assertEquals(CopyPairNotif.N_PAIR_QR_HIJACK_TITLE, String.valueOf(currentTitle()));
        assertEquals(Collections.singletonList(Protocol.PAIR_QR_WHY_FAILED), tv.hides);
        assertEquals(VdBuiltinSnapshot.PairError.QR_HIJACK, engineSnapshot().pairError);
    }

    /** M6：TCP 接受后立即关（TLS 之前）→ 可能被抢先。 */
    @Test public void peerClosingDuringTlsIsHijack() throws Exception {
        showQr(300_000L);
        useRealPairing();
        try (TestTls.FakePairingServer server = new TestTls.FakePairingServer("x", TestTls.FakePairingServer.Behavior.CLOSE_BEFORE_TLS)) {
            finder.scanned = server.port();
            awaitPhase(AdbPairingSession.Phase.FAILED);
        }
        assertEquals(AdbPairingFailure.QR_HIJACK, c.session().failure);
    }

    /** M6：自己的服务端口连不上 → 可能被抢先（原来就对；守住）。 */
    @Test public void refusedOwnServiceIsHijack() throws Exception {
        showQr(300_000L);
        useRealPairing();
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) {
            finder.scanned = s.getLocalPort();
        }
        awaitPhase(AdbPairingSession.Phase.FAILED);
        assertEquals(AdbPairingFailure.QR_HIJACK, c.session().failure);
    }

    /** M6 误报：握手退避中（本地一个 socket 都没开）→ 普通的没配上（N12 failed），不报抢先。 */
    @Test public void localHandshakeBackoffIsNotHijack() throws Exception {
        FakeTv tv = showQr(300_000L);
        useRealPairing();
        java.util.concurrent.atomic.AtomicInteger bodies = new java.util.concurrent.atomic.AtomicInteger();
        AdbPairingCoordinator.handshake = body -> {
            // 同 VdBuiltin.withAdbdHandshake：退避还要很久，直接抛连接失败，不跑配对
            throw new AdbPairingException(AdbPairingException.Reason.CONNECT_FAILED, "握手退避中（还要 30000 ms），这次不握手");
        };
        AdbPairingCoordinator.portPairer = (identity, port, code, t, d) -> bodies.incrementAndGet();
        finder.scanned = 40020;
        awaitPhase(AdbPairingSession.Phase.FAILED);
        assertEquals(0, bodies.get());
        assertEquals(AdbPairingFailure.QR_FAILED, c.session().failure);
        assertEquals(CopyPairNotif.N_PAIR_QR_FAILED_TITLE, String.valueOf(currentTitle()));
        assertEquals(Collections.singletonList(Protocol.PAIR_QR_WHY_FAILED), tv.hides);
    }

    /** M6 误报：对端不说话（超时）→ 普通的没配上。 */
    @Test public void silentPeerIsNotHijack() throws Exception {
        showQr(300_000L);
        useRealPairing();
        AdbPairingCoordinator.portPairer = (identity, port, code, t, d) ->
                new AdbPairing(TestTls.tls(TestTls.CLIENT)).pair("127.0.0.1", port, code, 500, d);
        try (TestTls.FakePairingServer server = new TestTls.FakePairingServer("x", TestTls.FakePairingServer.Behavior.STALL_BEFORE_SPAKE)) {
            finder.scanned = server.port();
            awaitPhase(AdbPairingSession.Phase.FAILED);
        }
        assertEquals(AdbPairingFailure.QR_FAILED, c.session().failure);
    }

    /** M5：寻找跨过了显示截止才找到自己的服务（计时器被冻住还没作废）：不用旧密码开始配对，按超时作废。 */
    @Test public void foundAfterDeadlineDoesNotStartPairing() throws Exception {
        FakeTv tv = showQr(10_000L);
        java.util.concurrent.atomic.AtomicInteger pairs = new java.util.concurrent.atomic.AtomicInteger();
        AdbPairingCoordinator.pairingKeys = AndroidAdb::pairingKey;
        AdbPairingCoordinator.handshake = body -> body.call();
        AdbPairingCoordinator.portPairer = (identity, port, code, t, d) -> pairs.incrementAndGet();
        CountDownLatch frozen = freezeTimer();
        try {
            // 后台寻找这一轮是截止前开始的，找到时已经过了截止
            finder.lateBy = java.time.Duration.ofSeconds(11);
            finder.scanned = 40021;
            for (int i = 0; i < 250 && c.session().phase == AdbPairingSession.Phase.WAITING; i++) Thread.sleep(20);
            for (int i = 0; i < 100 && pairs.get() == 0 && c.session().phase == AdbPairingSession.Phase.PAIRING; i++) Thread.sleep(20);
        } finally {
            frozen.countDown();
        }
        assertEquals(String.valueOf(c.session()), AdbPairingSession.Phase.FAILED, c.session().phase);
        assertEquals(AdbPairingFailure.TIMEOUT, c.session().failure);
        assertEquals(0, pairs.get());
        assertEquals(Collections.singletonList(Protocol.PAIR_QR_WHY_TIMEOUT), tv.hides);
        assertFalse(c.qrPasswordHeld());
    }

    /** M5：过了显示期才点「我已扫码」：不找、不配，按超时作废。 */
    @Test public void kickAfterDeadlineDoesNotPair() throws Exception {
        FakeTv tv = showQr(10_000L);
        AdbPairingCoordinator.pairingKeys = AndroidAdb::pairingKey;
        AdbPairingCoordinator.handshake = body -> body.call();
        java.util.concurrent.atomic.AtomicInteger pairs = new java.util.concurrent.atomic.AtomicInteger();
        AdbPairingCoordinator.portPairer = (identity, port, code, t, d) -> pairs.incrementAndGet();
        List<Future<Boolean>> got = new ArrayList<>();
        int id = c.session().id;
        Thread kick = new Thread(() -> got.add(c.kickQr(id,
                new AdbPairingDeadline(android.os.SystemClock.elapsedRealtime() + AdbQrPairReceiver.HOLD_MS))));
        finder.only = kick;
        finder.scanned = 40022;
        CountDownLatch frozen = freezeTimer();
        try {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(11));
            kick.start();
            kick.join(5_000);
            for (int i = 0; i < 100 && pairs.get() == 0 && c.session().phase == AdbPairingSession.Phase.PAIRING; i++) Thread.sleep(20);
        } finally {
            frozen.countDown();
        }
        assertNull(got.get(0));
        assertEquals(0, pairs.get());
        assertEquals(AdbPairingSession.Phase.FAILED, c.session().phase);
        assertEquals(AdbPairingFailure.TIMEOUT, c.session().failure);
        assertTrue(tv.hides.contains(Protocol.PAIR_QR_WHY_TIMEOUT));
    }

    /** M5：到点时这次配对还在排握手锁（一下握手都没开始）：当场作废，不再开始，排锁的线程被打断。 */
    @Test public void deadlineWhileWaitingForHandshakeLockExpiresNow() throws Exception {
        FakeTv tv = showQr(10_000L);
        AdbPairingCoordinator.pairingKeys = AndroidAdb::pairingKey;
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger pairs = new java.util.concurrent.atomic.AtomicInteger();
        AdbPairingCoordinator.handshake = body -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await(30, TimeUnit.SECONDS); // 别人一直拿着握手锁
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw e;
            }
            body.call();
        };
        AdbPairingCoordinator.portPairer = (identity, port, code, t, d) -> pairs.incrementAndGet();
        finder.scanned = 40023;
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertEquals(AdbPairingSession.Phase.PAIRING, c.session().phase);
        ShadowLooper.idleMainLooper(11, TimeUnit.SECONDS);
        idle();
        assertEquals(AdbPairingSession.Phase.FAILED, c.session().phase);
        assertEquals(AdbPairingFailure.TIMEOUT, c.session().failure);
        assertTrue(tv.hides.contains(Protocol.PAIR_QR_WHY_TIMEOUT));
        assertTrue("排锁的配对被撤掉", interrupted.await(2, TimeUnit.SECONDS));
        assertEquals(0, pairs.get());
        assertNull("N11 撤掉", notification());
    }

    /** 假的一下握手：把一个「连接」登记到截止时间上，一直卡着，直到连接被关。 */
    private static AdbPairingCoordinator.PortPairer stuckPairer(CountDownLatch entered, CountDownLatch closed) {
        return (identity, port, code, t, d) -> {
            java.io.Closeable conn = closed::countDown;
            if (!d.register(conn)) throw new AdbPairingException(AdbPairingException.Reason.CONNECT_FAILED, "已撤");
            entered.countDown();
            try {
                if (!closed.await(30, TimeUnit.SECONDS)) throw new AdbPairingException(AdbPairingException.Reason.PROTOCOL, "超时");
            } catch (InterruptedException e) {
                // 阻塞 I/O 不理中断：只有关连接才能让它停（复检 M5）
            } finally {
                d.unregister(conn);
            }
            throw new AdbPairingException(AdbPairingException.Reason.PROTOCOL, "连接被关");
        };
    }

    /** M5：截止前已经开始的那一下握手，到点后最多再给 15 秒；还没结果就撤掉连接、按没配上结算。 */
    @Test public void handshakeStartedBeforeDeadlineGetsBoundedFinish() throws Exception {
        FakeTv tv = showQr(10_000L);
        AdbPairingCoordinator.pairingKeys = AndroidAdb::pairingKey;
        AdbPairingCoordinator.handshake = body -> body.call();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        AdbPairingCoordinator.portPairer = stuckPairer(entered, closed);
        finder.scanned = 40024;
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        ShadowLooper.idleMainLooper(11, TimeUnit.SECONDS);
        idle();
        assertEquals("显示截止到了，开始了的这一下不打断", AdbPairingSession.Phase.PAIRING, c.session().phase);
        assertEquals(1, closed.getCount());
        ShadowLooper.idleMainLooper(AdbPairingCoordinator.QR_FINISH_MS / 1000 + 1, TimeUnit.SECONDS);
        idle();
        assertEquals(AdbPairingSession.Phase.FAILED, c.session().phase);
        assertEquals(AdbPairingFailure.QR_FAILED, c.session().failure);
        assertTrue("收尾时间到了：连接撤掉", closed.await(2, TimeUnit.SECONDS));
        assertTrue(tv.hides.contains(Protocol.PAIR_QR_WHY_FAILED));
    }

    /** M5：页面上停止（前台取消）时正在握手：连接马上关掉，不只是中断线程。 */
    @Test public void cancelClosesInFlightHandshake() throws Exception {
        FakeTv tv = showQr(300_000L);
        AdbPairingCoordinator.pairingKeys = AndroidAdb::pairingKey;
        AdbPairingCoordinator.handshake = body -> body.call();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        AdbPairingCoordinator.portPairer = stuckPairer(entered, closed);
        finder.scanned = 40025;
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        runOffMain(() -> c.end());
        idle();
        assertTrue("取消时在途握手的连接关掉", closed.await(2, TimeUnit.SECONDS));
        assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
        assertEquals(Collections.singletonList(Protocol.PAIR_QR_WHY_CANCEL), tv.hides);
    }

    /** m6：配对线程卡住（不理中断）时撤掉这次配对：配对用的密码副本当场清零，不等线程回来。 */
    @Test public void secretCopyIsWipedWhenPairingIsCancelled() throws Exception {
        showQr(300_000L);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AdbPairingCoordinator.pairingKeys = app -> {
            entered.countDown();
            while (true) {
                try {
                    release.await();
                    break;
                } catch (InterruptedException ignored) {
                    // 卡住的读写不理中断
                }
            }
            throw new java.io.IOException("模拟：钥匙准备失败");
        };
        finder.scanned = 40026;
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        char[] secret = c.qrSecretForTest();
        assertNotNull(secret);
        assertTrue("配对中副本还在", new String(secret).trim().length() == 12);
        runOffMain(() -> c.end());
        idle();
        for (char ch : secret) assertEquals("撤掉配对时副本清零", 0, ch);
        release.countDown();
    }

    /**
     * O39：交给电视连接的二维码内容（含密码）是 char[]，show 返回后协调者当场清零，不留一份 String 或数组活到会话结束；
     * 密码本身（配对时要用）由协调者自己那份持有，会话结束时清零。
     */
    @Test public void qrContentHandedToTheTvIsWipedRightAfterShow() throws Exception {
        FakeTv tv = showQr(300_000L);
        assertTrue(tv.qr, PairQr.isValidQr(tv.qr));
        assertNotNull(tv.qrArg);
        for (char ch : tv.qrArg) assertEquals("show 返回后交出去的内容已清零", 0, ch);
        assertTrue("配对要用的密码还在", c.qrPasswordHeld());
    }

    /** m5：旧 N11 的三个动作带着旧会话号，落到新开的二维码会话上时不动它。 */
    @Test public void staleN11ActionsDoNotTouchNewSession() throws Exception {
        showQr(300_000L);
        int old = c.session().id;
        Notification n = notification();
        android.content.Intent kick = Shadows.shadowOf(n.contentIntent).getSavedIntent();
        android.content.Intent toCode = Shadows.shadowOf(n.actions[0].actionIntent).getSavedIntent();
        android.content.Intent cancel = Shadows.shadowOf(n.actions[1].actionIntent).getSavedIntent();
        for (android.content.Intent i : new android.content.Intent[] {kick, toCode, cancel}) {
            assertEquals("动作带着发通知时的会话号", old, i.getIntExtra(AdbPairingNotifier.EXTRA_SESSION, -1));
        }
        FakeTv tv2 = showQr(300_000L);
        int now = c.session().id;
        assertTrue(now != old);
        // 新会话的 N11 是另一套 PendingIntent（旧的那套里的会话号不会被改写）
        Notification n2 = notification();
        assertEquals(now, Shadows.shadowOf(n2.actions[1].actionIntent).getSavedIntent().getIntExtra(AdbPairingNotifier.EXTRA_SESSION, -1));
        assertEquals(old, cancel.getIntExtra(AdbPairingNotifier.EXTRA_SESSION, -1));
        finder.scanned = null;
        long t0 = android.os.SystemClock.elapsedRealtime();
        runOffMain(() -> AdbQrPairReceiver.handle(ctx, cancel, t0));
        runOffMain(() -> AdbQrPairReceiver.handle(ctx, toCode, t0));
        runOffMain(() -> AdbQrPairReceiver.handle(ctx, kick, t0));
        idle();
        assertEquals(now, c.session().id);
        assertTrue(c.session().isQr());
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertEquals(0, c.session().qr.kicks);
        assertTrue("新会话的码没被撤", tv2.hides.isEmpty());
        // 新通知自己的「不配了」照常生效
        android.content.Intent cancel2 = Shadows.shadowOf(n2.actions[1].actionIntent).getSavedIntent();
        runOffMain(() -> AdbQrPairReceiver.handle(ctx, cancel2, t0));
        idle();
        assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
        assertEquals(Collections.singletonList(Protocol.PAIR_QR_WHY_CANCEL), tv2.hides);
    }

    // —— 今晚夜检 REVIEW-night-engine（night-eng-b） ——

    /**
     * Major 1：「我已扫码」的广播被晚调度 / 被锁挡到只剩不够找再配的时间：不找、不配，N11 换成再点一次（会话还在等扫码）。
     * 修之前进锁前取的余量出锁后照用，还强制至少找 500 ms，找到就在快结束的广播里开始配对。
     */
    @Test public void kickWithTooLittleTimeLeftDoesNotSearch() throws Exception {
        showQr(300_000L);
        int id = c.session().id;
        List<Future<Boolean>> got = new ArrayList<>();
        AdbPairingDeadline d = new AdbPairingDeadline(android.os.SystemClock.elapsedRealtime() + 1_000);
        Thread kick = new Thread(() -> got.add(c.kickQr(id, d)));
        finder.only = kick;
        finder.scanned = 40031;
        kick.start();
        kick.join(5_000);
        assertNull(got.get(0));
        assertEquals("广播里不找", 0, finder.onlyFinds.get());
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertEquals(AdbPairingFailure.QR_NOT_FOUND, c.session().failure);
    }

    /** Major 1：找的过程中广播只剩不够握手的时间：不在这个广播里开始配对（会被撤掉、把会话结算成失败），换成再点一次。 */
    @Test public void kickFoundTooLateForHandshakeDoesNotPairInBroadcast() throws Exception {
        showQr(300_000L);
        int id = c.session().id;
        List<Future<Boolean>> got = new ArrayList<>();
        AdbPairingDeadline d = new AdbPairingDeadline(android.os.SystemClock.elapsedRealtime() + 3_000);
        Thread kick = new Thread(() -> got.add(c.kickQr(id, d)));
        finder.only = kick;
        finder.lateBy = java.time.Duration.ofMillis(2_800);
        finder.scanned = 40032;
        kick.start();
        kick.join(5_000);
        assertNull(got.get(0));
        assertEquals(1, finder.onlyFinds.get());
        assertNotEquals(AdbPairingSession.Phase.PAIRING, c.session().phase);
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertEquals(AdbPairingFailure.QR_NOT_FOUND, c.session().failure);
    }

    /**
     * Major 5：查过显示截止之后、换到配对中之前时钟跨过了截止：不会进 FAILED 却留着密码、电视连接和配对任务；
     * 同一时刻判定，这次照常进配对中，配对线程开始握手前发现过期按超时作废，收尾干净。
     */
    @Test public void deadlineCrossedAtFoundLeavesNoResidue() throws Exception {
        FakeTv tv = showQr(10_000L);
        java.util.concurrent.atomic.AtomicInteger pairs = new java.util.concurrent.atomic.AtomicInteger();
        AdbPairingCoordinator.pairingKeys = AndroidAdb::pairingKey;
        AdbPairingCoordinator.handshake = body -> body.call();
        AdbPairingCoordinator.portPairer = (identity, port, code, t, d) -> pairs.incrementAndGet();
        java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean();
        AdbPairingCoordinator.beforeQrFoundForTest = () -> {
            if (once.compareAndSet(false, true)) {
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(11));
            }
        };
        try {
            finder.scanned = 40033;
            for (int i = 0; i < 250 && c.session().phase.open(); i++) {
                Thread.sleep(20);
                idle();
            }
            settled();
        } finally {
            AdbPairingCoordinator.beforeQrFoundForTest = null;
        }
        assertTrue(once.get());
        assertEquals(String.valueOf(c.session()), AdbPairingSession.Phase.FAILED, c.session().phase);
        assertEquals(AdbPairingFailure.TIMEOUT, c.session().failure);
        assertEquals(0, pairs.get());
        assertFalse("密码清掉了", c.qrPasswordHeld());
        assertTrue("电视撤码", tv.hides.contains(Protocol.PAIR_QR_WHY_TIMEOUT));
        // 配对任务也清掉了：接着开配对码、填码照常受理（修之前 pairing 还挂着，填码回的是那份旧任务）
        runOffMain(c::begin);
        List<Future<Boolean>> job = new ArrayList<>();
        runOffMain(() -> job.add(c.submit("123456", 40036, null, true, AdbPairingDeadline.NONE)));
        assertNotNull(job.get(0));
        assertTrue("新填的码真的去配了（不是回那份旧的二维码任务）", job.get(0).get(5, TimeUnit.SECONDS));
        assertEquals(1, pairs.get());
        assertFalse(c.session().isQr());
    }

    /**
     * Major 3：解除配对已开始（引擎 unpair 一开头）、还没封住时，后台寻找找到自己的服务、或 N11 点「我已扫码」：不开始握手。
     * 修之前两条路都还能进 startQrPairingLocked 开始一次新的握手。
     */
    @Test public void unpairBeforeSealDoesNotStartQrHandshake() throws Exception {
        showQr(300_000L);
        int id = c.session().id;
        AdbPairingCoordinator.Unpairing h = c.beginUnpairing();
        try {
            finder.scanned = 40034;
            Thread.sleep(400);
            idle();
            assertNotEquals("后台找到了也不开始", AdbPairingSession.Phase.PAIRING, c.session().phase);
            List<Future<Boolean>> got = new ArrayList<>();
            runOffMain(() -> got.add(c.kickQr(id,
                    new AdbPairingDeadline(android.os.SystemClock.elapsedRealtime() + AdbQrPairReceiver.HOLD_MS))));
            assertNull(got.get(0));
            assertNotEquals("「我已扫码」也不开始", AdbPairingSession.Phase.PAIRING, c.session().phase);
        } finally {
            runOffMain(h::seal);
            runOffMain(h::close);
            idle();
        }
        assertFalse(c.session().phase.open());
    }

    /**
     * minor 1：解除做完、推迟的二维码回放已排进配对线程（qrAfterUnpair 已清空），轮到之前用户点了停止：回放作废，
     * 引擎快照里乐观写上的「等电视」也改回来。修之前 endNow 只在 qrAfterUnpair 还在时补报，快照一直停在等电视。
     */
    @Test public void stopAfterReleaseBeforeQrReplayClearsEngineSnapshot() throws Exception {
        AdbPairingCoordinator.Unpairing[] h = new AdbPairingCoordinator.Unpairing[1];
        runOffMain(() -> h[0] = c.onUnpaired());
        idle();
        int opened = tvs.opened.size();
        VdBuiltin.get(ctx).beginQrPairing(target());
        for (int i = 0; i < 100 && !c.qrDeferred(); i++) Thread.sleep(20);
        assertTrue(c.qrDeferred());
        assertEquals(VdBuiltinSnapshot.PairSession.TV_PENDING, awaitSnapshot(VdBuiltinSnapshot.PairSession.TV_PENDING));
        CountDownLatch frozen = freezeTimer();
        try {
            runOffMain(h[0]::close);
            assertFalse("回放已排进去", c.qrDeferred());
            runOffMain(c::end);
        } finally {
            frozen.countDown();
        }
        idle();
        assertEquals(VdBuiltinSnapshot.PairSession.NONE, awaitSnapshot(VdBuiltinSnapshot.PairSession.NONE));
        assertEquals("回放作废", opened, tvs.opened.size());
    }

    /**
     * minor 5：同一个会话已经扫码配好（进了准备中），排着的 N11「改用配对码」才到：不撤成功页、不开填码。
     * 修之前只核对会话号（二维码数据在准备中还在），照样切成配对码会话。
     */
    @Test public void lateToCodeAfterSameSessionPairedIsIgnored() throws Exception {
        showQr(300_000L);
        int id = c.session().id;
        android.content.Intent toCode = Shadows.shadowOf(notification().actions[0].actionIntent).getSavedIntent();
        assertEquals(id, toCode.getIntExtra(AdbPairingNotifier.EXTRA_SESSION, -1));
        finder.scanned = 40035;
        awaitPhaseNoTimer(AdbPairingSession.Phase.PAIRING);
        idle();
        assertEquals(AdbPairingSession.Phase.PAIRING, c.session().phase);
        AdbIdentitySource.PairingKey key = AndroidAdb.pairingKey(AdbSeamAccess.appOf(c));
        assertTrue(AdbSeamAccess.deliverSuccess(c, id, AdbSeamAccess.pairGen(c), key));
        idle();
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
        long t0 = android.os.SystemClock.elapsedRealtime();
        runOffMain(() -> AdbQrPairReceiver.handle(ctx, toCode, t0));
        idle();
        assertEquals(id, c.session().id);
        assertTrue(c.session().isQr());
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
    }

    /** Major 3（拉取接口）：二维码配好回报引擎（qrPaired=true）的那一刻，凭据已经设好、还算数（引擎当场取）。 */
    @Test public void pairedTokenIsReadyWhenQrPairedIsReported() throws Exception {
        reachQrPairing();
        List<Long> tokens = new CopyOnWriteArrayList<>();
        List<Boolean> seen = new CopyOnWriteArrayList<>();
        Runnable restore = recordQrPaired(seen, () -> {
            long t = c.pairedToken();
            tokens.add(c.pairedStillCurrent(t) ? t : -t);
        });
        try {
            AdbIdentitySource.PairingKey key = AndroidAdb.pairingKey(AdbSeamAccess.appOf(c));
            assertTrue(AdbSeamAccess.deliverSuccess(c, c.session().id, AdbSeamAccess.pairGen(c), key));
            idle();
        } finally {
            restore.run();
        }
        int i = seen.indexOf(Boolean.TRUE);
        assertTrue(seen.toString(), i >= 0);
        assertTrue("回报 qrPaired 时凭据已设好且算数：" + tokens, tokens.get(i) > 0);
        assertEquals((long) tokens.get(i), c.pairedToken());
    }
}
