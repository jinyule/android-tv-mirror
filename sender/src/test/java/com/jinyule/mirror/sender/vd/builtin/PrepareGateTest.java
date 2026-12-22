package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 复检 F9：停止 / 解除配对作废已经排队的准备请求。 */
public class PrepareGateTest {
    private final PrepareGate gate = new PrepareGate();
    private final List<String> log = Collections.synchronizedList(new ArrayList<>());

    @Test
    public void stopInvalidatesAQueuedPrepare() {
        long queued = gate.ticket();
        gate.stop(() -> log.add("stop"));
        assertNotNull(gate.startIfCurrent(queued, false, () -> log.add("request")));
        assertEquals(Collections.singletonList("stop"), log);
        // 停止之后的新请求照常
        assertNull(gate.startIfCurrent(gate.ticket(), false, () -> log.add("request")));
        assertEquals("request", log.get(1));
    }

    @Test
    public void stopDuringPreflightWinsOverTheLaterRequest() throws Exception {
        // 准备在预检时领了代次；控制线程这时完成停止；预检结束后 request 必须被拦下
        long t = gate.ticket();
        CountDownLatch stopped = new CountDownLatch(1);
        Thread control = new Thread(() -> {
            gate.stop(() -> log.add("stop"));
            stopped.countDown();
        });
        control.start();
        assertTrue(stopped.await(2, TimeUnit.SECONDS));
        assertNotNull(gate.startIfCurrent(t, false, () -> log.add("request")));
        assertEquals(Collections.singletonList("stop"), log);
    }

    @Test
    public void stopWaitsForAnInFlightRequestAndRunsAfterIt() throws Exception {
        CountDownLatch inRequest = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread work = new Thread(() -> gate.startIfCurrent(gate.ticket(), false, () -> {
            log.add("request");
            inRequest.countDown();
            try {
                release.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        }));
        work.start();
        assertTrue(inRequest.await(2, TimeUnit.SECONDS));
        Thread control = new Thread(() -> gate.stop(() -> log.add("stop")));
        control.start();
        Thread.sleep(100);
        // request 还没返回：停止不能插进来
        assertEquals(Collections.singletonList("request"), log);
        release.countDown();
        control.join(2000);
        work.join(2000);
        assertEquals(java.util.Arrays.asList("request", "stop"), log);
    }

    @Test
    public void unpairingRejectsEveryPrepareUntilItEnds() {
        long before = gate.ticket();
        long mine = gate.beginUnpair();
        assertTrue(gate.unpairing());
        // 解除之前排的、解除期间新来的都不起
        assertNotNull(gate.startIfCurrent(before, false, () -> log.add("old")));
        assertNotNull(gate.startIfCurrent(gate.ticket(), false, () -> log.add("new")));
        // 解除配对自己收回授权要用助手
        assertNull(gate.startIfCurrent(mine, true, () -> log.add("unpair")));
        gate.endUnpair();
        assertFalse(gate.unpairing());
        assertNull(gate.startIfCurrent(gate.ticket(), false, () -> log.add("after")));
        assertEquals(java.util.Arrays.asList("unpair", "after"), log);
    }

    @Test
    public void stopDuringUnpairAlsoCutsTheUnpairOwnPrepare() {
        long mine = gate.beginUnpair();
        gate.stop(() -> { });
        assertNotNull(gate.startIfCurrent(mine, true, () -> log.add("unpair")));
        gate.endUnpair();
        gate.endUnpair();
        assertFalse(gate.unpairing());
        assertTrue(log.isEmpty());
    }

    // ---- 夜间复检 Major 3：绑定那一次配对成功 ----

    /** 假协调器：凭据是 volatile，pairedStillCurrent 不取锁；另有一把「协调器锁」模拟它持锁取 PrepareGate 的票。 */
    static final class FakeCoordinator implements PairedTokens {
        final Object lock = new Object();
        volatile long current = 11;

        @Override public long pairedToken() { return current; }
        @Override public boolean pairedStillCurrent(long token) { return token != 0 && token == current; }

        /** 停止、开新会话、开始解除：凭据作废。 */
        void end() {
            current = 0;
        }
    }

    @Test
    public void prepareBoundToAnEndedPairingIsNotStarted() {
        FakeCoordinator c = new FakeCoordinator();
        // 配对成功的回报里当场取凭据和票
        long token = c.pairedToken();
        long ticket = gate.ticket();
        // work 线程还没轮到：协调器结束了原会话（endPairing / 换会话）
        c.end();
        assertNotNull(gate.startIfCurrent(ticket, false, VdBuiltinEngine.originOf(c, token), () -> log.add("request")));
        assertTrue(log.isEmpty());
    }

    @Test
    public void broadcastOfAnotherPairingCannotStartForTheCurrentOne() {
        FakeCoordinator c = new FakeCoordinator();
        long a = c.pairedToken();
        // B 配对成功（凭据换成 B 的）
        c.current = 12;
        long b = c.pairedToken();
        assertNotNull("A 的广播替不了 B", gate.startIfCurrent(gate.ticket(), false, VdBuiltinEngine.originOf(c, a),
                () -> log.add("A")));
        assertNull(gate.startIfCurrent(gate.ticket(), false, VdBuiltinEngine.originOf(c, b), () -> log.add("B")));
        assertEquals(Collections.singletonList("B"), log);
    }

    @Test
    public void ticketTakenAtTheReportBeatsALaterStop() {
        FakeCoordinator c = new FakeCoordinator();
        long token = c.pairedToken();
        long ticket = gate.ticket();
        gate.stop(() -> log.add("stop"));
        assertNotNull(gate.startIfCurrent(ticket, false, VdBuiltinEngine.originOf(c, token), () -> log.add("request")));
        assertEquals(Collections.singletonList("stop"), log);
    }

    @Test
    public void unboundPrepareKeepsTheOldBehaviour() {
        assertNull(VdBuiltinEngine.originOf(new FakeCoordinator(), 0));
        assertNull(gate.startIfCurrent(gate.ticket(), false, null, () -> log.add("request")));
        assertEquals(Collections.singletonList("request"), log);
    }

    /**
     * 在 PrepareGate 锁里调 pairedStillCurrent 不死锁：另一个线程拿着协调器锁去取 PrepareGate 的票（已有的锁顺序），
     * 这边正在 PrepareGate 锁里核对凭据。
     */
    @Test
    public void checkingTheTokenInsideTheGateLockDoesNotDeadlock() throws Exception {
        FakeCoordinator c = new FakeCoordinator();
        CountDownLatch inGate = new CountDownLatch(1);
        CountDownLatch coordHolding = new CountDownLatch(1);
        long[] got = new long[1];
        Thread coordinator = new Thread(() -> {
            synchronized (c.lock) {
                coordHolding.countDown();
                try {
                    inGate.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                got[0] = gate.ticket() + 1;
            }
        });
        coordinator.start();
        assertTrue(coordHolding.await(2, TimeUnit.SECONDS));
        String why = gate.startIfCurrent(gate.ticket(), false, () -> {
            assertTrue("在 PrepareGate 锁里核对", Thread.holdsLock(gate));
            inGate.countDown();
            return c.pairedStillCurrent(11);
        }, () -> log.add("request"));
        coordinator.join(2_000);
        assertFalse(coordinator.isAlive());
        assertNull(why);
        assertTrue(got[0] > 0);
    }
}
