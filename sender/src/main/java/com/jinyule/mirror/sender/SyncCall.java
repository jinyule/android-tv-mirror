package com.jinyule.mirror.sender;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 把任务交给另一个线程执行并同步等待（有上限）。纯 Java，便于单测；FramePacer 用它在节拍线程上执行任务。
 * 超时后任务仍会执行；那时如果出错，调用方已经走了，异常交给 {@link LateFailure}（复检 N9）。
 */
final class SyncCall {
    /** 调用方已经超时放弃之后，任务才执行并抛了异常。在执行任务的线程上回调。 */
    interface LateFailure {
        void onLateFailure(RuntimeException e);
    }

    private SyncCall() {
    }

    /**
     * @return true 表示任务在 timeoutMs 内完成（任务抛的异常原样抛给调用方）；false 表示超时，任务仍会在之后执行
     */
    private static final int PENDING = 0, DONE = 1, ABANDONED = 2;

    static boolean run(Executor executor, Runnable task, long timeoutMs, Runnable onTimeout, LateFailure late) {
        CountDownLatch done = new CountDownLatch(1);
        RuntimeException[] err = new RuntimeException[1];
        // 调用方和任务谁先"认领"结果：任务先完成 → 结果交给调用方；调用方先超时放弃 → 任务的异常走 late 回调
        AtomicInteger state = new AtomicInteger(PENDING);
        executor.execute(() -> {
            RuntimeException failure = null;
            try {
                task.run();
            } catch (RuntimeException e) {
                failure = e;
            } finally {
                err[0] = failure;
                boolean abandoned = !state.compareAndSet(PENDING, DONE);
                done.countDown();
                if (abandoned && failure != null && late != null) late.onLateFailure(failure);
            }
        });
        boolean finished = false;
        try {
            finished = done.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!finished && state.compareAndSet(PENDING, ABANDONED)) {
            if (onTimeout != null) onTimeout.run();
            return false;
        }
        // 任务已认领结果（可能恰好在超时边界完成）：等它把 err 写完
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (err[0] != null) throw err[0];
        return true;
    }
}
