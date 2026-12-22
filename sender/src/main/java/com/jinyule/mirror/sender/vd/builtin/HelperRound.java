package com.jinyule.mirror.sender.vd.builtin;

import com.jinyule.mirror.sender.vd.ShizukuStartWatch;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;

/**
 * 镜投助手「一轮准备」的纯状态机（IMPL-SPEC §12.10.13 #23；照 Mika {@code BuiltinShellEngine} 的思路）。不做 I/O、不读时钟，
 * 时间全由调用方传入，便于单测。线程安全（方法都加锁）。
 *
 * <p>一轮最多 {@link #MAX_ATTEMPTS} 次尝试，失败之间退避 {@link #BACKOFF_MS}（2、4、8、16 秒，BEHAVIOR 增补稿 §4）。
 * 一次尝试（时序按协调者对检视 M5 的决定）：CONNECTING → LAUNCHING → WAITING_HANDOFF →（收到 Binder）HOLDING
 * （adb 流开着，盯 {@link #CONFIRM_MS}，到点对<b>同一代</b> Binder 主动 ping）→（ping 通后关连接）CONFIRMING
 * （再盯 {@link #POST_CLOSE_MS}，确认关流时没被一起清掉，到点再 ping）→ READY。界面的「确认中」覆盖 HOLDING + CONFIRMING。
 *
 * <p>照搬 Shizuku 复检 R1 的教训（f600335）：确认之前断开（死亡通知，或到点 ping 不通）<b>一律</b>算「起来又停了」
 * （{@link FailCause#STOPPED_AGAIN}），不按时间切分；死亡通知晚到也不会被当成「就绪后又停了」。确认过以后再断开是
 * 「就绪后丢了」（{@link Lost}），由看门狗按 {@link #afterLost} 决定怎么办，不算这一轮的结论。
 *
 * <p>代次：每次开新一轮、主动交接、停止都换代；回调带上开始时拿到的代次，代次变了的结果一概不用。
 *
 * <p>乐观恢复（{@link #begin(boolean, long, boolean)} 的 optimistic）：投屏中助手就绪后丢了、立刻重启的那一轮，第一次尝试
 * 收到交接后就算「暂用」（{@link #provisional}），投屏那边可以先接着用这个 Binder，确认窗口照常走；确认前断开照旧按
 * 「起来又停了」失败，而且这一轮之后的尝试不再乐观（回到原来的确认语义）。首次准备、刚配好、开机恢复都不乐观。
 */
public final class HelperRound {
    public static final int MAX_ATTEMPTS = 5;
    /** 退避：第 n 次失败后等 BACKOFF_MS[n-1] 再开始第 n+1 次。 */
    static final long[] BACKOFF_MS = {2_000, 4_000, 8_000, 16_000};
    /** 交接后流开着盯多久才关，和 §12.5 启动判定共用 2.5 秒（IMPL-SPEC §12.10.1「成功只认一件事」；M5 决定）。 */
    public static final long CONFIRM_MS = ShizukuStartWatch.CONFIRM_MS;
    /** 关连接后再盯多久（M5 决定：1 秒，确认关流时没被一起清掉）。 */
    public static final long POST_CLOSE_MS = 1_000;
    /** 看门狗：前台时助手就绪后死了，等多久再开新一轮（adbd 被 init 重启要一两秒，R1b）。 */
    public static final long WATCHDOG_DELAY_MS = 2_000;

    public enum Phase { IDLE, CONNECTING, LAUNCHING, WAITING_HANDOFF, HOLDING, CONFIRMING, RETRY_WAIT, READY, FAILED }

    /** 失败之后怎么办。 */
    public static final class Decision {
        /** RETRY_WAIT 或 FAILED。 */
        public final Phase phase;
        /** RETRY_WAIT 时多久后开始下一次。 */
        public final long delayMs;
        /** 这一次的原因；FAILED 时是这一轮的主因。 */
        public final FailCause cause;
        /** RETRY_WAIT 时下一次是第几次。 */
        public final int nextAttempt;

        Decision(Phase phase, long delayMs, FailCause cause, int nextAttempt) {
            this.phase = phase;
            this.delayMs = delayMs;
            this.cause = cause;
            this.nextAttempt = nextAttempt;
        }

        @Override
        public String toString() {
            return phase + (phase == Phase.RETRY_WAIT ? " " + delayMs + "ms → #" + nextAttempt : "") + " " + cause;
        }
    }

