package com.jinyule.mirror.sender.vd;

/**
 * 「在 Shizuku 里点启动」之后镜投自己判断有没有真的启动成功（dev-verify-5-user B7 改进方案 C；IMPL-SPEC §12.5）。
 * 纯逻辑，时间由调用方传入（单测见 ShizukuStartWatchTest）。
 *
 * <p>真机事实（B7）：Shizuku 页面显示「Service started」不代表服务端活下来了——有时 1 秒后就被系统清掉；
 * 有时 fork 后就被杀，页面一直停在「Waiting for service」。所以：
 * <ul>
 *   <li>收到 binder 后再等 {@link #CONFIRM_MS}，<b>到点后主动 ping 一次通了</b>（{@link #confirm}）才算启动成功
 *       （{@link Phase#STABLE}）。只看时间不够：死亡通知可能比 2.5 秒的到点晚到（镜投进程被冻结过、binder 线程忙），
 *       那时本地记录还是「活着」（检视 WP-S-5 复检 R1）；</li>
 *   <li>确认之前断开（死亡通知，或回前台复查 / 到点确认时 ping 不通）→ {@link Phase#STOPPED_AGAIN}
 *       （「刚启动又停了」，再点一次启动）；确认过以后再断开是「跑过后停了」（手机重启、被清理），不算这次启动的结论；</li>
 *   <li>镜投成功发出「打开 Shizuku」后 {@link #START_TIMEOUT_MS} 还没收到 binder → {@link Phase#NOT_STARTED}。
 *       回到镜投后至少等 {@link #RESUME_GRACE_MS} 再下这个结论：服务端在跑的话，镜投回到前台时 Shizuku 会马上把
 *       binder 发过来。</li>
 * </ul>
 * 「旧配对失效」（CERTIFICATE_UNKNOWN）镜投检测不到；没有 binder 只说明「还没收到启动成功的消息」，原因不下结论
 * （检视 M6）。一次尝试绑定在引导页上：离开引导 {@link #cancelTry()}；最近一次「去点启动」或「又停了」超过
 * {@link #TRY_TTL_MS} 整个结论连同尝试次数一起作废（检视 m1、复检 m1：过期后不再显示「又停了」，重试从 1 计）。
 *
 * <p>只关心 binder 收到 / 断开，不依赖 Shizuku 管理器 App 的界面；以后换成镜投自己启动服务端（B7 方案 D）时，
 * 把 {@link #received} / {@link #died} 接到新的来源上即可。调用方（{@link ShizukuClient}）在自己的锁里、和 binder
 * 更替同一个临界区里调用 {@link #received} / {@link #died}，本类自己的锁只保证单个调用原子。
 */
public final class ShizukuStartWatch {
    /** 收到 binder 后要稳定多久才算启动成功。 */
    public static final long CONFIRM_MS = 2_500;
    /** 去 Shizuku 点启动后多久还没收到 binder 就算没启动起来。 */
    public static final long START_TIMEOUT_MS = 10_000;
    /** 回到镜投后至少等这么久，才下「没启动起来」的结论（等 Shizuku 把 binder 发过来）。 */
    public static final long RESUME_GRACE_MS = 1_500;
    /** 一次尝试的有效期：超过就当没试过（检视 m1：离开很久再回来不显示旧结论）。 */
    public static final long TRY_TTL_MS = 10 * 60_000;
    /**
     * 确认已到点、探活结果还没回来时多久再看一次（兜底；结果回来会经监听立即更新，复检 R3：不再每 1 ms 醒一次）。
     */
    public static final long PROBE_RETRY_MS = 1_000;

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
    /** 当前 binder 已经在 {@link #CONFIRM_MS} 之后 ping 通过（复检 R1）。 */
    private boolean confirmed;
    private boolean dropped;
    /** 「又停了」的时间（没有时 -1），过期从这里算。 */
    private long dropAt = -1;
    private int tries;
    private int received;

    /**
     * 镜投成功发出了「打开 Shizuku」去点启动。清掉上一次的结论，重新计时。Shizuku 已经稳定在跑时这一次之前的
     * 尝试次数清零（上一轮已经成功了）。
     */
    public synchronized void tryStart(long now) {
        expire(now);
        if (alive && confirmed) tries = 0;
        tryAt = now;
        dropped = false;
        tries++;
    }

    /** 进程被回收后恢复未完成的引导时，把保存的尝试起点放回来（已有尝试或已过期时不动）。 */
    public synchronized void restoreTry(long at, int count, long now) {
        if (tryAt >= 0 || at < 0 || now - at >= TRY_TTL_MS || now < at) return;
        tryAt = at;
        tries = Math.max(tries, count);
    }

