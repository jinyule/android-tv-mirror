package com.jinyule.mirror.receiver;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 每场一条单调时间轴。驱动线程只在所有参与者都阻塞后拨钟，按到期时间、注册顺序逐个唤醒。
 * 播放仍跑 AudioPipeline.start 创建的线程；写满等下一周期时，投递、画面和探针照常运行。
 * 两个方向各一次信号交接，保证读写可见，不轮询线程状态，也不在持有队列或输出锁时切换。
 */
final class AudioTimeline extends AudioPipeline.Timing {
    private static final class Actor {
        final Semaphore resume = new Semaphore(0);
        Thread thread;
        long due;
        FrameQueue waiting;
    }

    private final Thread driver = Thread.currentThread();
    private final List<Actor> actors = new ArrayList<>();
    private final Semaphore parked = new Semaphore(0);
    private final Actor player = new Actor();
    private long now = 100_000_000L;
    private volatile boolean closing;

    @Override long nowUs() { return now; }

    void start(AudioPipeline p) {
        actors.add(player);
        p.start();
        awaitPark();
    }

    void start(Thread thread) {
        Actor actor = new Actor();
        actor.thread = thread;
        actors.add(actor);
        thread.start();
        awaitPark();
    }

    private void awaitPark() {
        try {
            if (!parked.tryAcquire(5, TimeUnit.SECONDS)) throw new AssertionError("线程未在预期处阻塞");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Override Object poll(FrameQueue queue) throws InterruptedException {
        player.thread = Thread.currentThread();
        if (queue.size() == 0) {
            player.waiting = queue;
            park(player, now + 100_000L);
            player.waiting = null;
        }
        return queue.poll(0);
    }

    @Override void sleep(long ms) throws InterruptedException {
        until(now + ms * 1000L);
    }

    void until(long us) throws InterruptedException {
        // 同一时刻到达的一整批先连续入队。下一次等待才把执行权交给播放线程。
        if (us <= now) return;
        if (Thread.currentThread() == driver) {
            advance(us);
            return;
        }
        for (Actor a : actors) {
            if (a.thread == Thread.currentThread()) {
                park(a, us);
                return;
            }
        }
        throw new AssertionError("未注册的线程");
    }

    private void park(Actor a, long us) throws InterruptedException {
        if (closing) throw new InterruptedException();
        a.due = us;
        parked.release();
        a.resume.acquire();
    }

    private void advance(long until) {
        while (true) {
            Actor next = null;
            long at = Long.MAX_VALUE;
            for (Actor a : actors) {
                long due = a.waiting != null && a.waiting.size() > 0 ? now : a.due;
                if (due < at) {
                    at = due;
                    next = a;
                }
            }
            if (next == null || at > until) break;
            now = at;
            next.resume.release();
            awaitPark();
        }
        now = Math.max(now, until);
    }

    void stop(AudioPipeline p) {
        closing = true;
        for (Actor a : actors) if (a.thread != null) a.thread.interrupt();
        p.stop();
        for (Actor a : actors) {
            if (a.thread == null) continue;
            try {
                a.thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            if (a.thread.isAlive()) throw new AssertionError("线程未退出 " + a.thread);
        }
    }
}
