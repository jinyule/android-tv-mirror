package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** 集成检视 A5：发布和停止的原子转换。 */
public class CastLeaseTest {
    @Test
    public void stopBeforePublishMakesPublisherCleanUp() {
        CastLease<String> l = new CastLease<>();
        assertNull(l.finish());
        assertFalse(l.publish("会话 1"));
        assertTrue(l.finished());
    }

    @Test
    public void stopAfterPublishHandsTheSessionOverOnce() {
        CastLease<String> l = new CastLease<>();
        assertTrue(l.publish("会话 1"));
        assertEquals("会话 1", l.finish());
        assertNull(l.finish());
    }

    /** 停止和发布并发：会话恰好被收尾一次（要么停止方拿到，要么发布失败由发布方收）。 */
    @Test
    public void concurrentStopAndPublishCleanUpExactlyOnce() throws Exception {
        for (int i = 0; i < 500; i++) {
            CastLease<Integer> l = new CastLease<>();
            AtomicInteger cleanups = new AtomicInteger();
            CountDownLatch go = new CountDownLatch(1);
            Thread a = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException ignored) {
                }
                if (!l.publish(7)) cleanups.incrementAndGet();
            });
            Thread b = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException ignored) {
                }
                if (l.finish() != null) cleanups.incrementAndGet();
            });
            a.start();
            b.start();
            go.countDown();
            a.join();
            b.join();
            assertEquals(1, cleanups.get());
        }
    }
}
