package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.Handler;
import android.provider.Settings;

import com.jinyule.mirror.sender.a11y.A11yList;
import com.jinyule.mirror.sender.a11y.A11ySwitch;
import com.jinyule.mirror.sender.adb.AdbIdentitySource;
import com.jinyule.mirror.sender.adb.AdbKeyStore.ClearResult;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.UnpairIssue;
import com.jinyule.mirror.sender.adb.AdbPairingCoordinator;
import com.jinyule.mirror.sender.adb.AdbPairingSession;
import com.jinyule.mirror.sender.adb.AdbSeamAccess;
import com.jinyule.mirror.sender.adb.AndroidAdb;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 接缝（WP-P1-int 检视修复合并）：引擎 {@code unpair} 的真实几步接到 ENG-B 的配对层上——
 * 同步封住会话（ENG-B onUnpaired）→ 经助手收回 → 停助手 → 清钥匙、已配对标记和会话号（AndroidAdb.forget）再清引擎记录。
 * 收回、停助手换成记录用的假实现，封住和清钥匙走真的。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class VdBuiltinUnpairSeamTest {
    @Test public void noHelperStillReportsListedAccessibilityWithoutChangingIt() throws Exception {
        VdBuiltinEngine engine = VdBuiltinEngine.get(RuntimeEnvironment.getApplication());
        AdbPairingCoordinator c = AdbSeamAccess.freshCoordinator(RuntimeEnvironment.getApplication());
        Context app = AdbSeamAccess.appOf(c);
        Runnable restore = AdbSeamAccess.useMemoryKeys(new AdbSeamAccess.MemKeys());
        try {
            AndroidAdb.forget(app);
            assertFalse(AndroidAdb.paired(app)); // 无配对，准备不会发起连接
            Handler work = ReflectionHelpers.getField(engine, "work");
            for (boolean listed : new boolean[]{false, true}) {
                Settings.Secure.putString(app.getContentResolver(), A11yList.KEY,
                        listed ? A11ySwitch.component(app) : "");
                assertEquals(listed, A11ySwitch.listed(app));
                List<java.util.Set<UnpairIssue>> calls = new ArrayList<>();
                engine.unpair(new VdBuiltinActions.Done() {
                    @Override public void onDone(VdBuiltinActions.Result result) { throw new AssertionError(result); }
                    @Override public void onUnpaired(java.util.Set<UnpairIssue> issues) { calls.add(issues); }
                });
                Shadows.shadowOf(work.getLooper()).idle();
                ShadowLooper.idleMainLooper();
                EnumSet<UnpairIssue> expected = EnumSet.of(UnpairIssue.SECURE_SETTINGS, UnpairIssue.BATTERY);
                if (listed) expected.add(UnpairIssue.ACCESSIBILITY);
                assertEquals(List.of(expected), calls);
                assertEquals(listed, A11ySwitch.listed(app));
            }
        } finally {
            Settings.Secure.putString(app.getContentResolver(), A11yList.KEY, null);
            finish(c, restore);
        }
    }

    @Test public void unpairSealsSynchronouslyThenRevokesStopsAndForgets() throws Exception {
        VdBuiltin.get(RuntimeEnvironment.getApplication());
        AdbPairingCoordinator c = AdbSeamAccess.freshCoordinator(RuntimeEnvironment.getApplication());
        Context app = AdbSeamAccess.appOf(c);
        AdbSeamAccess.MemKeys keys = new AdbSeamAccess.MemKeys();
        Runnable restore = AdbSeamAccess.useMemoryKeys(keys);
        try {
            // 已经配好过（会话 5），现在又在重新配对，配对还在途
            AndroidAdb.forget(app);
            assertTrue(AndroidAdb.commitPairing(app, AndroidAdb.pairingKey(app), 5));
            assertTrue(AndroidAdb.paired(app));
            AdbSeamAccess.InFlight f = AdbSeamAccess.startBlockedPairing(c);
            AdbIdentitySource.PairingKey before = AndroidAdb.pairingKey(app);

            List<String> order = new ArrayList<>();
            AtomicReference<String> wrong = new AtomicReference<>();
            VdBuiltinEngine.UnpairSteps steps = VdBuiltinEngine.realUnpairSteps(app, () -> {
                order.add("revoke");
                // 封住是同步的：收回开始前会话已结束、代次已加一
                if (c.session().phase != AdbPairingSession.Phase.IDLE) wrong.set("收回时会话还开着：" + c.session());
                if (AdbSeamAccess.pairGen(c) <= f.gen) wrong.set("收回时配对代次没变");
                // 收回要经助手连 adbd：钥匙和标记这时还得在
                if (!AndroidAdb.paired(app) || keys.empty()) wrong.set("收回前就清了钥匙或标记");
                return false;
            }, () -> {
                order.add("stop");
                if (!AndroidAdb.paired(app)) wrong.set("停助手前就清了标记");
            }, () -> {
                order.add("clear");
                if (AndroidAdb.paired(app) || !keys.empty()) wrong.set("清引擎记录时钥匙或标记还在");
            });
            boolean[] partial = new boolean[1];
            // 引擎在 work 线程上做（ENG-B：onUnpaired 同步，别在主线程调）
            Thread work = new Thread(() -> partial[0] = VdBuiltinEngine.unpairSteps(steps));
            work.start();
            work.join(10_000);

            assertNull(wrong.get(), wrong.get());
            assertEquals(List.of("revoke", "stop", "clear"), order);
            assertFalse(partial[0]);
            assertFalse(AndroidAdb.paired(app));
            assertEquals(-1, AndroidAdb.pairedSession(app));
            assertTrue(keys.empty());
            assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);

            // 在途的那次：被取消；之后再晚到的「成功」丢掉，不把已配对标记写回来；解除前取的钥匙也提交不了
            f.release();
            try {
                f.job.get(5, TimeUnit.SECONDS);
            } catch (CancellationException | ExecutionException ignored) {
                // 取消或失败都行
            }
            Thread.sleep(100);
            AdbSeamAccess.idleAll();
            assertFalse(AdbSeamAccess.deliverSuccess(c, f.session, f.gen, before));
            assertFalse(AndroidAdb.commitPairing(app, before, f.session));
            AdbSeamAccess.idleAll();
            assertFalse(AndroidAdb.paired(app));
            assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
        } finally {
            finish(c, restore);
        }
    }

    @Test public void failedMemoryClearReachesUnpairCallbackAndStillClearsEngineRecords() throws Exception {
        VdBuiltin.get(RuntimeEnvironment.getApplication());
        AdbPairingCoordinator c = AdbSeamAccess.freshCoordinator(RuntimeEnvironment.getApplication());
        Context app = AdbSeamAccess.appOf(c);
        AdbSeamAccess.MemKeys keys = new AdbSeamAccess.MemKeys();
        Runnable restore = AdbSeamAccess.useMemoryKeys(keys);
        try {
            keys.write(new byte[]{1});
            keys.clearResult = ClearResult.FAILED;
            List<String> order = new ArrayList<>();
            EnumSet<UnpairIssue> issues = EnumSet.of(UnpairIssue.EXPIRY);
            VdBuiltinEngine.UnpairSteps steps = VdBuiltinEngine.realUnpairSteps(app, () -> true,
                    () -> order.add("stop"), () -> order.add("clear"));
            Thread work = new Thread(() -> VdBuiltinEngine.unpairSteps(steps, issues));
            work.start();
            work.join(10_000);
            assertFalse(work.isAlive());
            assertEquals(List.of("stop", "clear"), order);
            assertFalse(keys.empty());
            assertFalse(c.unpairing());
            assertEquals(EnumSet.of(UnpairIssue.EXPIRY, UnpairIssue.LOCAL_FAILED), issues);
            AtomicReference<VdBuiltinActions.Result> result = new AtomicReference<>();
            VdBuiltinActions.Done done = result::set;
            done.onUnpaired(issues);
            assertEquals(VdBuiltinActions.Result.PARTIAL, result.get());
        } finally {
            finish(c, restore);
        }
    }

    @Test public void revokeThrowingStillStopsAndForgets() throws Exception {
        VdBuiltin.get(RuntimeEnvironment.getApplication());
        AdbPairingCoordinator c = AdbSeamAccess.freshCoordinator(RuntimeEnvironment.getApplication());
        Context app = AdbSeamAccess.appOf(c);
        AdbSeamAccess.MemKeys keys = new AdbSeamAccess.MemKeys();
        Runnable restore = AdbSeamAccess.useMemoryKeys(keys);
        try {
            AndroidAdb.forget(app);
            assertTrue(AndroidAdb.commitPairing(app, AndroidAdb.pairingKey(app), 9));
            List<String> order = new ArrayList<>();
            VdBuiltinEngine.UnpairSteps steps = VdBuiltinEngine.realUnpairSteps(app, () -> {
                throw new IllegalStateException("助手出错");
            }, () -> order.add("stop"), () -> order.add("clear"));
            boolean[] partial = new boolean[1];
            Thread work = new Thread(() -> partial[0] = VdBuiltinEngine.unpairSteps(steps));
            work.start();
            work.join(10_000);
            assertTrue("收回出错按部分没收回报", partial[0]);
            assertEquals(List.of("stop", "clear"), order);
            assertFalse(AndroidAdb.paired(app));
            assertEquals(-1, AndroidAdb.pairedSession(app));
            assertTrue(keys.empty());
        } finally {
            finish(c, restore);
        }
    }

    /**
     * 今晚复检 M3：「解除中」从引擎 unpair 一开头（排进 work 之前）就开始，封住用的是同一个句柄，清完钥匙和引擎记录之后
     * 才结束（AndroidAdb.forget 不再结束它）。
     */
    @Test public void unpairingHoldStartsAtTheEntryAndEndsAfterTheRecordsAreCleared() throws Exception {
        VdBuiltin.get(RuntimeEnvironment.getApplication());
        AdbPairingCoordinator c = AdbSeamAccess.freshCoordinator(RuntimeEnvironment.getApplication());
        Context app = AdbSeamAccess.appOf(c);
        AdbSeamAccess.MemKeys keys = new AdbSeamAccess.MemKeys();
        Runnable restore = AdbSeamAccess.useMemoryKeys(keys);
        try {
            AndroidAdb.forget(app);
            assertTrue(AndroidAdb.commitPairing(app, AndroidAdb.pairingKey(app), 7));
            // 引擎 unpair 的入口：调用线程上同步拿句柄（work 还没轮到）
            AdbPairingCoordinator.Unpairing u = EngBHooks.beginUnpairing(app);
            assertTrue("入口一调就算解除中", c.unpairing());
            AtomicReference<String> wrong = new AtomicReference<>();
            VdBuiltinEngine.UnpairSteps steps = VdBuiltinEngine.realUnpairSteps(app, u, () -> false, () -> { }, () -> {
                // 清引擎记录时（AndroidAdb.forget 已经做完）还在解除中
                if (!c.unpairing()) wrong.set("清钥匙就结束了解除中");
            });
            Thread work = new Thread(() -> VdBuiltinEngine.unpairSteps(steps));
            work.start();
            work.join(10_000);
            assertNull(wrong.get(), wrong.get());
            assertFalse("清完记录后结束解除中", c.unpairing());
            assertFalse(AndroidAdb.paired(app));
        } finally {
            finish(c, restore);
        }
    }

    private static void finish(AdbPairingCoordinator c, Runnable restore) throws InterruptedException {
        try {
            AdbSeamAccess.finishCoordinator(c);
        } finally {
            restore.run();
        }
    }
}