    /** 就绪后的 Binder 丢了（不是这一轮的失败）。 */
    public static final class Lost {
        public final long upMs;

        Lost(long upMs) {
            this.upMs = upMs;
        }
    }

    /** 就绪后丢了助手时看门狗的做法（§12.10.2「什么时候自动启动」末两行，设计决策 9）。 */
    public enum AfterLost {
        /** 投屏中：立刻重启（算一次「重绑」，计数在投屏那边）。 */
        RESTART_NOW,
        /** 镜投在前台、没在投屏：退避后重启（R1b：多半是 adbd 被重启了）。 */
        RESTART_LATER,
        /** 不在投屏、镜投在后台：不马上拉起，等下次要用时（省电）。 */
        WAIT,
    }

    /** 就绪后多久内死掉算「短命」（检视 M4）。 */
    public static final long SHORT_LIFE_MS = 60_000;
    /** 连续几次短命后看门狗不再自己重起（投屏中由投屏那边的重绑计数管），等下次要用时再说。 */
    public static final int MAX_SHORT_LIVES = 3;

    /**
     * @param shortLives 连续「就绪后 {@link #SHORT_LIFE_MS} 内就死」的次数（含这一次），跨轮次累计，就绪后活过 60 秒清零
     */
    public static AfterLost afterLost(boolean inCast, boolean foreground, int shortLives) {
        if (inCast) return AfterLost.RESTART_NOW;
        if (!foreground || shortLives >= MAX_SHORT_LIVES) return AfterLost.WAIT;
        return AfterLost.RESTART_LATER;
    }

    private int shortLives;

    /** 连续短命次数（见 {@link #afterLost}）。 */
    public synchronized int shortLives() {
        return shortLives;
    }

    /** 用户主动要准备（再试一次、点开始投屏）：短命计数清零。 */
    public synchronized void resetShortLives() {
        shortLives = 0;
    }

    /** 不会自动重试的原因（BEHAVIOR 增补稿 §4「重试」）。 */
    public static boolean retryable(FailCause c) {
        switch (c) {
            case STOPPED_AGAIN:
            case CONNECT_FAILED:
            case NO_HANDOFF:
            case OTHER:
                return true;
            default:
                return false;
        }
    }

    private final long confirmMs;
    private final long postCloseMs;
    private final long[] backoffMs;

    public HelperRound() {
        this(CONFIRM_MS, POST_CLOSE_MS, BACKOFF_MS);
    }

    /** 单测用：缩短时长。 */
    public HelperRound(long confirmMs, long postCloseMs, long[] backoffMs) {
        if (backoffMs.length < MAX_ATTEMPTS - 1) throw new IllegalArgumentException("退避要有 " + (MAX_ATTEMPTS - 1) + " 档");
        this.confirmMs = confirmMs;
        this.postCloseMs = postCloseMs;
        this.backoffMs = backoffMs.clone();
    }

    public long confirmMs() {
        return confirmMs;
    }

    public long postCloseMs() {
        return postCloseMs;
    }

    private int generation;
    private Phase phase = Phase.IDLE;
    private int attempt;
    private final int[] counts = new int[FailCause.values().length];
    /** 每种原因最近一次出现是第几次失败（并列时取最近的）。 */
    private final int[] lastSeen = new int[FailCause.values().length];
    private int failures;
    private FailCause lastCause = FailCause.NONE;
    private FailCause roundCause = FailCause.NONE;
    private long confirmAt = -1;
    private long holdUntil = -1;
    /** HOLDING 到点 ping 通了，等调用方关连接。 */
    private boolean held;
    private long readyAt = -1;
    /** 这一代是主动来交接的助手（没有 adb 流、不计尝试次数）。 */
    private boolean adopted;
    /** 这一轮是投屏中就绪后丢了的乐观恢复，且还没失败过（见类说明）。 */
    private boolean optimistic;
    /** 最近一次走到 READY 的代次（-1 没有）。 */
    private int readyGeneration = -1;

    /** 这一轮开始的时刻，见 {@link #startedAt()}。 */
    private long startedAt;

    public synchronized int generation() {
        return generation;
    }

    public synchronized Phase phase() {
        return phase;
    }

    public synchronized int attempt() {
        return attempt;
    }

    /** FAILED 时这一轮的主因；其他状态是最近一次失败的原因（没有时 NONE）。 */
    public synchronized FailCause cause() {
        return phase == Phase.FAILED ? roundCause : lastCause;
    }