    /** 离开引导页：这次尝试作废（再进来不显示旧结论）。binder 本身的状态不动。 */
    public synchronized void cancelTry() {
        clearTry();
    }

    private void clearTry() {
        tryAt = -1;
        dropped = false;
        dropAt = -1;
        tries = 0;
    }

    /**
     * 最近一次「去点启动」或「又停了」已经超过 {@link #TRY_TTL_MS}：这次尝试连同结论、次数一起作废（复检 m1）。
     * 查询和登记前都先调。
     */
    private void expire(long now) {
        long last = Math.max(tryAt, dropped ? dropAt : -1);
        if (last >= 0 && now - last >= TRY_TTL_MS) clearTry();
    }

    /** 镜投回到前台。 */
    public synchronized void resumed(long now) {
        resumeAt = now;
    }

    /** 收到（新的）Shizuku binder。 */
    public synchronized void received(long now) {
        // 复检 m1 残留：先按事件时间结算过期（期间可能一直没人读阶段），旧的尝试次数不能续到新一轮
        expire(now);
        alive = true;
        confirmed = false;
        binderAt = now;
        dropped = false;
        dropAt = -1;
        received++;
    }

    /** 当前 binder 收到满 {@link #CONFIRM_MS} 了，但还没 ping 确认过：调用方该主动探活一次（复检 R1）。 */
    public synchronized boolean confirmDue(long now) {
        return alive && !confirmed && now - binderAt >= CONFIRM_MS;
    }

    /** 离可以确认还有多少毫秒（已到点返回 0）；没有待确认的 binder 时 -1。 */
    public synchronized long confirmWait(long now) {
        if (!alive || confirmed) return -1;
        return Math.max(0, binderAt + CONFIRM_MS - now);
    }

    /** 到点后对当前 binder 的 ping 通了：启动成功。没到点的 ping 不算。返回状态有没有变。 */
    public synchronized boolean confirm(long now) {
        if (!alive || confirmed || now - binderAt < CONFIRM_MS) return false;
        confirmed = true;
        return true;
    }

    /** binder 断开（服务端退出，或回到前台复查 / 到点确认时 ping 不通）。 */
    public synchronized void died(long now) {
        expire(now);
        if (!alive) return;
        // 确认之前断开 = 又停了（死亡通知可能晚于 2.5 秒才到，所以不按时间判断，复检 R1）；
        // 确认过以后再断开（手机重启、被清理）是另一回事，不算这次启动的结论
        if (!confirmed) {
            dropped = true;
            dropAt = now;
        } else {
            tryAt = -1;
            tries = 0;
        }
        alive = false;
        confirmed = false;
        binderAt = -1;
    }

    /** 这一轮（上次成功以后）从镜投去点过几次启动。 */
    public synchronized int tries() {
        return tries;
    }

    /** 进程里一共收到过几次 binder（配对页据此判断「这期间 Shizuku 起来过」，检视 M5）。 */
    public synchronized int receivedCount() {
        return received;
    }

    /** 当前尝试的起点（没有时 -1），给界面保存用。 */
    public synchronized long tryAt() {
        return tryAt;
    }

    public synchronized Phase phase(long now) {
        expire(now);
        if (alive) return confirmed ? Phase.STABLE : Phase.CONFIRMING;
        if (dropped) return Phase.STOPPED_AGAIN;
        if (tryAt < 0) return Phase.NONE;
        boolean graceOver = resumeAt < 0 || now - resumeAt >= RESUME_GRACE_MS;
        return now - tryAt >= START_TIMEOUT_MS && graceOver ? Phase.NOT_STARTED : Phase.WAITING;
    }

    /**
     * 不来新事件时，阶段最早在多少毫秒后可能变（界面据此安排下一次重画）；不会再变时返回 -1。至少返回 1。
     * 确认中已到点时返回 {@link #PROBE_RETRY_MS}：界面看到 {@link #confirmDue} 就请后台探活，结果回来经监听更新，
     * 这里只是兜底。
     */
    public synchronized long recheckIn(long now) {
        switch (phase(now)) {
            case CONFIRMING: {
                long left = binderAt + CONFIRM_MS - now;
                return left > 0 ? left : PROBE_RETRY_MS;
            }
            case STOPPED_AGAIN:
                return Math.max(1, dropAt + TRY_TTL_MS - now);
            case WAITING: {
                long due = tryAt + START_TIMEOUT_MS;
                if (resumeAt >= 0) due = Math.max(due, resumeAt + RESUME_GRACE_MS);
                return Math.max(1, due - now);
            }
            case NOT_STARTED:
                return Math.max(1, tryAt + TRY_TTL_MS - now);
            default:
                return -1;
        }
    }
}
