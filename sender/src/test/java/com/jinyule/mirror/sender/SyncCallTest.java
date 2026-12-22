package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.After;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class SyncCallTest {
    /** 模拟节拍线程：单线程，按顺序执行。 */
    private final ExecutorService pacer = Executors.newSingleThreadExecutor();

    @After
    public void tearDown() {
        pacer.shutdownNow();
    }

    @Test
    public void completesInTime() {
        AtomicInteger ran = new AtomicInteger();
        assertTrue(SyncCall.run(pacer, ran::incrementAndGet, 1000, null, e -> fail("不应回调")));
        assertEquals(1, ran.get());
    }

    @Test
    public void errorInTimeIsThrownToCaller() {
        IllegalStateException boom = new IllegalStateException("eglCreateWindowSurface 失败");
        AtomicReference<RuntimeException> late = new AtomicReference<>();
        try {
            SyncCall.run(pacer, () -> {
                throw boom;
            }, 1000, null, late::set);
            fail("应抛出");
        } catch (IllegalStateException e) {
            assertSame(boom, e);
        }
        assertNull("按时完成的异常抛给调用方，不再走迟到回调", late.get());
    }

    @Test
    public void lateFailureIsReported() throws Exception {
        // N9：节拍线程卡住超过上限，调用方超时返回；任务之后才执行并抛异常，不能悄悄吞掉
        CountDownLatch unblock = new CountDownLatch(1);
        pacer.execute(() -> {
            try {
                unblock.await(); // 节拍线程卡在 eglSwapBuffers
            } catch (InterruptedException ignored) {
            }
        });
        AtomicInteger timeouts = new AtomicInteger();
        CountDownLatch lateCalled = new CountDownLatch(1);
        AtomicReference<RuntimeException> late = new AtomicReference<>();
        AtomicReference<String> lateThread = new AtomicReference<>();
        IllegalStateException boom = new IllegalStateException("eglCreateWindowSurface 失败: 0x300b");
        boolean ok = SyncCall.run(pacer, () -> {
            throw boom;
        }, 100, timeouts::incrementAndGet, e -> {
            late.set(e);
            lateThread.set(Thread.currentThread().getName());
            lateCalled.countDown();
        });
        assertFalse(ok);
        assertEquals(1, timeouts.get());
        unblock.countDown();
        assertTrue("超时后任务出错必须回调", lateCalled.await(2, TimeUnit.SECONDS));
        assertSame(boom, late.get());
        assertFalse("在执行任务的线程上回调", lateThread.get().equals(Thread.currentThread().getName()));
    }

    @Test
    public void lateSuccessIsSilent() throws Exception {
        CountDownLatch unblock = new CountDownLatch(1);
        pacer.execute(() -> {
            try {
                unblock.await();
            } catch (InterruptedException ignored) {
            }
        });
        AtomicInteger ran = new AtomicInteger();
        AtomicReference<RuntimeException> late = new AtomicReference<>();
        assertFalse(SyncCall.run(pacer, ran::incrementAndGet, 100, null, late::set));
        unblock.countDown();
        pacer.shutdown();
        assertTrue(pacer.awaitTermination(2, TimeUnit.SECONDS));
        assertEquals("超时的任务仍会执行", 1, ran.get());
        assertNull(late.get());
    }
}
