package com.local.mirror.sender.vd.builtin;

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
}
