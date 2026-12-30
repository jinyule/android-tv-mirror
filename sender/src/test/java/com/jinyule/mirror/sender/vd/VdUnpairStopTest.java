package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.DeadObjectException;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.provider.Settings;

import com.jinyule.mirror.sender.adb.AdbKeyStore.ClearResult;
import com.jinyule.mirror.sender.adb.AdbKeyUnreadableException;
import com.jinyule.mirror.sender.adb.AndroidAdb;
import com.jinyule.mirror.sender.adb.AdbPairingCoordinator;
import com.jinyule.mirror.sender.adb.AdbSeamAccess;
import com.jinyule.mirror.sender.vd.builtin.HelperRound;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairError;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairMode;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairSession;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.UnpairIssue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.shadows.ShadowNetworkInfo;
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** 从解除入口走到主线程回调。假服务、配对钥匙和 adbd 都在内存，不启动真实连接或发现。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class VdUnpairStopTest {
    private enum Exit { EXIT, STILL_ALIVE, IPC_ERROR, RUNTIME_ERROR, UNKNOWN_DEATH, BLOCKED, CONTROL }

    private static final class Service extends IVdService.Default {
        final Exit exit;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(1);
        volatile boolean alive = true;
        volatile int destroys;
        Runnable beforeBatteryReply;
        final IBinder binder = (IBinder) Proxy.newProxyInstance(IBinder.class.getClassLoader(),
                new Class<?>[]{IBinder.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "isBinderAlive":
                        case "pingBinder": return alive;
                        default: throw new AssertionError(method);
                    }
                });

        Service(Exit exit) { this.exit = exit; }
        @Override public IBinder asBinder() { return binder; }
        @Override public int grantSecureSettings(boolean grant) {
            assertFalse(grant);
            return ShellOps.GRANT_OK;
        }
        @Override public boolean setIdleWhitelist(boolean add) {
            assertFalse(add);
            if (beforeBatteryReply != null) beforeBatteryReply.run();
            return exit != Exit.RUNTIME_ERROR;
        }
        void awaitDestroy() {
            try {
                if (!entered.await(2, TimeUnit.SECONDS)) throw new AssertionError("未发出停止");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
        @Override public void destroy() throws RemoteException {
            destroys++;
            entered.countDown();
            try {
                switch (exit) {
                    case BLOCKED:
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("未解除屏障");
                        alive = false;
                        break;
                    case EXIT:
                        alive = false;
                        throw new DeadObjectException();
                    case UNKNOWN_DEATH: throw new DeadObjectException();
                    case IPC_ERROR: throw new RemoteException();
                    case RUNTIME_ERROR: throw new IllegalStateException();
                    case CONTROL:
                    case STILL_ALIVE: break;
                }
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } finally {
                finished.countDown();
            }
        }
    }

    private static void ready(VdHelperConnector connector, Service service) {
        synchronized (connector) {
            HelperRound r = connector.round();
            int gen = r.adopt(0);
            VdHelperConnector.Peers peers = ReflectionHelpers.getField(connector, "peers");
            ReflectionHelpers.setField(connector, "peer", peers.wrap(service));
            ReflectionHelpers.setField(connector, "peerGen", gen);
            ReflectionHelpers.setField(connector, "peerLinked", true);
            r.confirm(gen, r.confirmMs(), true);
            assertSame(service, connector.service());
        }
    }

    private static void check(Exit exit, Set<UnpairIssue> expected) throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        VdBuiltinActions engine = VdBuiltin.get(app);
        VdHelperConnector connector = VdHelperConnector.get(app);
        // Robolectric 跨用例复用进程单例。测试装入的助手、停止标记及其结论仅属于本例。
        Object previousStop = ReflectionHelpers.getField(connector, "lastStop");
        boolean previouslyStopped = connector.userStopped();
        AdbPairingCoordinator c = AdbSeamAccess.freshCoordinator(app);
        AdbSeamAccess.MemKeys keys = new AdbSeamAccess.MemKeys();
        Runnable restore = AdbSeamAccess.useMemoryKeys(keys);
        Service service = new Service(exit);
        try {
            Handler work = ReflectionHelpers.getField(engine, "work");
            Shadows.shadowOf(work.getLooper()).idle();
            keys.write(new byte[]{1});
            if (exit == Exit.RUNTIME_ERROR) keys.clearResult = ClearResult.FAILED;
            ready(connector, service);
            List<Set<UnpairIssue>> calls = new ArrayList<>();
            List<VdBuiltinActions.Result> control = new ArrayList<>();
            if (exit == Exit.CONTROL) {
                // 撤销已成功，回到解除线程前，控制线程先摘走助手。解除看到空槽也必须拿到这次失败。
                service.beforeBatteryReply = () -> {
                    engine.stopHelper(control::add);
                    service.awaitDestroy();
                };
            }
            engine.unpair(new VdBuiltinActions.Done() {
                @Override public void onDone(VdBuiltinActions.Result result) { throw new AssertionError(result); }
                @Override public void onUnpaired(Set<UnpairIssue> issues) {
                    assertSame(Looper.getMainLooper(), Looper.myLooper());
                    calls.add(issues);
                }
            });
            service.awaitDestroy();
            Shadows.shadowOf(work.getLooper()).idle();
            if (exit == Exit.CONTROL) {
                Handler handler = ReflectionHelpers.getField(engine, "control");
                Shadows.shadowOf(handler.getLooper()).idle();
            }
            ShadowLooper.idleMainLooper();
            if (exit == Exit.CONTROL) assertEquals(List.of(VdBuiltinActions.Result.PARTIAL), control);
            assertFalse(c.unpairing());
            assertEquals(exit != Exit.RUNTIME_ERROR, keys.empty());
            assertEquals(List.of(expected), calls);
            if (exit == Exit.BLOCKED) {
                assertTrue(service.alive);
                service.release.countDown();
                assertTrue(service.finished.await(1, TimeUnit.SECONDS));
                assertFalse(service.alive);
                VdHelperConnector.StopResult old = ReflectionHelpers.getField(connector, "lastStop");
                assertTrue(old.awaitConfirmed()); // 迟到的成功已到达停止线程，不能改写先前的回调
                Shadows.shadowOf(work.getLooper()).idle();
                ShadowLooper.idleMainLooper();
                assertEquals(List.of(expected), calls);
            }
            assertEquals(1, service.destroys);
        } finally {
            service.release.countDown();
            try {
                AdbSeamAccess.finishCoordinator(c);
            } finally {
                synchronized (connector) {
                    ReflectionHelpers.setField(connector, "lastStop", previousStop);
                    ReflectionHelpers.setField(connector, "userStopped", previouslyStopped);
                }
                restore.run();
            }
        }
    }

    @Test public void normalRemoteExitCanLoseReply() throws Exception {
        check(Exit.EXIT, EnumSet.noneOf(UnpairIssue.class));
    }

    @Test public void returnWithLiveBinderIsNotSuccess() throws Exception {
        check(Exit.STILL_ALIVE, EnumSet.of(UnpairIssue.STOP));
    }

    @Test public void ipcErrorIsNotSuccess() throws Exception {
        check(Exit.IPC_ERROR, EnumSet.of(UnpairIssue.STOP));
    }

    @Test public void controlStopBeforeUnpairStopReportsSameFailedAttemptOnce() throws Exception {
        check(Exit.CONTROL, EnumSet.of(UnpairIssue.STOP));
    }

    @Test public void deadObjectAloneIsNotProof() throws Exception {
        check(Exit.UNKNOWN_DEATH, EnumSet.of(UnpairIssue.STOP));
    }

    @Test public void destroyErrorPreservesEarlierAndLaterFailures() throws Exception {
        check(Exit.RUNTIME_ERROR, EnumSet.of(UnpairIssue.BATTERY, UnpairIssue.STOP, UnpairIssue.LOCAL_FAILED));
    }

    @Test(timeout = 8_000) public void blockedDestroyReportsOnceAndStillClears() throws Exception {
        check(Exit.BLOCKED, EnumSet.of(UnpairIssue.STOP));
    }

    /** UI 测试跨 Activity 保留真实引擎与 Binder，结束后撤掉本例的停止记录。 */
    public static final class LiveHelper implements AutoCloseable {
        private final Service service;
        private final VdHelperConnector connector;
        private final Object previous;
        private final boolean stopped;

        public LiveHelper(Context app) {
            this(app, Exit.STILL_ALIVE);
        }

        private LiveHelper(Context app, Exit exit) {
            service = new Service(exit);
            connector = VdHelperConnector.get(app);
            previous = ReflectionHelpers.getField(connector, "lastStop");
            stopped = connector.userStopped();
            ready(connector, service);
            ReflectionHelpers.callInstanceMethod(VdBuiltin.get(app), "publish");
        }

        public boolean alive() { return service.alive; }
        public int destroyCalls() { return service.destroys; }

        @Override public void close() {
            service.release.countDown();
            service.alive = false;
            synchronized (connector) {
                ReflectionHelpers.setField(connector, "lastStop", previous);
                ReflectionHelpers.setField(connector, "manualStopGeneration", -1);
                ReflectionHelpers.setField(connector, "userStopped", stopped);
            }
        }
    }

    @Test(timeout = 10_000) public void lateManualExitUpdatesSnapshotWithoutSecondReply() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        VdBuiltinActions engine = VdBuiltin.get(app);
        Handler control = ReflectionHelpers.getField(engine, "control");
        Handler work = ReflectionHelpers.getField(engine, "work");
        Shadows.shadowOf(work.getLooper()).idle();
        AdbPairingCoordinator pairing = AdbSeamAccess.freshCoordinator(app);
        try (LiveHelper old = new LiveHelper(app, Exit.BLOCKED)) {
            List<VdBuiltinActions.Result> replies = new ArrayList<>();
            engine.stopHelper(replies::add);
            old.service.awaitDestroy();
            Shadows.shadowOf(control.getLooper()).idle();
            AdbSeamAccess.snapshotLooper().idle();
            ShadowLooper.idleMainLooper();
            assertEquals(List.of(VdBuiltinActions.Result.PARTIAL), replies);
            var pending = engine.snapshot().manualStop;
            assertEquals(VdBuiltinActions.Result.PARTIAL, pending.result());
            old.service.release.countDown();
            for (int i = 0; i < 200 && engine.snapshot().manualStop.result() != VdBuiltinActions.Result.OK; i++) {
                Thread.sleep(5);
                AdbSeamAccess.snapshotLooper().idle();
            }
            ShadowLooper.idleMainLooper();
            assertEquals(pending.generation(), engine.snapshot().manualStop.generation());
            assertEquals(VdBuiltinActions.Result.OK, engine.snapshot().manualStop.result());
            assertEquals(List.of(VdBuiltinActions.Result.PARTIAL), replies);
        } finally {
            AdbSeamAccess.finishCoordinator(pairing);
        }
    }

    // Robolectric 会换 Application，配对和网络必须装在进程级引擎实际使用的上下文里。
    @SuppressWarnings("deprecation")
    private static void enableWifi(Context app) {
        assertTrue(AndroidAdb.setPairedFor(app, 123));
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        var networks = Shadows.shadowOf(cm);
        networks.clearAllNetworks();
        networks.setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_WIFI, 0, true, true));
        var caps = ShadowNetworkCapabilities.newInstance();
        Shadows.shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
        networks.setNetworkCapabilities(cm.getActiveNetwork(), caps);
        Settings.Global.putInt(app.getContentResolver(), "adb_wifi_enabled", 1);
    }

    @Test(timeout = 20_000) public void auditLiveHelperUnpair() throws Exception {
        checkLiveHelperUnpair(false);
    }

    @Test(timeout = 20_000) public void staleQrSuccessCannotVetoUnpairPreparation() throws Exception {
        checkLiveHelperUnpair(true);
    }

    private static void checkLiveHelperUnpair(boolean lateQrReport) throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        VdBuiltinActions engine = VdBuiltin.get(app);
        VdHelperConnector connector = VdHelperConnector.get(app);
        Handler work = ReflectionHelpers.getField(engine, "work");
        Handler control = ReflectionHelpers.getField(engine, "control");
        AdbPairingCoordinator pairing = AdbSeamAccess.freshCoordinator(app);
        AdbSeamAccess.MemKeys keys = new AdbSeamAccess.MemKeys();
        Runnable restore = AdbSeamAccess.useMemoryKeys(keys);
        VdHelperConnector.Adbd prior = ReflectionHelpers.getField(connector, "adbd");
        Shadows.shadowOf(work.getLooper()).idle();
        try (LiveHelper old = new LiveHelper(app)) {
            keys.write(new byte[]{1});
            enableWifi(ReflectionHelpers.getField(engine, "app"));
            List<VdBuiltinActions.Result> first = new ArrayList<>();
            engine.stopHelper(first::add);
            old.service.awaitDestroy();
            Shadows.shadowOf(control.getLooper()).idle();
            ShadowLooper.idleMainLooper();
            assertEquals(List.of(VdBuiltinActions.Result.PARTIAL), first);
            AtomicInteger tries = new AtomicInteger();
            ReflectionHelpers.setField(connector, "adbd", (VdHelperConnector.Adbd) guard -> {
                tries.incrementAndGet();
                throw new AdbKeyUnreadableException("test");
            });
            if (lateQrReport) {
                // 旧会话已结束，二维码成功回报才到。它本身不能重启助手，随后的解除仍要独立准备。
                assertEquals(0, pairing.pairedToken());
                VdBuiltin.reportPairing(app, PairSession.PAIRED, PairError.NONE, PairMode.QR,
                        "", 0, 0, false, false, false, true);
                Shadows.shadowOf(work.getLooper()).idle();
                assertTrue(connector.userStopped());
                assertEquals(0, tries.get());
            }
            List<Set<UnpairIssue>> notes = new ArrayList<>();
            engine.unpair(new VdBuiltinActions.Done() {
                @Override public void onDone(VdBuiltinActions.Result r) { throw new AssertionError(r); }
                @Override public void onUnpaired(Set<UnpairIssue> items) { notes.add(items); }
            });
            Shadows.shadowOf(work.getLooper()).idle();
            AdbSeamAccess.snapshotLooper().idle();
            ShadowLooper.idleMainLooper();
            assertEquals(notes.toString() + " " + engine.snapshot(), 1, tries.get());
            assertTrue(old.alive());
            assertTrue(keys.empty());
            assertEquals(1, notes.size());
            assertTrue(notes.toString(), notes.get(0).contains(UnpairIssue.STOP));
            assertNull(engine.snapshot().manualStop);
        } finally {
            if (lateQrReport) VdBuiltin.reportPairing(app, PairSession.NONE, PairError.NONE, PairMode.CODE,
                    "", 0, 0, false, false, false);
            ReflectionHelpers.setField(connector, "adbd", prior);
            restore.run();
            AdbSeamAccess.finishCoordinator(pairing);
        }
    }

    @Test(timeout = 10_000) public void auditLockEdges() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        VdBuiltinActions engine = VdBuiltin.get(app);
        VdHelperConnector connector = VdHelperConnector.get(app);
        Handler work = ReflectionHelpers.getField(engine, "work");
        Shadows.shadowOf(work.getLooper()).idle();
        Object gate = ReflectionHelpers.getField(engine, "prepGate");
        int gen = connector.round().begin(true, 20L);
        assertTrue(gen >= 0);
        assertFalse((Boolean) ReflectionHelpers.callInstanceMethod(engine, "maybeRenew"));
        CountDownLatch returned = new CountDownLatch(1);
        Thread fail = new Thread(() -> {
            ReflectionHelpers.callInstanceMethod(connector, "fail",
                    ReflectionHelpers.ClassParameter.from(int.class, gen),
                    ReflectionHelpers.ClassParameter.from(FailCause.class, FailCause.KEY_BAD),
                    ReflectionHelpers.ClassParameter.from(String.class, "test"));
            returned.countDown();
        });
        try {
            synchronized (gate) {
                fail.start();
                assertTrue("结算不能等准备锁", returned.await(2, TimeUnit.SECONDS));
            }
            assertEquals(HelperRound.Phase.FAILED, connector.round().phase());
        } finally {
            fail.join(2_000);
            Shadows.shadowOf(work.getLooper()).idle();
            connector.round().stop();
            ReflectionHelpers.callInstanceMethod(ReflectionHelpers.getField(engine, "prefs"), "clearPairingProblems");
        }
    }

    // 控制线程唤醒时也可能短暂阻塞。用同一份 JVM 快照核对状态、目标锁和持锁的失败回调线程。
    private static void assertBlockedOnConnector(Thread control, VdHelperConnector connector, long owner)
            throws Exception {
        // Android 的编译类库不含 java.lang.management，宿主 JVM 上通过公开接口取 ThreadInfo。
        Object threads = Class.forName("java.lang.management.ManagementFactory")
                .getMethod("getThreadMXBean").invoke(null);
        Method sample = Class.forName("java.lang.management.ThreadMXBean")
                .getMethod("getThreadInfo", long.class, int.class);
        Class<?> type = Class.forName("java.lang.management.ThreadInfo");
        String lock = connector.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(connector));
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
        Object info;
        do {
            info = sample.invoke(threads, control.getId(), 8);
            if (info == null) break;
            if (type.getMethod("getThreadState").invoke(info) == Thread.State.BLOCKED
                    && lock.equals(type.getMethod("getLockName").invoke(info))
                    && (long) type.getMethod("getLockOwnerId").invoke(info) == owner) return;
            Thread.sleep(5);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("控制线程未阻塞在失败回调持有的连接器锁上：" + info);
    }

    @Test(timeout = 20_000) public void auditCycle() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        VdBuiltinActions engine = VdBuiltin.get(app);
        VdHelperConnector connector = VdHelperConnector.get(app);
        Handler work = ReflectionHelpers.getField(engine, "work");
        Handler control = ReflectionHelpers.getField(engine, "control");
        Shadows.shadowOf(work.getLooper()).idle();
        enableWifi(ReflectionHelpers.getField(engine, "app"));
        VdHelperConnector.Adbd prior = ReflectionHelpers.getField(connector, "adbd");
        VdHelperConnector.Events events = ReflectionHelpers.getField(connector, "events");
        boolean stopped = connector.userStopped();
        Object previous = ReflectionHelpers.getField(connector, "lastStop");
        ReflectionHelpers.setField(connector, "userStopped", false);
        CountDownLatch run = new CountDownLatch(1), arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1), returned = new CountDownLatch(1);
        AtomicLong callbackThread = new AtomicLong();
        ReflectionHelpers.setField(connector, "adbd", (VdHelperConnector.Adbd) guard -> {
            if (!run.await(5, TimeUnit.SECONDS)) throw new AssertionError();
            throw new AdbKeyUnreadableException("test");
        });
        connector.setEvents(new VdHelperConnector.Events() {
            @Override public void onChanged() {
                boolean terminal = connector.round().phase() == HelperRound.Phase.FAILED;
                if (terminal) {
                    callbackThread.set(Thread.currentThread().getId());
                    arrived.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError();
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                }
                events.onChanged();
                if (terminal) returned.countDown();
            }
            @Override public void onAdbdConnected(long at) { events.onAdbdConnected(at); }
            @Override public HelperRound.AfterLost onLost(long up, int n) { return events.onLost(up, n); }
        });
        try {
            engine.prepare(VdBuiltinActions.Trigger.FOREGROUND);
            Shadows.shadowOf(work.getLooper()).idle();
            Object renewWait = ReflectionHelpers.getField(engine, "renewWait");
            assertTrue((Boolean) ReflectionHelpers.callInstanceMethod(renewWait, "waiting"));
            run.countDown();
            boolean failed = arrived.await(5, TimeUnit.SECONDS);
            assertTrue(engine.snapshot() + " " + connector.round(), failed);
            List<VdBuiltinActions.Result> replies = new ArrayList<>();
            engine.stopHelper(replies::add);
            assertBlockedOnConnector(control.getLooper().getThread(), connector, callbackThread.get());
            release.countDown();
            assertTrue("助手连接线程死锁", returned.await(2, TimeUnit.SECONDS));
            Shadows.shadowOf(control.getLooper()).idle();
            Shadows.shadowOf(work.getLooper()).idle();
            ShadowLooper.idleMainLooper();
            assertEquals(List.of(VdBuiltinActions.Result.OK), replies);
            assertFalse((Boolean) ReflectionHelpers.callInstanceMethod(renewWait, "waiting"));
            Object gate = ReflectionHelpers.getField(engine, "prepGate");
            long ticket = ReflectionHelpers.callInstanceMethod(gate, "beginUnpair");
            assertTrue(ticket > 0);
            ReflectionHelpers.callInstanceMethod(gate, "endUnpair");
        } finally {
            run.countDown();
            release.countDown();
            connector.setEvents(events);
            ReflectionHelpers.setField(connector, "adbd", prior);
            ReflectionHelpers.setField(connector, "lastStop", previous);
            ReflectionHelpers.setField(connector, "manualStopGeneration", -1);
            ReflectionHelpers.setField(connector, "userStopped", stopped);
            ReflectionHelpers.callInstanceMethod(ReflectionHelpers.getField(engine, "prefs"), "clearPairingProblems");
        }
    }
}
