package com.jinyule.mirror.sender.vd.builtin;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 连本机 adbd 之前的把关（纯逻辑，时间由调用方传入；线程安全）。依据 EXP-R1 §6（R1b）、协调者转来的 POC 实测和
 * 集成检视 A2、A3：
 * <ul>
 *   <li><b>握手失败要退避</b>：adbd 曾在 TLS 握手线程 SIGABRT 崩溃，init 按 cgroup 清掉所有 adb 进程（助手一起死）。
 *       每一次实际开始的握手失败都马上记账，下一次握手至少隔 1、2、4…秒，封顶 {@link #MAX_HANDSHAKE_BACKOFF_MS}；
 *       连上一次就清零。端口连不上（拒绝连接）不是握手，不记。</li>
 *   <li><b>只在不会被冻的时间里连</b>：OriginOS 的 fast_freezer 在镜投进后台几秒后冻结它，前台服务也挡不住。
 *       镜投在前台或投屏中时不限；否则要有一份<b>有效的凭据</b>（{@link Ticket}）：开机广播、定时任务、填码广播各自
 *       拿一份，带绝对截止时间，可以单独撤销，互不影响（A3：不再共用一个窗口字段）。剩余时间不够这一步要用的，就推迟。</li>
 *   <li>同一时间只开一个握手（单飞），由调用方用锁保证；取得锁之后、每次开始握手之前都要再问一次（A2）。</li>
 * </ul>
 */
public final class AdbdGate {
    public static final long MAX_HANDSHAKE_BACKOFF_MS = 60_000;
    /**
     * 起一次助手至少要剩多少（取锁后、每次开始握手前都按它复核）：握手一般 ≤ 1 秒 + 交接一般 0.3～1 秒 + 流开着盯 2.5 秒
     * + 关流后再盯 1 秒，留一点余量。比填码广播剩下的时间短（A3：原来的 12 秒让后台入口一律推迟）。
     */
    public static final long LAUNCH_NEED_MS = 6_000;
    /** 已经起了助手、要开始等交接时至少要剩多少（盯 2.5 + 1 秒，再留 1 秒等交接）。 */
    public static final long CONFIRM_NEED_MS = 4_500;
    /** 连一下就断开（静默续期、诊断）要剩多少。 */
    public static final long TOUCH_NEED_MS = 3_000;

    /** 兼容旧名（ENG-B 的注释里引用过）。 */
    public static final long LAUNCH_WINDOW_MS = LAUNCH_NEED_MS;
    public static final long TOUCH_WINDOW_MS = TOUCH_NEED_MS;

    public enum Verdict {
        GO,
        /** 刚握手失败过，还在退避。 */
        BACKOFF,
        /** 镜投在后台、没有有效凭据，或者剩余时间不够。 */
        NO_WINDOW,
    }

    /**
     * 一次唤醒（广播、定时任务）给的「这段时间内不会被冻」的凭据：绝对截止时间（elapsedRealtime）+ 可撤销。
     * 过了截止时间或被撤销就失效；失效后排着的工作和后续候选都不再开始（已经开始的握手让它做完）。
     */
    public static final class Ticket {
        public final String who;
        public final long deadline;
        private volatile boolean revoked;

        Ticket(String who, long deadline) {
            this.who = who;
            this.deadline = deadline;
        }

        /** 剩余毫秒；失效时 0。 */
        public long left(long now) {
            return revoked ? 0 : Math.max(0, deadline - now);
        }

        public boolean valid(long now) {
            return left(now) > 0;
        }

        public boolean revoked() {
            return revoked;
        }

        @Override
        public String toString() {
            return who + (revoked ? "（已撤销）" : "（截止 " + deadline + "）");
        }
    }

    private int handshakeFailures;
    /** 上次连上之后握手失败过的端口（复检 F4：候选进度和退避一起记，下一次遍历排到最后试）。 */
    private final java.util.Set<Integer> failedPorts = new java.util.LinkedHashSet<>();
    private long notBefore;
    private long lastOkAt;
    private final List<Ticket> tickets = new ArrayList<>();

    /** 开一份凭据。deadline 是绝对时间（elapsedRealtime），从唤醒入口算起。 */
    public synchronized Ticket open(String who, long deadline) {
        Ticket t = new Ticket(who, deadline);
        tickets.add(t);
        return t;
    }

    /** 撤销这一份（广播结束、onStopJob）；别的凭据不受影响。 */
    public synchronized void close(Ticket t) {
        if (t == null) return;
        t.revoked = true;
        tickets.remove(t);
    }

    /** 剩余可用时间：前台或投屏中不限（{@link Long#MAX_VALUE}）；否则是有效凭据里剩得最多的那份，没有为 0。 */
    public synchronized long budget(long now, boolean foreground, boolean inCast) {
        if (foreground || inCast) return Long.MAX_VALUE;
        long best = 0;
        for (Iterator<Ticket> it = tickets.iterator(); it.hasNext(); ) {
            Ticket t = it.next();
            long left = t.left(now);
            if (left <= 0) {
                it.remove();
                continue;
            }
            best = Math.max(best, left);
        }
        return best;
    }

    /**
     * 能不能现在开始需要 needMs 的一步。窗口优先于退避：没窗口时连退避都不用等。
     *
     * @param now        单调时钟（elapsedRealtime）
     * @param foreground 镜投在前台（可见）
     * @param inCast     正在投屏（镜投在推流，不会被冻）
     */
    public synchronized Verdict check(long now, boolean foreground, boolean inCast, long needMs) {
        if (budget(now, foreground, inCast) < needMs) return Verdict.NO_WINDOW;
        if (now < notBefore) return Verdict.BACKOFF;
        return Verdict.GO;
    }

    /** 还要等多久才过退避（0 = 不用等）。 */
    public synchronized long backoffLeft(long now) {
        return Math.max(0, notBefore - now);
    }

    /** 连上了（握手完成）。wallNow 记成「最近一次成功连接」（静默续期用）。 */
    public synchronized void onConnected(long wallNow) {
        handshakeFailures = 0;
        notBefore = 0;
        lastOkAt = wallNow;
        failedPorts.clear();
    }

    /** 一次实际开始的握手失败了（TLS、协议、被拒）：马上记账。 */
    public synchronized void onHandshakeFailed(long now) {
        handshakeFailures++;
        long d = Math.min(1_000L << Math.min(handshakeFailures - 1, 16), MAX_HANDSHAKE_BACKOFF_MS);
        notBefore = Math.max(notBefore, now + d);
    }

    /** 一次握手失败，连同端口一起记（复检 F4）。 */
    public synchronized void onHandshakeFailed(long now, int port) {
        onHandshakeFailed(now);
        failedPorts.remove(port);
        failedPorts.add(port);
        if (failedPorts.size() > 16) {
            Iterator<Integer> it = failedPorts.iterator();
            it.next();
            it.remove();
        }
    }

    /** 这个端口上次连上之后握手失败过（下一次遍历排到最后试）。 */
    public synchronized boolean recentlyFailed(int port) {
        return failedPorts.contains(port);
    }

    public synchronized int handshakeFailures() {
        return handshakeFailures;
    }

    /** 本进程里最近一次成功连接的墙上时间（0 = 本进程还没连上过；持久化的值在引擎的 prefs 里）。 */
    public synchronized long lastOkAt() {
        return lastOkAt;
    }
}