    public synchronized boolean current(int gen) {
        return gen == generation;
    }

    /** 正在准备（含退避等待）。 */
    public synchronized boolean preparing() {
        return isPreparing(phase);
    }

    /** 已收到 Binder、还没确认（界面「确认中」）。 */
    public synchronized boolean confirming() {
        return phase == Phase.HOLDING || phase == Phase.CONFIRMING;
    }

    public synchronized long readyAt() {
        return readyAt;
    }

    private static boolean isPreparing(Phase p) {
        switch (p) {
            case CONNECTING:
            case LAUNCHING:
            case WAITING_HANDOFF:
            case HOLDING:
            case CONFIRMING:
            case RETRY_WAIT:
                return true;
            default:
                return false;
        }
    }

    /**
     * 开新一轮。正在准备或已就绪时不重复开，返回 -1。FAILED 时只有 {@code clearFailed} 为真才重来（用户点「再试一次」、
     * 环境变了），否则返回 -1、保持 FAILED（免得每次回前台都自动再试一轮）。成功返回新代次，状态 CONNECTING、第 1 次。
     */
    public synchronized int begin(boolean clearFailed) {
        return begin(clearFailed, 0);
    }

    /** 同 {@link #begin(boolean)}，并记下这一轮开始的 elapsedRealtime（{@link #startedAt()}，今晚复检 M7）。 */
    public synchronized int begin(boolean clearFailed, long now) {
        return begin(clearFailed, now, false);
    }

    /**
     * 同 {@link #begin(boolean, long)}；optimistic 为真表示这一轮是投屏中就绪后丢了的立刻重启（看门狗 RESTART_NOW），
     * 第一次尝试交接后即可暂用（{@link #provisional}）。
     */
    public synchronized int begin(boolean clearFailed, long now, boolean optimistic) {
        if (isPreparing(phase) || phase == Phase.READY) return -1;
        if (phase == Phase.FAILED && !clearFailed) return -1;
        generation++;
        attempt = 1;
        failures = 0;
        java.util.Arrays.fill(counts, 0);
        java.util.Arrays.fill(lastSeen, 0);
        lastCause = FailCause.NONE;
        roundCause = FailCause.NONE;
        confirmAt = -1;
        adopted = false;
        this.optimistic = optimistic;
        phase = Phase.CONNECTING;
        startedAt = now;
        return generation;
    }

    /**
     * 助手自己来交接（镜投重启后、助手用 resume 口令重新交接；或者旧的一轮之外到达）。不管当前在做什么都换代：
     * 正在跑的尝试作废，直接进 CONFIRMING（没有 adb 流可关，盯满 {@link #CONFIRM_MS}），到点 ping 通即 READY。返回新代次。
     */
    public synchronized int adopt(long now) {
        generation++;
        attempt = 0;
        adopted = true;
        optimistic = false;
        phase = Phase.CONFIRMING;
        confirmAt = now + confirmMs;
        startedAt = now;
        return generation;
    }

    /**
     * 当前这一轮（{@link #phase()} 说的那一轮）开始的 elapsedRealtime；空闲（没有在说哪一轮）时为 0。
     * 每次 {@link #begin(boolean, long)} / {@link #adopt} 换成新的时刻（今晚复检 M7）。
     */
    public synchronized long startedAt() {
        return phase == Phase.IDLE ? 0 : startedAt;
    }

    public synchronized boolean adoptedGeneration(int gen) {
        return gen == generation && adopted;
    }

    /** 这一代是乐观恢复、已收到交接还在确认（HOLDING / CONFIRMING）：投屏那边可以先暂用它的 Binder。 */
    public synchronized boolean provisional(int gen) {
        return gen == generation && optimistic && (phase == Phase.HOLDING || phase == Phase.CONFIRMING);
    }

    /** 这一代是否走到过 READY（之后又丢了也算）。暂用的 Binder 断开时据此区分「确认前又死了」和「就绪后丢了」。 */
    public synchronized boolean reachedReady(int gen) {
        return gen >= 0 && gen == readyGeneration;
    }

    /** CONNECTING → LAUNCHING → WAITING_HANDOFF 的推进。代次不对或不在准备中返回 false。 */
    public synchronized boolean to(int gen, Phase next) {
        if (gen != generation || !isPreparing(phase) || phase == Phase.RETRY_WAIT) return false;
        if (next != Phase.CONNECTING && next != Phase.LAUNCHING && next != Phase.WAITING_HANDOFF) {
            throw new IllegalArgumentException("只能推进到连接 / 启动 / 等交接：" + next);
        }
        phase = next;
        return true;
    }

