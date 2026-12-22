package com.jinyule.mirror.sender.vd.builtin;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 快照的合并发布（集成检视 A7）：任何线程调 {@link #publish()} 都只排一次后台拼装（拼装里读系统设置、权限、电池优化这些
 * 跨进程的东西），拼好后再合并成一次主线程通知。主线程只拿已发布的快照、消费回调，不做同步 IPC 和磁盘读写。
 */
final class SnapshotPublisher<T> {
    private final Executor background;
    private final Executor ui;
    private final Supplier<T> build;
    private final Consumer<T> deliver;
    private final CountDownLatch first = new CountDownLatch(1);
    private volatile T latest;
    private boolean buildQueued;
    private boolean deliverQueued;

    SnapshotPublisher(T initial, Executor background, Executor ui, Supplier<T> build, Consumer<T> deliver) {
        this.latest = initial;
        this.background = background;
        this.ui = ui;
        this.build = build;
        this.deliver = deliver;
    }

    /** 已发布的最新快照（还没拼过时是初始值）。 */
    T latest() {
        return latest;
    }

    /** 第一次拼好之前最多等 ms（冷启动时选路要用真实值）；返回当时的最新快照。 */
    T awaitFirst(long ms) {
        try {
            first.await(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return latest;
    }

    boolean built() {
        return first.getCount() == 0;
    }

    /** 排一次拼装（已排着就不再排；拼装开始后再来的会再排一次，保证最后一次改动被拼进去）。 */
    void publish() {
        synchronized (this) {
            if (buildQueued) return;
            buildQueued = true;
        }
        background.execute(() -> {
            synchronized (this) {
                buildQueued = false;
            }
            latest = build.get();
            first.countDown();
            synchronized (this) {
                if (deliverQueued) return;
                deliverQueued = true;
            }
            ui.execute(() -> {
                synchronized (this) {
                    deliverQueued = false;
                }
                deliver.accept(latest);
            });
        });
    }
}
