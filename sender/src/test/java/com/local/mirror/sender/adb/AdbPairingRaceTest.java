package com.local.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;

import com.local.mirror.sender.CopyPairNotif;
import com.local.mirror.sender.vd.builtin.VdBuiltin;
import com.local.mirror.sender.vd.builtin.VdBuiltinLocks;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowSystemClock;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 集成复检 REVIEW-p1-fix-engine 配对侧（F4、F5、F9、F10、F13）的竞态和场景，在真框架上跑（Robolectric）。
 * 真正的 adbd 握手换成假的（{@link AdbPairingCoordinator#portPairer}），钥匙在内存里。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class AdbPairingRaceTest {
    private static final int PORT = 40001;

    private Context app;
    private AdbPairingCoordinator c;
    private Runnable restoreKeys;
    private final AtomicInteger pairs = new AtomicInteger();
    private AdbPairingCoordinator.Handshake oldHandshake;
    private AdbPairingCoordinator.PortPairer oldPairer;
    private AndroidAdb.PairedMarker oldMarker;

    @Before public void setUp() throws Exception {
        oldHandshake = AdbPairingCoordinator.handshake;
        oldPairer = AdbPairingCoordinator.portPairer;
        oldMarker = AndroidAdb.pairedMarker;
        restoreKeys = AdbSeamAccess.useMemoryKeys(new AdbSeamAccess.MemKeys());
        // 默认：配对一下就成
        AdbPairingCoordinator.portPairer = (id, port, code, t, d) -> pairs.incrementAndGet();
        fresh();
        resetGate();
    }

    private void fresh() throws Exception {
        VdBuiltin.get(RuntimeEnvironment.getApplication());
        c = AdbSeamAccess.freshCoordinator(RuntimeEnvironment.getApplication());
        app = c.appContext();
        // 后台寻找：不去碰系统的 NSD，等到超时或被停止
        c.setPortSource((f, timeoutMs) -> {
            Thread.sleep(Math.min(timeoutMs, 60_000L));
            return Collections.emptyList();
        });
        AndroidAdb.forget(app);
        // 先把钥匙造好（RSA-2048），后面的计时不含这一段
        AndroidAdb.pairingKey(app);
    }

    @After public void tearDown() throws InterruptedException {
        AdbPairingCoordinator.handshake = oldHandshake;
        AdbPairingCoordinator.portPairer = oldPairer;
        AndroidAdb.pairedMarker = oldMarker;
        AdbPairingCoordinator.setHelperBridge(null);
        if (c != null) {
            runOff(c::end);
            idleAll();
        }
        restoreKeys.run();
        AdbSeamAccess.dropCoordinator();
        resetGate();
    }

    // —— F4 ——

    /**
     * F4：排锁 / 等退避期间停止了配对，而中断没送到（不可中断地等锁、或者途中把中断标记吞了）：拿到锁后要复查代次，
     * 不再握手。修之前 body 照样去握手。
     */
    @Test public void stoppedWhileQueuedForHandshakeDoesNotHandshake() throws Exception {
        CountDownLatch queued = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> bodyThrew = new AtomicReference<>();
        AdbPairingCoordinator.handshake = body -> {
            queued.countDown();
            try {
                while (true) {
                    try {
                        if (release.await(10, TimeUnit.SECONDS)) break;
                    } catch (InterruptedException lost) {
                        // 模拟中断丢了
                    }
                }
                Thread.interrupted();
                try {
                    body.call();
                } catch (Exception e) {
                    bodyThrew.set(e);
                    throw e;
                }
            } finally {
                done.countDown();
            }
        };
        Future<Boolean> job = submitOff(AdbPairingDeadline.NONE);
        assertTrue(queued.await(5, TimeUnit.SECONDS));
        int gen = c.pairGen();
        runOff(c::end);
        assertTrue(c.pairGen() > gen);
        release.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals("代次变了就不握手", 0, pairs.get());
        assertTrue(bodyThrew.get() instanceof AdbPairingCoordinator.Abandoned);
        assertTrue(job.isCancelled());
        idleAll();
        assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
    }

    /**
     * F4 / F5：配对在握手锁里睡退避（这里 1 秒），醒来时广播的截止时间已经过了：不再握手，也不把这次记进共享退避；
     * 会话按「这次没配上」结算，不停在配对中。用的是 ENG-A 真的 withAdbdHandshake。
     */
    @Test public void deadlinePassedDuringBackoffSkipsHandshake() throws Exception {
        long now = SystemClock.elapsedRealtime();
        VdBuiltinLocks.GATE.onHandshakeFailed(now);
        int failures = VdBuiltinLocks.GATE.handshakeFailures();
        assertTrue(VdBuiltinLocks.GATE.backoffLeft(now) > 0);
        AdbPairingDeadline d = new AdbPairingDeadline(now + 1_200);
        Future<Boolean> job = submitOff(d);
        // 退避期间时间过去了 2 秒（越过了截止时间）
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2));
        assertFalse(job.get(5, TimeUnit.SECONDS));
        assertEquals("截止时间过了就不握手", 0, pairs.get());
        assertEquals("自己放弃的不记共享退避", failures, VdBuiltinLocks.GATE.handshakeFailures());
        AdbPairingSession s = c.session();
        assertEquals(AdbPairingSession.Phase.WAITING, s.phase);
        assertEquals(AdbPairingFailure.PAIR_FAILED, s.failure);
    }

    /** F4：配对握手成功也是 adbd 握手成功：清掉共享的失败计数（不动「最近一次成功连接」）。 */
    @Test public void pairingSuccessClearsSharedHandshakeFailures() throws Exception {
        long now = SystemClock.elapsedRealtime();
        VdBuiltinLocks.GATE.onHandshakeFailed(now);
        VdBuiltinLocks.GATE.onHandshakeFailed(now);
        assertTrue(VdBuiltinLocks.GATE.handshakeFailures() >= 2);
        ShadowSystemClock.advanceBy(Duration.ofMinutes(2));
        long lastOk = VdBuiltinLocks.GATE.lastOkAt();
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        assertEquals(1, pairs.get());
        assertEquals(0, VdBuiltinLocks.GATE.handshakeFailures());
        assertEquals(0, VdBuiltinLocks.GATE.backoffLeft(SystemClock.elapsedRealtime()));
        assertEquals(lastOk, VdBuiltinLocks.GATE.lastOkAt());
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
    }

    // —— F5 ——

    /**
     * F5：填码广播等满了还没配完：截止时间一路传到连接（每一步的超时不超过剩下的），广播结束时撤掉同一份工作——
     * 连接马上关掉、会话当场按「这次没配上」结算，被关掉的握手不记共享退避。修之前广播走了，配对还在后台连着。
     */
    @Test public void broadcastEndWithdrawsTheSamePairing() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        AtomicInteger stepTimeout = new AtomicInteger(-1);
        AdbPairingCoordinator.portPairer = (id, port, code, t, d) -> {
            stepTimeout.set(t);
            d.register(closed::countDown);
            try {
                closed.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new AdbPairingException(AdbPairingException.Reason.TLS_FAILED, "连接被关掉了");
        };
        // 通知里没带（可信的）端口：再找一次就找到；之后的后台寻找什么都找不到
        AtomicInteger finds = new AtomicInteger();
        c.setPortSource((f, timeoutMs) -> {
            if (finds.getAndIncrement() == 0) return Collections.singletonList(PORT);
            Thread.sleep(Math.min(timeoutMs, 60_000L));
            return Collections.emptyList();
        });
        int failures = VdBuiltinLocks.GATE.handshakeFailures();
        // 广播 6.5 秒前就收到了：只剩 1.5 秒
        long t0 = SystemClock.elapsedRealtime() - AdbPairingCodeReceiver.HOLD_MS + 1_500;
        String how = handleOff(codeIntent("123456"), t0);
        assertTrue(how, how.contains("撤掉"));
        assertTrue("连接被撤掉", closed.await(2, TimeUnit.SECONDS));
        assertTrue("连接的超时不超过剩下的时间：" + stepTimeout.get(), stepTimeout.get() > 0 && stepTimeout.get() <= 1_500);
        AdbPairingSession s = c.session();
        assertEquals(AdbPairingSession.Phase.WAITING, s.phase);
        assertEquals(AdbPairingFailure.PAIR_FAILED, s.failure);
        Thread.sleep(200);
        idleAll();
        assertEquals(failures, VdBuiltinLocks.GATE.handshakeFailures());
        assertEquals(AdbPairingFailure.PAIR_FAILED, c.session().failure);
    }

    /** F5：候选都连不上时再找配对弹框也按截止时间算；剩下的不够就不找。 */
    @Test public void refindIsBoundedByDeadline() throws Exception {
        // 配对后的「再找」最多 REFIND_MS；后台寻找按会话窗口，一次 60 秒，两者分得开
        List<Long> refinds = new CopyOnWriteArrayList<>();
        c.setPortSource((f, timeoutMs) -> {
            if (timeoutMs <= AdbPairingCoordinator.REFIND_MS) {
                refinds.add(timeoutMs);
                return Collections.emptyList();
            }
            Thread.sleep(Math.min(timeoutMs, 60_000L));
            return Collections.emptyList();
        });
        long now = SystemClock.elapsedRealtime();
        assertFalse(submitOff(new AdbPairingDeadline(now + 2_000), null).get(5, TimeUnit.SECONDS));
        assertEquals(1, refinds.size());
        assertTrue("再找的时长：" + refinds, refinds.get(0) > 0 && refinds.get(0) <= 2_000);
        assertEquals(AdbPairingFailure.NO_WINDOW, c.session().failure);

        // 只剩 0.3 秒：不再找
        runOff(c::end);
        refinds.clear();
        now = SystemClock.elapsedRealtime();
        assertFalse(submitOff(new AdbPairingDeadline(now + 300), null).get(5, TimeUnit.SECONDS));
        assertTrue(refinds.toString(), refinds.isEmpty());
        assertEquals(AdbPairingFailure.NO_WINDOW, c.session().failure);
    }

    /** F5：配对成功后起助手时引擎给回的窗口，广播结束（startHelperAfterPairing 返回）时撤掉。修之前窗口被丢掉。 */
    @Test public void helperWindowClosedWhenBroadcastEnds() throws Exception {
        AtomicBoolean windowClosed = new AtomicBoolean();
        AtomicLong gave = new AtomicLong();
        AdbPairingCoordinator.setHelperBridge(new FakeBridge() {
            @Override
            public VdBuiltin.Window startAfterPairing(long safeWindowMs) {
                gave.set(safeWindowMs);
                return () -> windowClosed.set(true);
            }
        });
        fresh();
        AtomicReference<AdbPairingHelperBridge.Stage> st = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                st.set(c.startHelperAfterPairing(300));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        t.start();
        Thread.sleep(150);
        assertFalse("还在等助手时窗口开着", windowClosed.get());
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1));
        t.join(5_000);
        assertEquals(AdbPairingHelperBridge.Stage.PREPARING, st.get());
        assertEquals(300, gave.get());
        assertTrue("广播结束时撤掉窗口", windowClosed.get());
    }

    // —— F9 ——

    /**
     * F9：解除配对期间（封住之后、清钥匙之前）来的开始和填码：开始推迟到解除做完，填码不收——不会出现「钥匙和标记都清了，
     * 新会话却停在准备中」。解除做完（AndroidAdb.forget）时推迟的开始接着做。
     */
    @Test public void beginAndSubmitDuringUnpairWaitForIt() throws Exception {
        AdbPairingCoordinator.Unpairing[] h = new AdbPairingCoordinator.Unpairing[1];
        runOff(() -> h[0] = c.onUnpaired());
        assertTrue(c.unpairing());
        int id = c.session().id;

        runOff(c::begin);
        idleAll();
        assertEquals("解除中不开始", AdbPairingSession.Phase.IDLE, c.session().phase);
        Future<Boolean> job = submitOff(AdbPairingDeadline.NONE);
        assertNull("解除中不收填码", job);
        assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
        assertEquals(id, c.session().id);
        assertEquals(0, pairs.get());

        // 解除做完：钥匙、标记清掉，推迟的开始接着做（Robolectric 里没有通知权限、没连 Wi‑Fi → 开始不成，结果是失败）
        AndroidAdb.forget(app);
        assertFalse(c.unpairing());
        idleAll();
        assertEquals("推迟的开始做了", AdbPairingSession.Phase.FAILED, c.session().phase);
        h[0].close();
        assertFalse(c.unpairing());

        // 现在能正常配对
        runOff(c::end);
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        assertTrue(AndroidAdb.paired(app));
    }

    /** F9：解除出错没走到 forget：调用方 close 结束「解除中」；都没有的话兜底时间到了自动结束。中途停止取消推迟的开始。 */
    @Test public void unpairHoldEndsOnCloseOrGuard() throws Exception {
        AdbPairingCoordinator.Unpairing[] h = new AdbPairingCoordinator.Unpairing[1];
        runOff(() -> h[0] = c.onUnpaired());
        runOff(c::begin);
        runOff(c::end);
        h[0].close();
        h[0].close();
        assertFalse(c.unpairing());
        idleAll();
        assertEquals("停止过：推迟的开始不再做", AdbPairingSession.Phase.IDLE, c.session().phase);

        runOff(() -> h[0] = c.onUnpaired());
        assertTrue(c.unpairing());
        ShadowLooper.idleMainLooper(AdbPairingCoordinator.UNPAIR_HOLD_MAX_MS - 1_000, TimeUnit.MILLISECONDS);
        idleAll();
        assertTrue(c.unpairing());
        ShadowLooper.idleMainLooper(2_000, TimeUnit.MILLISECONDS);
        idleAll();
        assertFalse(c.unpairing());
    }

    // —— F10 ——

    /**
     * F10：引擎在主线程上回调助手阶段：只投递到配对线程，不在主线程上拿协调者的锁（修之前这里会卡住，
     * 同步落盘、发通知）。投递过去以后照常换成「设置好了」。
     */
    @Test public void helperStageCallbackOnMainDoesNotBlock() throws Exception {
        AtomicReference<AdbPairingHelperBridge.Listener> listener = new AtomicReference<>();
        AdbPairingCoordinator.setHelperBridge(new FakeBridge() {
            @Override
            public void setListener(Listener l) {
                listener.set(l);
            }
        });
        fresh();
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);

        CountDownLatch held = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (c) {
                held.countDown();
                try {
                    Thread.sleep(800);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));
        assertTrue(Looper.myLooper() == Looper.getMainLooper());
        long t = System.nanoTime();
        listener.get().onHelperStage(AdbPairingHelperBridge.Stage.READY);
        long ms = (System.nanoTime() - t) / 1_000_000;
        assertTrue("主线程回调用了 " + ms + " ms", ms < 300);
        holder.join(5_000);
        idleAll();
        assertEquals(AdbPairingSession.Phase.DONE, c.session().phase);
    }

    // —— 走查 WALK-P1 #11：重新配对成功后误报 N9 ——

    /**
     * 重新配对成功的那一刻，引擎还没在自己的线程上清掉上一轮的失败，先发出的快照里助手还是「配对失效」。
     * 这份旧快照不能把会话改成「出问题」（N9，会响）；引擎换了新一轮（准备中）之后的失败才算这次的。
     * 修之前收到旧快照就马上 PREPARING → PROBLEM、发 N9。
     */
    @Test public void staleRevokedSnapshotAfterRepairDoesNotRaiseN9() throws Exception {
        AtomicReference<AdbPairingHelperBridge.Listener> listener = new AtomicReference<>();
        AdbPairingCoordinator.setHelperBridge(new FakeBridge() {
            @Override
            public void setListener(Listener l) {
                listener.set(l);
            }
        });
        fresh();
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);

        // 上一轮的旧快照：助手失败、配对失效
        listener.get().onHelperStage(AdbPairingHelperBridge.Stage.REVOKED);
        idleAll();
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
        assertNull(c.session().failure);
        assertNotEquals(CopyPairNotif.N_PAIR_PROBLEM_TITLE, shownTitle());

        // 引擎清掉旧的一轮、开始准备：之后这一轮真的被拒，才报 P7（N9）
        listener.get().onHelperStage(AdbPairingHelperBridge.Stage.PREPARING);
        idleAll();
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
        listener.get().onHelperStage(AdbPairingHelperBridge.Stage.REVOKED);
        idleAll();
        assertEquals(AdbPairingSession.Phase.PROBLEM, c.session().phase);
        assertEquals(AdbPairingFailure.REVOKED, c.session().failure);
        assertEquals(CopyPairNotif.N_PAIR_PROBLEM_TITLE, shownTitle());
    }

    /** 同一件事的后台路径：填码广播里配对成功后轮询助手阶段，旧的「配对失效」不当结果，接着等到这一轮就绪。 */
    @Test public void broadcastWaitSkipsStaleFailureUntilNewRound() throws Exception {
        AtomicInteger polls = new AtomicInteger();
        AdbPairingCoordinator.setHelperBridge(new FakeBridge() {
            @Override
            public Stage stage() {
                int n = polls.getAndIncrement();
                if (n < 3) return Stage.REVOKED;
                if (n < 5) return Stage.PREPARING;
                return Stage.READY;
            }
        });
        fresh();
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        AtomicReference<AdbPairingHelperBridge.Stage> st = new AtomicReference<>();
        runOff(() -> {
            try {
                st.set(c.startHelperAfterPairing(5_000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertEquals(AdbPairingHelperBridge.Stage.READY, st.get());
        assertEquals(AdbPairingSession.Phase.DONE, c.session().phase);
    }

    private String shownTitle() {
        android.app.NotificationManager nm = app.getSystemService(android.app.NotificationManager.class);
        android.app.Notification n = Shadows.shadowOf(nm).getNotification(AdbPairingNotifier.ID);
        if (n == null) return null;
        CharSequence t = n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE);
        return t == null ? null : t.toString();
    }

    // —— F13 ——

    /** F13：已配对标记没落盘：不算配好（会话不进准备助手），按实际落盘的结果结算。 */
    @Test public void pairedMarkNotPersistedIsNotSuccess() throws Exception {
        AtomicInteger writes = new AtomicInteger();
        AndroidAdb.pairedMarker = (ctx, sid) -> {
            writes.incrementAndGet();
            return false;
        };
        assertFalse(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        assertEquals(1, pairs.get());
        assertEquals(1, writes.get());
        assertFalse(AndroidAdb.paired(app));
        AdbPairingSession s = c.session();
        assertNotEquals(AdbPairingSession.Phase.PREPARING, s.phase);
        assertEquals(AdbPairingSession.Phase.WAITING, s.phase);
        assertEquals(AdbPairingFailure.PAIR_FAILED, s.failure);

        // 落盘恢复正常后再填一次：算配好
        AndroidAdb.pairedMarker = oldMarker;
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        assertTrue(AndroidAdb.paired(app));
        assertEquals(c.session().id, AndroidAdb.pairedSession(app));
    }

    // —— 工具 ——

    /** 从后台线程填码（带端口），同填码广播。 */
    private Future<Boolean> submitOff(AdbPairingDeadline d) throws InterruptedException {
        return submitOff(d, PORT);
    }

    @SuppressWarnings("unchecked")
    private Future<Boolean> submitOff(AdbPairingDeadline d, Integer port) throws InterruptedException {
        Future<Boolean>[] job = new Future[1];
        runOff(() -> job[0] = c.submit("123456", port, null, true, d));
        return job[0];
    }

    private String handleOff(Intent intent, long t0) throws InterruptedException {
        String[] out = new String[1];
        runOff(() -> out[0] = AdbPairingCodeReceiver.handle(app, intent, t0));
        return out[0];
    }

    private static Intent codeIntent(String code) {
        Intent i = new Intent(AdbPairingNotifier.ACTION_CODE);
        Bundle b = new Bundle();
        b.putCharSequence(AdbPairingNotifier.KEY_CODE, code);
        RemoteInput.addResultsToIntent(new RemoteInput[] {new RemoteInput.Builder(AdbPairingNotifier.KEY_CODE).build()}, i, b);
        return i;
    }

    private static void runOff(Runnable r) throws InterruptedException {
        AtomicReference<Throwable> err = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                r.run();
            } catch (Throwable e) {
                err.set(e);
            }
        });
        t.start();
        t.join(15_000);
        if (err.get() != null) throw new AssertionError(err.get());
    }

    private static void idleAll() {
        for (Looper l : ShadowLooper.getAllLoopers()) Shadows.shadowOf(l).idle();
    }

    private static void resetGate() {
        VdBuiltinLocks.GATE.onConnected(VdBuiltinLocks.GATE.lastOkAt());
    }

    /** 假的「配对后准备助手」：一直在准备中。 */
    private static class FakeBridge implements AdbPairingHelperBridge {
        @Override
        public VdBuiltin.Window startAfterPairing(long safeWindowMs) {
            return () -> { };
        }

        @Override
        public Stage stage() {
            return Stage.PREPARING;
        }

        @Override
        public void setListener(Listener l) {
        }
    }
}