    /** 收到这一代的 Binder：进 HOLDING（流开着盯 {@link #CONFIRM_MS}）。 */
    public synchronized boolean handoff(int gen, long now) {
        if (gen != generation || !isPreparing(phase) || phase == Phase.RETRY_WAIT || phase == Phase.HOLDING
                || phase == Phase.CONFIRMING) return false;
        phase = Phase.HOLDING;
        holdUntil = now + confirmMs;
        held = false;
        return true;
    }

    /** 离流开着的那段到点还有多少毫秒（已到点 0）；这一代不在 HOLDING 时 -1。 */
    public synchronized long holdWait(int gen, long now) {
        if (gen != generation || phase != Phase.HOLDING) return -1;
        return Math.max(0, holdUntil - now);
    }

    /**
     * 流开着的那段到点：调用方对这一代 Binder 主动 ping（锁外），把结果带回来。没到点 / 代次不对返回 null 且不变；
     * ping 通返回 null，{@link #heldOk} 变真，调用方接着关连接再调 {@link #streamClosed}；不通 → 「起来又停了」。
     */
    public synchronized Decision hold(int gen, long now, boolean pingOk) {
        if (gen != generation || phase != Phase.HOLDING || now < holdUntil) return null;
        if (pingOk) {
            held = true;
            return null;
        }
        return failLocked(FailCause.STOPPED_AGAIN);
    }

    public synchronized boolean heldOk(int gen) {
        return gen == generation && phase == Phase.HOLDING && held;
    }

    /** 已关连接：进 CONFIRMING，{@link #POST_CLOSE_MS} 后到点确认。必须先 {@link #hold} 通过。 */
    public synchronized boolean streamClosed(int gen, long now) {
        if (gen != generation || phase != Phase.HOLDING || !held) return false;
        phase = Phase.CONFIRMING;
        confirmAt = now + postCloseMs;
        return true;
    }

    /** 离到点确认还有多少毫秒（已到点 0）；这一代不在 CONFIRMING 时 -1。 */
    public synchronized long confirmWait(int gen, long now) {
        if (gen != generation || phase != Phase.CONFIRMING) return -1;
        return Math.max(0, confirmAt - now);
    }

    /**
     * 到点确认：调用方对这一代的 Binder 主动 ping（锁外做），把结果带回来。没到点的 ping 不算（返回 null，状态不变）；
     * 代次不对返回 null。ping 通 → READY（返回 null，看 {@link #phase}）；ping 不通 → 按「起来又停了」失败，返回决定。
     */
    public synchronized Decision confirm(int gen, long now, boolean pingOk) {
        if (gen != generation || phase != Phase.CONFIRMING || now < confirmAt) return null;
        if (pingOk) {
            phase = Phase.READY;
            readyAt = now;
            readyGeneration = generation;
            optimistic = false;
            failures = 0;
            return null;
        }
        return failLocked(FailCause.STOPPED_AGAIN);
    }

    /**
     * 这一次失败。代次不对或不在准备中返回 null（结果作废）。能重试且没用完 → RETRY_WAIT（attempt 变成下一次）；
     * 否则 → FAILED，cause 是这一轮的主因。
     */
    public synchronized Decision fail(int gen, FailCause cause) {
        if (gen != generation || !isPreparing(phase) || phase == Phase.RETRY_WAIT) return null;
        return failLocked(cause);
    }

    private Decision failLocked(FailCause cause) {
        failures++;
        counts[cause.ordinal()]++;
        lastSeen[cause.ordinal()] = failures;
        lastCause = cause;
        confirmAt = -1;
        holdUntil = -1;
        held = false;
        // 乐观恢复的这一次没站住：这一轮之后的尝试回到原来的确认语义（不再暂用）
        optimistic = false;
        if (adopted) {
            // 主动交接的助手没站住：不算这一轮的尝试，交给调用方按看门狗规则决定要不要自己起一个
            adopted = false;
            phase = Phase.IDLE;
            return new Decision(Phase.IDLE, 0, cause, 0);
        }
        if (!retryable(cause)) {
            phase = Phase.FAILED;
            roundCause = cause;
            return new Decision(Phase.FAILED, 0, cause, 0);
        }
        if (attempt >= MAX_ATTEMPTS) {
            phase = Phase.FAILED;
            roundCause = mainCause();
            return new Decision(Phase.FAILED, 0, roundCause, 0);
        }
        long d = backoffMs[Math.min(attempt, backoffMs.length) - 1];
        attempt++;
        phase = Phase.RETRY_WAIT;
        return new Decision(Phase.RETRY_WAIT, d, cause, attempt);
    }

