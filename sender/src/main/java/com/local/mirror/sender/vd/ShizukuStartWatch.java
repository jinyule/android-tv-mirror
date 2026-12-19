package com.local.mirror.sender.vd;

/**
 * 「在 Shizuku 里点启动」之后镜投自己判断有没有真的启动成功（dev-verify-5-user B7 改进方案 C；IMPL-SPEC §12.5）。
 * 纯逻辑，时间由调用方传入（单测见 ShizukuStartWatchTest）。
 *
 * <p>真机事实（B7）：Shizuku 页面显示「Service started」不代表服务端活下来了——有时 1 秒后就被系统清掉；
 * 有时 fork 后就被杀，页面一直停在「Waiting for service」。所以：
 * <ul>
 *   <li>收到 binder 后再等 {@link #CONFIRM_MS}，没断开才算启动成功（{@link Phase#STABLE}）；</li>
 *   <li>收到后 {@link #CONFIRM_MS} 内又断开 → {@link Phase#STOPPED_AGAIN}（「刚启动又停了」，再点一次启动）；</li>
 *   <li>从镜投去 Shizuku 点启动后 {@link #START_TIMEOUT_MS} 还没收到 binder → {@link Phase#NOT_STARTED}
 *       （关掉启动页再点一次；报错或者一直不行就重新配对）。回到镜投后至少等 {@link #RESUME_GRACE_MS}
 *       再下这个结论：服务端在跑的话，镜投回到前台时 Shizuku 会马上把 binder 发过来。</li>
 * </ul>
 * 「旧配对失效」（CERTIFICATE_UNKNOWN）镜投检测不到，用「点了启动一段时间仍未就绪」来引导重新配对。
 *
 * <p>只关心 binder 收到 / 断开，不依赖 Shizuku 管理器 App 的界面；以后换成镜投自己启动服务端（B7 方案 D）时，
 * 把 {@link #received} / {@link #died} 接到新的来源上即可。线程安全（binder 线程写、主线程读）。
 */
public final class ShizukuStartWatch {
    /** 收到 binder 后要稳定多久才算启动成功。 */
    public static final long CONFIRM_MS = 2_500;
    /** 去 Shizuku 点启动后多久还没收到 binder 就算没启动起来。 */
    public static final long START_TIMEOUT_MS = 10_000;
    /** 回到镜投后至少等这么久，才下「没启动起来」的结论（等 Shizuku 把 binder 发过来）。 */
    public static final long RESUME_GRACE_MS = 1_500;

    public enum Phase {
        /** 没在启动流程里（还没从镜投去点过启动，或者上一次已经有结论并被清掉）。 */
        NONE,
        /** 去点启动了，还在等 binder。 */
        WAITING,
        /** 收到了 binder，正在确认它没有马上断开。 */
        CONFIRMING,
        /** binder 已经稳定 {@link #CONFIRM_MS}：启动成功。 */
        STABLE,
        /** 收到 binder 后很快又断开了：Shizuku 刚启动又停了。 */
        STOPPED_AGAIN,
        /** 点了启动 {@link #START_TIMEOUT_MS} 还没收到 binder。 */
        NOT_STARTED
    }

    private long tryAt = -1;
    private long resumeAt = -1;
    private long binderAt = -1;
    private boolean alive;
    private boolean dropped;
    private int tries;

    /** 用户从镜投去 Shizuku 点「启动」（点了「打开 Shizuku」）。清掉上一次的结论，重新计时。 */
    public synchronized void tryStart(long now) {
        tryAt = now;
        dropped = false;
        tries++;
    }

    /** 镜投回到前台。 */
    public synchronized void resumed(long now) {
        resumeAt = now;
    }

    /** 收到（新的）Shizuku binder。 */
    public synchronized void received(long now) {
        alive = true;
        binderAt = now;
        dropped = false;
    }

    /** binder 断开（服务端退出，或回到前台复查时 ping 不通）。 */
    public synchronized void died(long now) {
        if (!alive) return;
        // 刚收到就断开 = 又停了；稳定跑过以后再断开（手机重启、被清理）是另一回事，不算这次启动的结论
        if (now - binderAt < CONFIRM_MS) dropped = true;
        else tryAt = -1;
        alive = false;
        binderAt = -1;
    }

    /** 本进程里从镜投去点过几次启动。 */
    public synchronized int tries() {
        return tries;
    }

    public synchronized Phase phase(long now) {
        if (alive) return now - binderAt >= CONFIRM_MS ? Phase.STABLE : Phase.CONFIRMING;
        if (dropped) return Phase.STOPPED_AGAIN;
        if (tryAt < 0) return Phase.NONE;
        boolean graceOver = resumeAt < 0 || now - resumeAt >= RESUME_GRACE_MS;
        return now - tryAt >= START_TIMEOUT_MS && graceOver ? Phase.NOT_STARTED : Phase.WAITING;
    }

    /** 不来新事件时，阶段最早在多少毫秒后可能变（界面据此安排下一次重画）；不会再变时返回 -1。 */
    public synchronized long recheckIn(long now) {
        switch (phase(now)) {
            case CONFIRMING:
                return Math.max(1, binderAt + CONFIRM_MS - now);
            case WAITING: {
                long due = tryAt + START_TIMEOUT_MS;
                if (resumeAt >= 0) due = Math.max(due, resumeAt + RESUME_GRACE_MS);
                return Math.max(1, due - now);
            }
            default:
                return -1;
        }
    }
}
