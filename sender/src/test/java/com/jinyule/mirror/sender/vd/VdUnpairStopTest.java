package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.DeadObjectException;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;

import com.jinyule.mirror.sender.adb.AdbKeyStore.ClearResult;
import com.jinyule.mirror.sender.adb.AdbPairingCoordinator;
import com.jinyule.mirror.sender.adb.AdbSeamAccess;
import com.jinyule.mirror.sender.vd.builtin.HelperRound;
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
import org.robolectric.util.ReflectionHelpers;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 从解除入口走到主线程回调。只在内存装入已就绪的假服务，不启动连接或发现。 */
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
}
