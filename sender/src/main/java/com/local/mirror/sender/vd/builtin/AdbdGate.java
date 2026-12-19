package com.local.mirror.sender.vd.builtin;

/**
 * 连本机 adbd 之前的把关（纯逻辑，时间由调用方传入；线程安全）。依据 EXP-R1 §6（R1b）和协调者转来的 POC 实测：
 * <ul>
 *   <li><b>握手失败要退避</b>：adbd 曾在 TLS 握手线程 SIGABRT 崩溃，init 按 cgroup 清掉所有 adb 进程（助手一起死）。
 *       连续握手失败后，下一次连接至少隔 1、2、4…秒，封顶 {@link #MAX_HANDSHAKE_BACKOFF_MS}；连上一次就清零。
 *       端口连不上（拒绝连接、找不到端口）不是握手，不退避（轮内退避已经够了）。</li>
 *   <li><b>只在不会被冻的窗口里连</b>：OriginOS 的 fast_freezer 在镜投进后台 5～6 秒后冻结它，前台服务也挡不住；
 *       握手中途被冻 = 「握手中途断开」，可能触发 R1b。所以只在镜投在前台、投屏中、或者调用方给了一个确定的窗口
 *       （开机广播 goAsync、定时任务）且剩余时间够用时才连。不够就推迟到下次打开镜投。</li>
 *   <li>同一时间只开一个握手（单飞），由调用方用锁保证（见 VdHelperConnector）。</li>
 * </ul>
 */
public final class AdbdGate {
    public static final long MAX_HANDSHAKE_BACKOFF_MS = 60_000;
    /** 起一次助手要的窗口：连接 ≤ 5 秒 + 交接一般 1～2 秒 + 流开着盯 2.5 秒 + 关流后再盯 1 秒，留点余量。 */
    public static final long LAUNCH_WINDOW_MS = 12_000;
    /** 连一下就断开（静默续期）要的窗口。 */
    public static final long TOUCH_WINDOW_MS = 6_000;

    public enum Verdict {
        GO,
        /** 刚握手失败过，还在退避。 */
        BACKOFF,
        /** 镜投在后台、没有确定的窗口，或者窗口剩余时间不够。 */
        NO_WINDOW,
    }

    private int handshakeFailures;
    private long notBefore;
    private long windowUntil = -1;
    private long lastOkAt;

    /**
     * 能不能现在连。
     *
     * @param now        单调时钟（elapsedRealtime）
     * @param foreground 镜投在前台（可见）
     * @param inCast     正在投屏（镜投在推流，不会被冻）
     * @param needMs     这次要用多长的窗口
     */
    public synchronized Verdict check(long now, boolean foreground, boolean inCast, long needMs) {
        if (!foreground && !inCast && (windowUntil < 0 || windowUntil - now < needMs)) return Verdict.NO_WINDOW;
        if (now < notBefore) return Verdict.BACKOFF;
        return Verdict.GO;
    }

    /** 还要等多久才过退避（0 = 不用等）。 */
    public synchronized long backoffLeft(long now) {
        return Math.max(0, notBefore - now);
    }

    /** 调用方确定在 until 之前镜投不会被冻（广播 goAsync、定时任务）。 */
    public synchronized void openWindow(long until) {
        windowUntil = Math.max(windowUntil, until);
    }

    public synchronized void closeWindow() {
        windowUntil = -1;
    }

    /** 连上了（握手完成）。wallNow 记成「最近一次成功连接」（静默续期用）。 */
    public synchronized void onConnected(long wallNow) {
        handshakeFailures = 0;
        notBefore = 0;
        lastOkAt = wallNow;
    }

    /** TLS 握手 / 协议失败。 */
    public synchronized void onHandshakeFailed(long now) {
        handshakeFailures++;
        long d = Math.min(1_000L << Math.min(handshakeFailures - 1, 16), MAX_HANDSHAKE_BACKOFF_MS);
        notBefore = now + d;
    }

    public synchronized int handshakeFailures() {
        return handshakeFailures;
    }

    /** 本进程里最近一次成功连接的墙上时间（0 = 本进程还没连上过；持久化的值在引擎的 prefs 里）。 */
    public synchronized long lastOkAt() {
        return lastOkAt;
    }
}
