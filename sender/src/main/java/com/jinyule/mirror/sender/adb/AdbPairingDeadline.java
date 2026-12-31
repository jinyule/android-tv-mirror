package com.jinyule.mirror.sender.adb;

import android.os.SystemClock;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** 排锁、退避、重找和连接共享 elapsedRealtime 截止时间。NONE 不限时且不可撤销。 */
public final class AdbPairingDeadline {
    public static final AdbPairingDeadline NONE = new AdbPairingDeadline(Long.MAX_VALUE);

    public final long at;
    private boolean cancelled;
    private final List<Closeable> open = new ArrayList<>();

    public AdbPairingDeadline(long at) { this.at = at; }

    /** 剩下多少毫秒（不限时为 {@link Long#MAX_VALUE}，撤掉了或到点为 0）。 */
    public synchronized long left(long now) {
        if (cancelled) return 0;
        if (at == Long.MAX_VALUE) return Long.MAX_VALUE;
        return Math.max(0, at - now);
    }

    public long left() { return left(SystemClock.elapsedRealtime()); }
    public boolean over() { return left() <= 0; }
    public synchronized boolean cancelled() { return cancelled; }

    public int stepTimeout(int capMs) {
        long left = left();
        if (left <= 0) return 0;
        return (int) Math.min(capMs, left);
    }

    /** 锁内标记，锁外关连接。后续登记立即关闭。 */
    public void cancel() {
        if (this == NONE) return;
        List<Closeable> toClose;
        synchronized (this) {
            cancelled = true;
            toClose = new ArrayList<>(open);
            open.clear();
        }
        for (Closeable c : toClose) closeQuietly(c);
    }

    public boolean register(Closeable c) {
        if (this == NONE) return true;
        synchronized (this) {
            if (!cancelled) {
                open.add(c);
                return true;
            }
        }
        closeQuietly(c);
        return false;
    }

    public synchronized void unregister(Closeable c) {
        if (this == NONE) return;
        open.remove(c);
    }

    private static void closeQuietly(Closeable c) {
        try {
            c.close();
        } catch (IOException | RuntimeException ignored) {
            // 撤掉时关不掉也不要紧：读写会按超时结束
        }
    }

    @Override public String toString() {
        return at == Long.MAX_VALUE ? "不限时" : "截止 " + at + (cancelled() ? "（已撤）" : "");
    }
}