    /** 退避到点：RETRY_WAIT → CONNECTING。代次不对返回 false。 */
    public synchronized boolean retryNow(int gen) {
        if (gen != generation || phase != Phase.RETRY_WAIT) return false;
        phase = Phase.CONNECTING;
        return true;
    }

    /**
     * 这一代的 Binder 死了（死亡通知，任何线程）。确认之前 → 按「起来又停了」失败（返回 Decision）；READY 之后 →
     * 回到 IDLE，返回 {@link Lost}；其他情况（代次不对、已失败）返回 null。
     */
    public synchronized Object died(int gen, long now) {
        if (gen != generation) return null;
        if (phase == Phase.HOLDING || phase == Phase.CONFIRMING) return failLocked(FailCause.STOPPED_AGAIN);
        if (phase == Phase.READY) {
            long up = readyAt < 0 ? 0 : now - readyAt;
            shortLives = up < SHORT_LIFE_MS ? shortLives + 1 : 0;
            phase = Phase.IDLE;
            readyAt = -1;
            return new Lost(up);
        }
        return null;
    }

    /** 停止（用户停、解除配对、进程要退出）：换代，回 IDLE。 */
    public synchronized void stop() {
        generation++;
        phase = Phase.IDLE;
        attempt = 0;
        confirmAt = -1;
        readyAt = -1;
        adopted = false;
        optimistic = false;
    }

    /** 清掉「这一轮失败」（换网络、重新配对成功、解除配对）；不在 FAILED 时不动。 */
    public synchronized void clearFailed() {
        if (phase == Phase.FAILED) {
            phase = Phase.IDLE;
            roundCause = FailCause.NONE;
        }
    }

    /**
     * 这一轮的主因：「起来又停了」只有<b>过半</b>时才是它（V49 用 vd_hs4_failed_stopped，集成检视 a3）；否则在其余原因里
     * 取次数最多的，并列时取最近出现的。只有「起来又停了」又没过半是不可能的（那就是 100%）。
     */
    synchronized FailCause mainCause() {
        if (failures == 0) return FailCause.NONE;
        if (counts[FailCause.STOPPED_AGAIN.ordinal()] * 2 > failures) return FailCause.STOPPED_AGAIN;
        FailCause best = FailCause.NONE;
        for (FailCause c : FailCause.values()) {
            if (c == FailCause.NONE || c == FailCause.STOPPED_AGAIN || counts[c.ordinal()] == 0) continue;
            if (best == FailCause.NONE || counts[c.ordinal()] > counts[best.ordinal()]
                    || (counts[c.ordinal()] == counts[best.ordinal()] && lastSeen[c.ordinal()] > lastSeen[best.ordinal()])) {
                best = c;
            }
        }
        return best == FailCause.NONE ? FailCause.STOPPED_AGAIN : best;
    }

    /** 快照用的一份视图：各字段在同一次加锁里读出，属于同一轮（夜间复检 Major 6）。 */
    public static final class View {
        public final int generation;
        public final Phase phase;
        public final int attempt;
        public final FailCause cause;
        public final boolean confirming;
        public final long readyAt;
        /** 同 {@link HelperRound#startedAt()}：空闲为 0。 */
        public final long startedAt;
        public final String detail;

        View(int generation, Phase phase, int attempt, FailCause cause, boolean confirming, long readyAt, long startedAt,
                String detail) {
            this.generation = generation;
            this.phase = phase;
            this.attempt = attempt;
            this.cause = cause;
            this.confirming = confirming;
            this.readyAt = readyAt;
            this.startedAt = startedAt;
            this.detail = detail;
        }
    }

    /** 一次加锁读出快照要的几项（分开调 phase()、startedAt()、cause() 可能读到两轮的数据）。 */
    public synchronized View view() {
        return new View(generation, phase, attempt, cause(), confirming(), readyAt, startedAt(), toString());
    }

    @Override
    public synchronized String toString() {
        return "HelperRound{gen " + generation + ", " + phase + ", #" + attempt + ", failures " + failures
                + ", last " + lastCause + ", round " + roundCause + (adopted ? ", adopted" : "")
                + (optimistic ? ", optimistic" : "") + "}";
    }
}
