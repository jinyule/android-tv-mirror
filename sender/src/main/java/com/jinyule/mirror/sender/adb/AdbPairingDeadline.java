package com.jinyule.mirror.sender.adb;

import android.os.SystemClock;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 一次配对的绝对截止时间（集成复检 REVIEW-p1-fix-engine F5）：填码广播从收到起最多挂 8 秒，配对的每一步（排握手锁、
 * 退避、重新找端口、连接、TLS、交换）都按同一个截止时间算剩下多少，不各自重新计时。广播结束时 {@link #cancel} 撤掉：
 * 正在用的连接马上关掉，后面的步骤不再开始。
 *
 * <p>时基是 {@link SystemClock#elapsedRealtime()}。{@link #NONE} 不限时（页面里手填，镜投在前台）。
 */
public final class AdbPairingDeadline {
    /** 不限时。 */
    public static final AdbPairingDeadline NONE = new AdbPairingDeadline(Long.MAX_VALUE);

    /** 绝对截止时间（elapsedRealtime）。 */
    public final long at;
    private boolean cancelled;
    private final List<Closeable> open = new ArrayList<>();

    public AdbPairingDeadline(long at) {
        this.at = at;
    }

    /** 剩下多少毫秒（不限时为 {@link Long#MAX_VALUE}，撤掉了或到点为 0）。 */
    public synchronized long left(long now) {
        if (cancelled) return 0;
        if (at == Long.MAX_VALUE) return Long.MAX_VALUE;
        return Math.max(0, at - now);
    }

    public long left() {
        return left(SystemClock.elapsedRealtime());
    }

    /** 撤掉了，或者到点了。 */
    public boolean over() {
        return left() <= 0;
    }

    public synchronized boolean cancelled() {
        return cancelled;
    }

    /** 单个阻塞步骤的超时：不超过 {@code capMs}，也不超过剩下的时间；剩下的不到 1 毫秒返回 0（这一步别开始）。 */
    public int stepTimeout(int capMs) {
        long left = left();
        if (left <= 0) return 0;
        return (int) Math.min(capMs, left);
    }

    /** 撤掉：登记着的连接全部关掉，之后再登记的当场关。可以重复调。{@link #NONE} 撤不掉（什么都不做）。 */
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

    /** 登记一个撤掉时要关的连接；已经撤掉了就当场关掉，返回 false。 */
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

    @Override
    public String toString() {
        return at == Long.MAX_VALUE ? "不限时" : "截止 " + at + (cancelled() ? "（已撤）" : "");
    }
}
