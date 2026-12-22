package com.local.mirror.receiver;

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
        /** 开机以来的毫秒数。 */
        long nowMs();
    }

    /** 等这么久还没读到就算卡住：平常几十毫秒就读到，系统自己等 App 也只等 5～20 秒。 */
    static final long STUCK_AFTER_MS = 10_000;
    /**
     * 开机不到这么久不下结论：媒体服务第一次建清单要把每个编解码器试一遍，又赶上开机时什么都慢
     * （桌面约 60～65 秒才出来）。
     */
    static final long BOOT_SETTLE_MS = 90_000;

    private static MediaCheck instance = new MediaCheck(new Clock() {
        @Override
        public long nowMs() {
            return SystemClock.elapsedRealtime();
        }
    });

    private final Clock clock;
    private long startMs = -1;
    private String decoders;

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

    /** 从 startMs 开始读的，到什么时候还没读到算卡住。 */
    static long stuckAtMs(long startMs) {
        return Math.max(startMs + STUCK_AFTER_MS, BOOT_SETTLE_MS);
    }

    /** 开始读，马上返回；已经开始过就不再读。onDone 在读的线程上回调。 */
    synchronized void start(final Source source, final Runnable onDone) {
        if (startMs >= 0) return;
        startMs = clock.nowMs();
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
        boolean late = state() == State.STUCK;
        decoders = d;
        Log.i(TAG, "读到解码器 " + d + "，用时 " + (clock.nowMs() - startMs) + "ms" + (late ? "（之前当作卡住了，现在恢复）" : ""));
        notifyAll();
    }

    synchronized State state() {
        if (startMs < 0) return State.IDLE;
        if (decoders != null) return State.READY;
        return clock.nowMs() >= stuckAtMs(startMs) ? State.STUCK : State.READING;
    }

    /** 读到的清单；没读到时是最基本的 avc。 */
    synchronized String decoders() {
        return decoders == null ? DeviceInfo.DEFAULT_DECODERS : decoders;
    }

    /** 等到读完或者确定卡住。不能在主线程上调。 */
    synchronized State awaitSettled() throws InterruptedException {
        State s;
        while ((s = state()) == State.READING) wait(Math.max(1, stuckAtMs(startMs) - clock.nowMs()));
        if (s == State.STUCK) {
            Log.w(TAG, "等了 " + (clock.nowMs() - startMs) + "ms 还没读到解码器清单：当作电视的播放功能卡住了");
        }
        return s;
    }
}
