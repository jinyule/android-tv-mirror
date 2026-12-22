package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 复检 F6：按 job id 找到运行；停止先于初始化到达时也能撤销；被停掉的不 jobFinished。 */
public class JobRunsTest {
    private final JobRuns<String> runs = new JobRuns<>();

    @Test
    public void stopFindsTheRunByJobIdAndRevokesItsTicket() {
        JobRuns.Run<String> r = runs.start(7);
        assertTrue(runs.attach(r, "ticket"));
        // onStopJob 收到的是另一个 JobParameters 对象，只有 id 相同
        assertEquals("ticket", runs.stop(7));
        JobRuns.Finish<String> f = runs.finish(r);
        assertNull(f.ticket);
        assertFalse(f.reportFinished);
        assertEquals(0, runs.running());
    }

    @Test
    public void stopBeforeInitStillCancelsTheRun() throws Exception {
        // onStartJob 已返回、后台线程还在初始化引擎时系统就停了
        JobRuns.Run<String> r = runs.start(7);
        CountDownLatch stopped = new CountDownLatch(1);
        AtomicReference<Boolean> attached = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                stopped.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            attached.set(runs.attach(r, "late-ticket"));
        });
        worker.start();
        assertNull(runs.stop(7));
        stopped.countDown();
        worker.join(2000);
        // 后台拿到凭据时被拒（调用方立即撤销），结束时不 jobFinished
        assertEquals(Boolean.FALSE, attached.get());
        assertTrue(runs.stopped(r));
        JobRuns.Finish<String> f = runs.finish(r);
        assertNull(f.ticket);
        assertFalse(f.reportFinished);
    }

    @Test
    public void normalRunReportsFinishedAndReturnsItsTicket() {
        JobRuns.Run<String> r = runs.start(7);
        runs.attach(r, "t");
        JobRuns.Finish<String> f = runs.finish(r);
        assertEquals("t", f.ticket);
        assertTrue(f.reportFinished);
        // 结束之后迟到的停止什么都不做
        assertNull(runs.stop(7));
    }

    @Test
    public void aReplacedRunDoesNotFinishOrStopTheNewOne() {
        JobRuns.Run<String> old = runs.start(7);
        runs.attach(old, "old");
        JobRuns.Run<String> now = runs.start(7);
        runs.attach(now, "new");
        JobRuns.Finish<String> f = runs.finish(old);
        assertEquals("old", f.ticket);
        assertFalse(f.reportFinished);
        // 新的那次还在，停止找到的是它
        assertEquals("new", runs.stop(7));
    }

    /**
     * 复检 m2：后台做完、判定排到主线程之前，主线程先处理了 onStopJob：判定要按这个顺序看到「已停止」，不再回报完成。
     */
    @Test
    public void stopHandledBeforeTheQueuedSettlementWins() {
        java.util.ArrayDeque<Runnable> mainQueue = new java.util.ArrayDeque<>();
        JobRuns.Run<String> r = runs.start(7);
        runs.attach(r, "t");
        java.util.List<JobRuns.Finish<String>> reported = new java.util.ArrayList<>();
        // 后台线程做完：判定排进主线程
        runs.settle(r, mainQueue::add, reported::add);
        assertTrue(reported.isEmpty());
        // 主线程先处理已经排着的 onStopJob
        assertEquals("t", runs.stop(7));
        while (!mainQueue.isEmpty()) mainQueue.poll().run();
        assertEquals(1, reported.size());
        assertFalse(reported.get(0).reportFinished);
        assertNull(reported.get(0).ticket);
    }

    @Test
    public void settlementWithoutStopReportsFinished() {
        java.util.ArrayDeque<Runnable> mainQueue = new java.util.ArrayDeque<>();
        JobRuns.Run<String> r = runs.start(7);
        runs.attach(r, "t");
        java.util.List<JobRuns.Finish<String>> reported = new java.util.ArrayList<>();
        runs.settle(r, mainQueue::add, reported::add);
        mainQueue.poll().run();
        assertTrue(reported.get(0).reportFinished);
        assertEquals("t", reported.get(0).ticket);
    }
}
