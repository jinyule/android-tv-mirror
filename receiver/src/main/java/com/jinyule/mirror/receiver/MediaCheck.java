package com.jinyule.mirror.receiver;

import android.os.SystemClock;
import android.util.Log;

/**
 * 电视自带的播放功能还能不能用（BEHAVIOR-SPEC 第 58 节）。有的电视开机时系统媒体服务会死锁，之后谁来读解码器清单都一直等，
 * 所以只在单独的线程上读。没读完之前不接手机；等太久还没读到就当作卡住：等待页提示重启电视，来投的手机回明确的原因。
 * 后来又读到了，状态自己变回可用。
 *
 * <p>一个进程只读一次，服务重建也接着用：卡住时每多问一次，系统媒体服务就多占住一个线程。
 */
final class MediaCheck {
    private static final String TAG = "MediaCheck";

    enum State {
        /** 还没开始读。 */
        IDLE,
        READING,
        READY,
        /** 等太久了还没读到。 */
        STUCK
    }

    /** 真的去读，可能一直不返回。 */
    interface Source {
        String read() throws Exception;
    }

    interface Clock {
        /** 开机以来醒着的毫秒数，待机睡着的时间不算。读了多久、宽限多久都按它：睡着时系统媒体服务也没在干活。 */
        long awakeMs();

        /** 开机以来一共睡了多少毫秒。变大了就是刚从待机醒来。 */
        long asleepMs();
    }

    /**
     * 读这么久还没读到才可能算卡住。系统媒体服务第一次被问到时才现建清单，要把每个编解码器试一遍，冷读多久没有实测，
     * 所以放宽；真卡住的永远不返回，晚一点提示没关系。
     */
    static final long STUCK_AFTER_MS = 30_000;
    /**
     * 刚开机、刚从待机醒来不到这么久不下结论：这时什么都慢（开机后桌面约 60～65 秒才出来）。要比手机首次连接肯等的 120 秒
     * 早一截：开电视的同时就点开始，手机也能在放弃之前（每 2 秒试一次，一次最多 3 秒）拿到真原因。开机 65 秒才起来的镜投，
     * 读满 30 秒是 95 秒，也在 100 秒以内。
     */
    static final long SETTLE_MS = 100_000;
    /** 睡眠时间多出这么多才算待机过：两个钟不是同一瞬间读的，差几毫秒不算。 */
    static final long SLEPT_MS = 1_000;
    /** 拒绝手机时最多每隔这么久刷新一次等待页：有设备一直来连，也不让页面一直重画。 */
    static final long REFUSED_EVERY_MS = 1_000;
    /** 等的时候每隔这么久看一次有没有待机过。 */
    private static final long POLL_MS = 1_000;

    private static MediaCheck instance = new MediaCheck(new Clock() {
        @Override
        public long awakeMs() {
            return SystemClock.uptimeMillis();
        }

        @Override
        public long asleepMs() {
            return SystemClock.elapsedRealtime() - SystemClock.uptimeMillis();
        }
    });

    private final Clock clock;
    private long startMs = -1;
    /** 宽限从这一刻算起：开机是 0，待机醒来是醒来那一刻。 */
    private long settleFromMs;
    /** 上次看时一共睡了多久。 */
    private long asleepSeenMs;
    /** 判定过卡住：之后只有读到才变，待机醒来也不收回（端口已经开了）。 */
    private boolean stuck;
    private String decoders;
    private int refusals;
    private long lastRefusalMs;

    MediaCheck(Clock clock) {
        this.clock = clock;
    }

    static synchronized MediaCheck get() {
        return instance;
    }

    /** 单测换成自己的。 */
    static synchronized MediaCheck installForTest(MediaCheck m) {
        MediaCheck old = instance;
        instance = m;
        return old;
    }

    /** 从 startMs 开始读、宽限从 settleFromMs 算起的，到什么时候还没读到算卡住。都是醒着的时间。 */
    static long stuckAtMs(long startMs, long settleFromMs) {
        return Math.max(startMs + STUCK_AFTER_MS, settleFromMs + SETTLE_MS);
    }

    /** 开始读，马上返回；已经开始过就不再读。onDone 在读的线程上回调。 */
    synchronized void start(final Source source, final Runnable onDone) {
        if (startMs >= 0) return;
        startMs = clock.awakeMs();
        asleepSeenMs = clock.asleepMs();
        // 开机后待机过，又不知道是什么时候醒的：当作刚醒
        settleFromMs = asleepSeenMs >= SLEPT_MS ? startMs : 0;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String d;
                try {
                    d = source.read();
                } catch (Exception e) {
                    // 报错说明有回应，没卡住：按最基本的能力继续（和以前一样）
                    Log.w(TAG, "读解码器清单出错", e);
                    d = DeviceInfo.DEFAULT_DECODERS;
                }
                done(d);
                onDone.run();
            }
        }, "镜投-读解码器");
        t.setDaemon(true);
        t.start();
    }

    private synchronized void done(String d) {
        decoders = d;
        // 正式包也留着：电视自然冷开机后，从这一行取第一次读的真实耗时（第 58 节）
        Log.i(TAG, "读到解码器 " + d + "，用时 " + (clock.awakeMs() - startMs) + "ms，开机 " + startMs / 1000 + " 秒时开始读，待机过 "
                + clock.asleepMs() / 1000 + " 秒" + (stuck ? "（之前当作卡住了，现在恢复）" : ""));
        notifyAll();
    }

    synchronized State state() {
        if (startMs < 0) return State.IDLE;
        if (decoders != null) return State.READY;
        if (stuck) return State.STUCK;
        long now = clock.awakeMs();
        long asleep = clock.asleepMs();
        if (asleep - asleepSeenMs >= SLEPT_MS) {
            asleepSeenMs = asleep;
            settleFromMs = now;
        }
        stuck = now >= stuckAtMs(startMs, settleFromMs);
        return stuck ? State.STUCK : State.READING;
    }

    /** 读到的清单；没读到时是 null。能不能接手机只看这一个返回值，免得先看状态、再取清单时中间变了。 */
    synchronized String decodersIfReady() {
        return decoders;
    }

    /**
     * 因为没读到清单，又拒绝了一台手机。
     *
     * @return 要不要叫醒、刷新等待页；离上一次要刷新不到 {@link #REFUSED_EVERY_MS} 的不用（刚叫醒过），也不计数
     */
    synchronized boolean refused() {
        long now = clock.awakeMs();
        if (now - lastRefusalMs < REFUSED_EVERY_MS) return false;
        lastRefusalMs = now;
        refusals++;
        return true;
    }

    /** 拒绝过多少次（挨得太近的算一次）：等待页看它变没变，变了就把变暗的页面叫醒。 */
    synchronized int refusals() {
        return refusals;
    }

    /** 等到读完或者确定卡住。不能在主线程上调。 */
    synchronized State awaitSettled() throws InterruptedException {
        State s;
        while ((s = state()) == State.READING) {
            wait(Math.max(1, Math.min(POLL_MS, stuckAtMs(startMs, settleFromMs) - clock.awakeMs())));
        }
        if (s == State.STUCK) {
            Log.w(TAG, "等了 " + (clock.awakeMs() - startMs) + "ms 还没读到解码器清单：当作电视的播放功能卡住了");
        }
        return s;
    }
}
