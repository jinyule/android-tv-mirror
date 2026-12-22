package com.jinyule.mirror.sender.adb;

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

import com.jinyule.mirror.sender.CopyPairNotif;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinLocks;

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
        // 先在广播里配上（后台填码不自己起助手）
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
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

        // 今晚复检 M3：清完钥匙（forget）还不算做完，引擎清完记录、在 finally 里 close 才结束
        AndroidAdb.forget(app);
        assertTrue("forget 不结束解除中", c.unpairing());
        idleAll();
        assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
        // 解除做完：推迟的开始接着做（Robolectric 里没有通知权限、没连 Wi‑Fi → 开始不成，结果是失败）
        h[0].close();
        assertFalse(c.unpairing());
        idleAll();
        assertEquals("推迟的开始做了", AdbPairingSession.Phase.FAILED, c.session().phase);

        // 现在能正常配对
        runOff(c::end);
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        assertTrue(AndroidAdb.paired(app));
    }

    /**
     * F9 / 今晚复检 M3：只有 close 结束「解除中」，没有到点自动放行（解除卡住时不能让新会话先开起来）。中途停止取消推迟的开始。
     */
    @Test public void unpairHoldEndsOnlyOnClose() throws Exception {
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
        ShadowLooper.idleMainLooper(10, TimeUnit.MINUTES);
        idleAll();
        assertTrue("过了很久也不自己放行", c.unpairing());
        h[0].close();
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

    /**
     * 走查 WALK-P1 #1（第 25 轮）：引擎已经推迟到下次打开镜投（推迟次数变多、阶段回到空闲）后，填码广播不再轮询到窗口结束。
     * 修之前一直等到 READY / 失败或窗口用完（真机上广播挂着时被冻住，挂了 48 秒）。
     */
    @Test public void broadcastStopsWaitingOnceEngineDeferred() throws Exception {
        AtomicInteger polls = new AtomicInteger();
        AdbPairingCoordinator.setHelperBridge(new FakeBridge() {
            @Override
            public Observed observe() {
                int n = polls.getAndIncrement();
                if (n == 0) return new Observed(Stage.IDLE, 0, 3); // 起之前：以前推迟过 3 次
                if (n < 4) return new Observed(Stage.PREPARING, 0, 3);
                if (n < 40) return new Observed(Stage.IDLE, 0, 4); // 这次推迟了
                return new Observed(Stage.READY, 0, 4); // 兜底：修之前也能结束
            }
        });
        fresh();
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        AtomicReference<AdbPairingHelperBridge.Stage> st = new AtomicReference<>();
        runOff(() -> {
            try {
                st.set(c.startHelperAfterPairing(60_000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertEquals(AdbPairingHelperBridge.Stage.IDLE, st.get());
        assertTrue("看到推迟就不再轮询：" + polls.get(), polls.get() <= 6);
    }

    /** 同上：以前推迟过（次数没变）、这会儿空闲，是还没轮到起，不算这次推迟，接着等。 */
    @Test public void broadcastKeepsWaitingOnOldDeferral() throws Exception {
        AtomicInteger polls = new AtomicInteger();
        AdbPairingCoordinator.setHelperBridge(new FakeBridge() {
            @Override
            public Observed observe() {
                int n = polls.getAndIncrement();
                if (n < 5) return new Observed(Stage.IDLE, 0, 2);
                if (n < 7) return new Observed(Stage.PREPARING, 0, 2);
                return new Observed(Stage.READY, 0, 2);
            }
        });
        fresh();
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        AtomicReference<AdbPairingHelperBridge.Stage> st = new AtomicReference<>();
        runOff(() -> {
            try {
                st.set(c.startHelperAfterPairing(60_000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertEquals(AdbPairingHelperBridge.Stage.READY, st.get());
    }

    private String shownTitle() {
        android.app.NotificationManager nm = app.getSystemService(android.app.NotificationManager.class);
        android.app.Notification n = Shadows.shadowOf(nm).getNotification(AdbPairingNotifier.ID);
        if (n == null) return null;
        CharSequence t = n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE);
        return t == null ? null : t.toString();
    }

    // —— 今晚复检 REVIEW-tonight-engine：M1 配对部分、M3、M7、m1 ——

    /**
     * M1：协议成功返回时已经过了这次的截止时间（广播超时那边还没来得及撤）：不提交已配对标记、不进准备助手，按没配上结算。
     * 修之前只核对会话和代次，越过截止的结果照样提交。
     */
    @Test public void successAfterDeadlineIsNotCommitted() throws Exception {
        long now = SystemClock.elapsedRealtime();
        AdbPairingDeadline d = new AdbPairingDeadline(now + 2_000);
        AdbPairingCoordinator.portPairer = (id, port, code, t, dl) -> {
            pairs.incrementAndGet();
            // 握手做完时已经过了截止时间
            ShadowSystemClock.advanceBy(Duration.ofSeconds(3));
        };
        assertFalse(submitOff(d).get(5, TimeUnit.SECONDS));
        assertEquals(1, pairs.get());
        assertFalse("不提交已配对标记", AndroidAdb.paired(app));
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);
        assertEquals(AdbPairingFailure.PAIR_FAILED, c.session().failure);
    }

    /**
     * M1：再找配对服务要先等上一次寻找让出 findLock（系统注销监听可能卡一会儿）；等锁花掉的时间算在这次的时长里，
     * 不在拿到锁后再找一整段。修之前 synchronized 一直等到锁放开，再按锁前算的时长找。
     */
    @Test public void findLockWaitCountsAgainstTheDeadline() throws Exception {
        CountDownLatch inFind = new CountDownLatch(1);
        c.setPortSource((f, timeoutMs) -> {
            if (timeoutMs > AdbPairingCoordinator.REFIND_MS) {
                // 后台寻找：注销系统监听卡住 2.5 秒，中断也不理（一直拿着 findLock）
                inFind.countDown();
                long end = System.currentTimeMillis() + 2_500;
                while (System.currentTimeMillis() < end) {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException ignored) {
                        // 模拟系统调用不响应中断
                    }
                }
            }
            return Collections.emptyList();
        });
        // 端口连不上：配对报没找到弹框，随后后台接着找（卡在注销上）
        AdbPairingCoordinator.portPairer = (id, port, code, t, d) -> {
            throw new AdbPairingException(AdbPairingException.Reason.CONNECT_FAILED, "连不上");
        };
        assertFalse(submitOff(AdbPairingDeadline.NONE).get(10, TimeUnit.SECONDS));
        assertTrue(inFind.await(5, TimeUnit.SECONDS));
        // 广播只剩 1 秒：连不上 → 再找，要先等那次寻找让出锁
        long t = System.nanoTime();
        long now = SystemClock.elapsedRealtime();
        assertFalse(submitOff(new AdbPairingDeadline(now + 1_000)).get(10, TimeUnit.SECONDS));
        long ms = (System.nanoTime() - t) / 1_000_000;
        assertTrue("等锁加再找用了 " + ms + " ms", ms < 1_800);
        assertEquals(AdbPairingFailure.NO_WINDOW, c.session().failure);
    }

    /**
     * M1：拿到 findLock 后按截止时间剩下的找，等锁花掉的从这次的时长里扣掉（上面那条在假时钟下只看得出等锁有上限）。
     */
    @Test public void findLockWaitIsDeductedFromSearchTime() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            try {
                c.withFindLock(10_000, left -> {
                    held.countDown();
                    Thread.sleep(300);
                    // 注销系统监听卡了 600 ms
                    ShadowSystemClock.advanceBy(Duration.ofMillis(600));
                    return Collections.emptyList();
                });
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        other.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));
        AtomicLong got = new AtomicLong(-1);
        List<Integer> ports = c.withFindLock(1_000, left -> {
            got.set(left);
            return null;
        });
        other.join(5_000);
        assertTrue("没找到当空列表", ports.isEmpty());
        assertTrue("拿到锁后只剩 " + got.get() + " ms 可找", got.get() > 0 && got.get() <= 400);
    }

    /**
     * M3：引擎 unpair 一开始（还没轮到 work 线程封住）就进入解除中：主线程上调、不等协调者的锁；这时来的开始推迟、填码不收。
     */
    @Test public void unpairHoldStartsBeforeSealWithoutCoordinatorLock() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (c) {
                held.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));
        assertTrue(Looper.myLooper() == Looper.getMainLooper());
        long t = System.nanoTime();
        AdbPairingCoordinator.Unpairing h = c.beginUnpairing();
        assertTrue("主线程开始解除不等协调者的锁", (System.nanoTime() - t) / 1_000_000 < 300);
        release.countDown();
        holder.join(5_000);
        assertTrue(c.unpairing());
        // 还没封住：这时来的开始和填码
        runOff(c::begin);
        assertNull(submitOff(AdbPairingDeadline.NONE));
        assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
        assertEquals(0, pairs.get());
        runOff(h::seal);
        runOff(h::close);
        assertFalse(c.unpairing());
    }

    /**
     * M3：解除做完后推迟的开始已经排进配对线程，轮到之前用户点了停止（或又点了别的）：回放作废，不再出码 / 开会话。
     * 修之前 close 时已经把字段清空，停止取消不了排着的回放。
     */
    @Test public void replayAfterReleaseYieldsToLaterStopOrBegin() throws Exception {
        AdbPairingCoordinator.Unpairing[] h = new AdbPairingCoordinator.Unpairing[1];
        runOff(() -> h[0] = c.onUnpaired());
        runOff(c::begin);
        int id = c.session().id;
        // 卡住配对线程：close 排进去的回放还没轮到
        CountDownLatch gate = blockTimer();
        runOff(() -> h[0].close());
        // 用户这时点了停止（经配对调用线程，当场做）
        runOff(c::end);
        gate.countDown();
        idleAll();
        assertEquals("回放作废", AdbPairingSession.Phase.IDLE, c.session().phase);
        assertEquals(id, c.session().id);

        // 另一种：回放排着时用户新点了配对码（当场开成，Robolectric 里结果是失败），回放不再覆盖它
        runOff(() -> h[0] = c.onUnpaired());
        runOff(c::begin);
        gate = blockTimer();
        runOff(() -> h[0].close());
        runOff(c::begin);
        int after = c.session().id;
        AdbPairingSession.Phase phase = c.session().phase;
        gate.countDown();
        idleAll();
        assertEquals("回放没再开一次", after, c.session().id);
        assertEquals(phase, c.session().phase);
    }

    /** 让配对线程卡住，直到返回的闸门放开。 */
    private CountDownLatch blockTimer() throws InterruptedException {
        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch in = new CountDownLatch(1);
        c.timerForTest().post(() -> {
            in.countDown();
            try {
                gate.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(in.await(5, TimeUnit.SECONDS));
        return gate;
    }

    /**
     * M3：页面里手填配上后，回报引擎、起助手在协调者锁里做（和停止、解除的封住按先后排好）；广播里配上后停了，
     * 接收器再来起助手时不起、不再回报「已配对」。修之前都在锁外，停止之后还能把「已配对」重新发布出去。
     */
    @Test public void helperStartIsBoundToTheSuccess() throws Exception {
        AtomicInteger starts = new AtomicInteger();
        AtomicBoolean underLock = new AtomicBoolean();
        AtomicReference<AdbPairingCoordinator> self = new AtomicReference<>();
        AdbPairingCoordinator.setHelperBridge(new FakeBridge() {
            @Override
            public VdBuiltin.Window startAfterPairing(long safeWindowMs) {
                starts.incrementAndGet();
                underLock.set(Thread.holdsLock(self.get()));
                return () -> { };
            }
        });
        fresh();
        self.set(c);
        // 页面里手填（前台）：配上就在锁里起
        Future<Boolean>[] job = new Future[1];
        runOff(() -> job[0] = c.submit("123456", PORT, null, false, AdbPairingDeadline.NONE));
        assertTrue(job[0].get(5, TimeUnit.SECONDS));
        assertEquals(1, starts.get());
        assertTrue("在协调者锁里起助手", underLock.get());

        // 广播里配上（不自己起），接收器起助手之前用户停了：不起
        runOff(c::end);
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        runOff(c::end);
        AtomicReference<AdbPairingHelperBridge.Stage> st = new AtomicReference<>();
        runOff(() -> {
            try {
                st.set(c.startHelperAfterPairing(300));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertEquals(1, starts.get());
        assertEquals(AdbPairingHelperBridge.Stage.IDLE, st.get());
    }

    /**
     * M7：助手阶段带上这一轮的开始时刻后按归属认失败：排在后面的旧 IDLE、旧 REVOKED（这一轮开始早于配对成功）都不算，
     * 不会因为旧 IDLE 先到就把旧 REVOKED 当成这次的发 N9；新一轮在预检就失败、中间的准备中被合并掉时，这次的失败照样认。
     * 修之前只按到达顺序猜（helperFresh）。
     */
    @Test public void helperFailureAttributedByRoundStart() throws Exception {
        AtomicReference<AdbPairingHelperBridge.Listener> listener = new AtomicReference<>();
        AdbPairingCoordinator.setHelperBridge(new FakeBridge() {
            @Override
            public void setListener(Listener l) {
                listener.set(l);
            }
        });
        fresh();
        long oldRound = SystemClock.elapsedRealtime();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
        long pairedAt = SystemClock.elapsedRealtime();

        // 配对成功前排着的两份旧快照：旧 IDLE 先到，旧 REVOKED 后到
        listener.get().onHelperStage(AdbPairingHelperBridge.Stage.IDLE, oldRound);
        listener.get().onHelperStage(AdbPairingHelperBridge.Stage.REVOKED, oldRound);
        idleAll();
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
        assertNotEquals(CopyPairNotif.N_PAIR_PROBLEM_TITLE, shownTitle());

        // 新一轮（配对成功之后开始）直接失败，中间的准备中被合并掉了：这次的失败要认
        listener.get().onHelperStage(AdbPairingHelperBridge.Stage.REVOKED, pairedAt);
        idleAll();
        assertEquals(AdbPairingSession.Phase.PROBLEM, c.session().phase);
        assertEquals(AdbPairingFailure.REVOKED, c.session().failure);
    }

    /** M7：填码广播里轮询助手阶段也按这一轮的开始时刻认：旧一轮的失败不当结果，这一轮的失败直接是结果。 */
    @Test public void broadcastPollAttributesByRoundStart() throws Exception {
        AtomicInteger polls = new AtomicInteger();
        AtomicLong oldRound = new AtomicLong(SystemClock.elapsedRealtime());
        AtomicLong newRound = new AtomicLong();
        AdbPairingCoordinator.setHelperBridge(new FakeBridge() {
            @Override
            public Observed observe() {
                // 前两次是旧一轮的失败，之后是新一轮的失败（中间没有准备中）
                return polls.getAndIncrement() < 2 ? new Observed(Stage.REVOKED, oldRound.get())
                        : new Observed(Stage.FAILED, newRound.get());
            }
        });
        fresh();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        newRound.set(SystemClock.elapsedRealtime());
        AtomicReference<AdbPairingHelperBridge.Stage> st = new AtomicReference<>();
        runOff(() -> {
            try {
                st.set(c.startHelperAfterPairing(5_000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertEquals(AdbPairingHelperBridge.Stage.FAILED, st.get());
        assertTrue(polls.get() >= 3);
        assertEquals(AdbPairingSession.Phase.PROBLEM, c.session().phase);
        assertEquals(AdbPairingFailure.HELPER_FAILED, c.session().failure);
    }

    /**
     * m1：清钥匙和连 adbd 的握手串行：正在握手（连接器整轮拿着握手锁）时 forget 等它做完才清，清掉之前钥匙和标记都在。
     * 修之前 forget 不拿这把锁，能插在候选之间。
     */
    @Test public void forgetWaitsForHandshakeLock() throws Exception {
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        assertTrue(AndroidAdb.paired(app));
        CountDownLatch locked = new CountDownLatch(1);
        AtomicBoolean pairedWhileHeld = new AtomicBoolean();
        AtomicLong releasedAt = new AtomicLong();
        Thread connector = new Thread(() -> {
            VdBuiltinLocks.HANDSHAKE.lock();
            try {
                locked.countDown();
                Thread.sleep(500);
                pairedWhileHeld.set(AndroidAdb.paired(app));
                releasedAt.set(System.nanoTime());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                VdBuiltinLocks.HANDSHAKE.unlock();
            }
        });
        connector.start();
        assertTrue(locked.await(5, TimeUnit.SECONDS));
        AtomicLong forgotAt = new AtomicLong();
        runOff(() -> {
            AndroidAdb.forget(app);
            forgotAt.set(System.nanoTime());
        });
        connector.join(5_000);
        assertTrue("握手期间钥匙和标记还在", pairedWhileHeld.get());
        assertTrue("forget 等握手锁放开才清", forgotAt.get() >= releasedAt.get());
        assertFalse(AndroidAdb.paired(app));
    }

    // —— 今晚夜检 REVIEW-night-engine（night-eng-b） ——

    /**
     * Major 1：协议成功、提交前查过截止，但同步落盘的过程中跨过了截止（或广播结束时 abandon 先撤了截止、正在等锁）：
     * 不算配好，标记改回，按到点没配完结算。修之前照样结算成功（abandon 拿到锁时工作已经清掉，撤不了）。
     */
    @Test public void commitCrossingDeadlineIsNotCommitted() throws Exception {
        AdbPairingDeadline d = new AdbPairingDeadline(SystemClock.elapsedRealtime() + 3_000);
        AndroidAdb.pairedMarker = (ctx, sid) -> {
            boolean ok = AndroidAdb.setPairedFor(ctx, sid);
            ShadowSystemClock.advanceBy(Duration.ofSeconds(5)); // 落盘慢：写完已过截止
            return ok;
        };
        assertFalse(submitOff(d).get(5, TimeUnit.SECONDS));
        assertEquals(1, pairs.get());
        assertFalse("标记改回去了", AndroidAdb.paired(app));
        assertNotEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
        assertEquals(0, c.pairedToken());

        // 落盘时广播那边撤了截止（abandon 不等锁先撤）：同样不算
        runOff(c::end);
        AdbPairingDeadline d2 = new AdbPairingDeadline(SystemClock.elapsedRealtime() + 3_000);
        AndroidAdb.pairedMarker = (ctx, sid) -> {
            boolean ok = AndroidAdb.setPairedFor(ctx, sid);
            d2.cancel();
            return ok;
        };
        Future<Boolean> job = submitOff(d2);
        assertFalse(job.get(5, TimeUnit.SECONDS));
        c.abandon(job, d2);
        assertFalse(AndroidAdb.paired(app));
        assertNotEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
    }

    /**
     * Major 3：A 的填码广播配上后被挂起，B（另一次填码）又配上了：A 恢复后调起助手，只认 A 自己那份成功——不替 B 起、
     * 不替 B 回报；B 的广播照常起。修之前只看当前的 successSession / successGen，A 会拿自己的余量替 B 发准备。
     */
    @Test public void broadcastStartsHelperOnlyForItsOwnSuccess() throws Exception {
        AtomicInteger starts = new AtomicInteger();
        AdbPairingCoordinator.setHelperBridge(new FakeBridge() {
            @Override
            public VdBuiltin.Window startAfterPairing(long safeWindowMs) {
                starts.incrementAndGet();
                return () -> { };
            }
        });
        fresh();
        Future<Boolean> a = submitOff(AdbPairingDeadline.NONE);
        assertTrue(a.get(5, TimeUnit.SECONDS));
        runOff(c::end);
        Future<Boolean> b = submitOff(AdbPairingDeadline.NONE);
        assertTrue(b.get(5, TimeUnit.SECONDS));
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
        AtomicReference<AdbPairingHelperBridge.Stage> st = new AtomicReference<>();
        runOff(() -> {
            try {
                st.set(c.startHelperAfterPairing(a, 300));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertEquals("A 不替 B 起", 0, starts.get());
        assertEquals(AdbPairingHelperBridge.Stage.IDLE, st.get());
        runOff(() -> {
            try {
                st.set(c.startHelperAfterPairing(b, 300));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertEquals("B 自己的照常起", 1, starts.get());
    }

    /**
     * Major 3（和引擎约定的拉取接口）：配对成功的凭据在成功后非 0、还算数；停止、再配一次（旧的作废）、开始解除都让它
     * 不算数；不拿协调者的锁（引擎在 PrepareGate 锁里调，协调者锁被别的线程拿着也马上返回）。
     */
    @Test public void pairedTokenFollowsTheSuccess() throws Exception {
        assertEquals(0, c.pairedToken());
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        long t1 = c.pairedToken();
        assertNotEquals(0, t1);
        assertTrue(c.pairedStillCurrent(t1));
        runOff(c::end);
        assertFalse("停止后不算数", c.pairedStillCurrent(t1));
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        long t2 = c.pairedToken();
        assertNotEquals(t1, t2);
        assertFalse(c.pairedStillCurrent(t1));
        assertTrue(c.pairedStillCurrent(t2));
        assertFalse(c.pairedStillCurrent(0));

        // 协调者锁被拿着：照样马上返回
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (c) {
                held.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));
        long t = System.nanoTime();
        assertTrue(c.pairedStillCurrent(t2));
        assertNotEquals(0, c.pairedToken());
        assertTrue("不等协调者的锁", (System.nanoTime() - t) / 1_000_000 < 300);
        release.countDown();
        holder.join(5_000);

        AdbPairingCoordinator.Unpairing h = c.beginUnpairing();
        assertFalse("开始解除就不算数", c.pairedStillCurrent(t2));
        runOff(h::close);
        assertFalse("解除结束后也不复活", c.pairedStillCurrent(t2));
    }

    /**
     * Major 6：已经因为这一轮的失败进了「出问题」之后，排在后面的旧一轮快照（这一轮开始早于配对成功）不改这次的结果：
     * 旧的准备中不把它翻回准备中，旧的就绪不当成配好了。修之前 PROBLEM 时所有阶段都直接通过。
     */
    @Test public void problemPhaseStillAttributesByRound() throws Exception {
        AtomicReference<AdbPairingHelperBridge.Listener> listener = new AtomicReference<>();
        AdbPairingCoordinator.setHelperBridge(new FakeBridge() {
            @Override
            public void setListener(Listener l) {
                listener.set(l);
            }
        });
        fresh();
        long oldRound = SystemClock.elapsedRealtime();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
        assertTrue(submitOff(AdbPairingDeadline.NONE).get(5, TimeUnit.SECONDS));
        long pairedAt = SystemClock.elapsedRealtime();
        listener.get().onHelperStage(AdbPairingHelperBridge.Stage.REVOKED, pairedAt);
        idleAll();
        assertEquals(AdbPairingSession.Phase.PROBLEM, c.session().phase);
        assertEquals(AdbPairingFailure.REVOKED, c.session().failure);
        listener.get().onHelperStage(AdbPairingHelperBridge.Stage.PREPARING, oldRound);
        idleAll();
        assertEquals("旧一轮的准备中不翻回去", AdbPairingSession.Phase.PROBLEM, c.session().phase);
        listener.get().onHelperStage(AdbPairingHelperBridge.Stage.READY, oldRound);
        idleAll();
        assertEquals("旧一轮的就绪不算", AdbPairingSession.Phase.PROBLEM, c.session().phase);
        assertEquals(AdbPairingFailure.REVOKED, c.session().failure);
        // 这一轮（配对成功之后开始的）重来照常认
        listener.get().onHelperStage(AdbPairingHelperBridge.Stage.PREPARING, pairedAt);
        idleAll();
        assertEquals(AdbPairingSession.Phase.PREPARING, c.session().phase);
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

    private Future<Boolean> submitOff(AdbPairingDeadline d, Integer port) throws InterruptedException {
        return submitOff(d, port, "123456");
    }

    @SuppressWarnings("unchecked")
    private Future<Boolean> submitOff(AdbPairingDeadline d, Integer port, String code) throws InterruptedException {
        Future<Boolean>[] job = new Future[1];
        runOff(() -> job[0] = c.submit(code, port, null, true, d));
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
