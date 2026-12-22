package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** 集成检视 A7：拼装不在调用线程（主线程）做，多次发布合并。 */
public class SnapshotPublisherTest {
    /** 手动推进的执行器。 */
    static final class Manual implements java.util.concurrent.Executor {
        final ArrayDeque<Runnable> queue = new ArrayDeque<>();

        @Override public void execute(Runnable r) { queue.add(r); }

        void runAll() {
            Runnable r;
            while ((r = queue.poll()) != null) r.run();
        }
    }

    private final Manual bg = new Manual();
    private final Manual ui = new Manual();
    private final AtomicInteger builds = new AtomicInteger();
    private final List<Integer> delivered = new ArrayList<>();
    private final SnapshotPublisher<Integer> p = new SnapshotPublisher<>(0, bg, ui, builds::incrementAndGet,
            delivered::add);

    @Test
    public void publishNeverBuildsOnTheCallingThread() {
        p.publish();
        assertEquals(0, builds.get());
        assertEquals(0, (int) p.latest());
        assertFalse(p.built());
        bg.runAll();
        assertEquals(1, builds.get());
        assertTrue(p.built());
        assertTrue(delivered.isEmpty());
        ui.runAll();
        assertEquals(List.of(1), delivered);
    }

    @Test
    public void burstsAreCoalesced() {
        for (int i = 0; i < 10; i++) p.publish();
        assertEquals(1, bg.queue.size());
        bg.runAll();
        assertEquals(1, builds.get());
        ui.runAll();
        assertEquals(1, delivered.size());
    }

    @Test
    public void changeAfterBuildStartedIsBuiltAgain() {
        p.publish();
        // 拼装开始（清了排队标记）后又有改动：再排一次
        Runnable r = bg.queue.poll();
        SnapshotPublisher<Integer> q = p;
        r.run();
        q.publish();
        assertEquals(1, bg.queue.size());
        bg.runAll();
        assertEquals(2, builds.get());
        // 两次拼装之间 UI 还没跑：通知合并成一次，拿到最新的
        ui.runAll();
        assertEquals(List.of(2), delivered);
    }

    @Test
    public void awaitFirstReturnsInitialWhenNotBuiltInTime() {
        assertEquals(0, (int) p.awaitFirst(10));
        p.publish();
        bg.runAll();
        assertEquals(1, (int) p.awaitFirst(10));
    }
}
