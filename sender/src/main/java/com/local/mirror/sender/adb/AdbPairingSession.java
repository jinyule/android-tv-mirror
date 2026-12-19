package com.local.mirror.sender.adb;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 一次配对会话的状态（IMPL-SPEC §12.10.4 第 3 步子状态、§12.10.6；BEHAVIOR 增补稿 §3）。
 * 不可变：每个事件返回新的一份，{@link AdbPairingCoordinator} 换上并持久化。纯逻辑，JVM 单测见 AdbPairingSessionTest。
 *
 * <p>时间用两种钟：{@code elapsed}（开机后的毫秒，进程被杀不受影响，用来算滑动窗口）和 {@code wall}（墙上时钟，
 * 只用来认出「中间重启过」：两者之差就是开机时刻，变了说明重启过，旧的 elapsed 作废）。
 */
public final class AdbPairingSession {
    /** 会话阶段。 */
    public enum Phase {
        /** 没有会话（从没开始过，或用户点了「不配了」、解除配对）。页面 V41。 */
        IDLE,
        /** 会话中，还没找到配对码弹框（填码通知已静静放好）。V42 / N1。 */
        WAITING,
        /** 找到了本机的配对服务，等填码。V43 / N2。 */
        FOUND,
        /** 收到配对码，正在配对。V44 / N6。 */
        PAIRING,
        /** 配对好了，镜投助手正在准备。V48 / N7。 */
        PREPARING,
        /** 镜投助手就绪。N8（8 秒后撤）；页面进 V10。 */
        DONE,
        /** 配对好了，但镜投助手没起来（或要回镜投处理）。N9；页面 V49。 */
        PROBLEM,
        /** 会话因失败结束（{@link #failure}：P4 等太久、P6 断了 Wi‑Fi、P5 通知不能用…）。V45 / V46。 */
        FAILED;

        /** 会话还开着（通知里的输入框在，滑动窗口在走）。 */
        public boolean open() {
            return this == WAITING || this == FOUND || this == PAIRING;
        }

        /** 配对已经成功（之后的事归引擎）。 */
        public boolean paired() {
            return this == PREPARING || this == DONE || this == PROBLEM;
        }
    }

    /** 10 分钟滑动窗口：每次开始、点通知 / 回到配对页、填码都从当下重新算。 */
    public static final long WINDOW_MS = 10 * 60_000L;
    /** 开机时刻前后差这么多以内算同一次开机（墙上时钟会被网络校时拨动）。 */
    static final long BOOT_SLACK_MS = 60_000L;

    public static final AdbPairingSession NONE = new AdbPairingSession(0, Phase.IDLE, null, null, 0, 0, 0, 0, false);

    /** 第几次会话；每开始一次加一（结果回来时据此丢掉旧会话的）。 */
    public final int id;
    public final Phase phase;
    /**
     * 失败原因：FAILED / PROBLEM 时是结束的原因；WAITING / FOUND 时是上一次填码没成功的原因（P1、P2、P3、
     * 「这次没配上」），会话不结束；其余为 null。
     */
    public final AdbPairingFailure failure;
    /** 已找到的配对端口（FOUND，或码错后保留的那个）；随填码带回来。 */
    public final Integer port;
    /** 滑动窗口到期时刻（elapsed）；会话没开着时为 0。 */
    public final long until;
    /** 会话开始的时刻（elapsed）。 */
    public final long beganAt;
    /** 最近一次状态变化的时刻（elapsed）。 */
    public final long changedAt;
    /** 开机时刻（wall − elapsed），用来认出重启。 */
    public final long bootWall;
    /**
     * 上次找到弹框（或会话开始）以后锁过屏：锁屏时系统会关掉配对码弹框、配对端口不再监听（POC 第二段实测）。
     * 之后填码连不上就报 {@link AdbPairingFailure#SCREEN_LOCKED}，而不是笼统的 P3。重新找到弹框、或配对结果回来后清掉。
     */
    public final boolean locked;

    AdbPairingSession(int id, Phase phase, AdbPairingFailure failure, Integer port, long until, long beganAt,
            long changedAt, long bootWall) {
        this(id, phase, failure, port, until, beganAt, changedAt, bootWall, false);
    }

    AdbPairingSession(int id, Phase phase, AdbPairingFailure failure, Integer port, long until, long beganAt,
            long changedAt, long bootWall, boolean locked) {
        this.id = id;
        this.phase = phase;
        this.failure = failure;
        this.port = port;
        this.until = until;
        this.beganAt = beganAt;
        this.changedAt = changedAt;
        this.bootWall = bootWall;
        this.locked = locked;
    }

    /** 此刻的两种钟。 */
    public static final class Clock {
        public final long elapsed;
        public final long wall;

        public Clock(long elapsed, long wall) {
            this.elapsed = elapsed;
            this.wall = wall;
        }

        long boot() {
            return wall - elapsed;
        }
    }

    private AdbPairingSession with(Phase p, AdbPairingFailure f, Integer port, long until, Clock c) {
        return with(p, f, port, until, c, locked);
    }

    private AdbPairingSession with(Phase p, AdbPairingFailure f, Integer port, long until, Clock c, boolean lk) {
        return new AdbPairingSession(id, p, f, port, until, beganAt, c.elapsed, c.boot(), lk);
    }

    /** 滑动窗口还剩多久（毫秒）；没开着为 0。 */
    public long windowLeft(long elapsed) {
        return phase.open() ? Math.max(0, until - elapsed) : 0;
    }

    // —— 事件 ——

    /**
     * 用户点「开始配对」（第 3 步或重新配对页）。已经开着就只把窗口从现在重算，不重来（免得通知又从头弹）。
     * 没连 Wi‑Fi → P6；通知权限没给 / 频道被关 → P5a / P5b，都不开始（页面显示 V45 nowifi / V46）。
     * 通知不弹横幅（P5c）不挡：下拉通知栏照样能填。
     */
    public AdbPairingSession begin(Clock c, boolean wifi, AdbPairingNotifCheck.Result notif) {
        AdbPairingFailure n = AdbPairingFailure.ofNotif(notif);
        if (n != null && n.endsSession) return fail(c, n, true);
        if (!wifi) return fail(c, AdbPairingFailure.NO_WIFI, true);
        if (phase.open()) return with(phase, failure, port, c.elapsed + WINDOW_MS, c);
        return new AdbPairingSession(id + 1, Phase.WAITING, null, null, c.elapsed + WINDOW_MS, c.elapsed, c.elapsed, c.boot());
    }

    /** 点了通知、回到了配对页：窗口从现在重算。 */
    public AdbPairingSession touch(Clock c) {
        if (!phase.open()) return this;
        return with(phase, failure, port, c.elapsed + WINDOW_MS, c);
    }

    /** 后台找到了本机的配对服务。正在配对时不动（结果回来再说）。 */
    public AdbPairingSession found(Clock c, int foundPort) {
        if (phase != Phase.WAITING && phase != Phase.FOUND) return this;
        return with(Phase.FOUND, null, foundPort, until, c, false);
    }

    /**
     * 屏幕关了 / 锁屏了（{@code ACTION_SCREEN_OFF}，或配对结果回来时 keyguard 锁着）。锁屏时系统会关掉配对码弹框。
     * <ul>
     * <li>已找到弹框（FOUND）：弹框肯定没了 → 回到等填码，报 {@link AdbPairingFailure#SCREEN_LOCKED}（不结束会话，
     * 下一步是重新打开配对码弹框）；端口作废。</li>
     * <li>上一次填码没找到弹框 / 没配上（WAITING + P3 或「这次没配上」）：也改报锁屏，下一步一样。</li>
     * <li>别的（还没找到弹框、正在配对）：只记下来，填码后连不上时再按锁屏报。弹框可能根本还没打开，不当场提示。</li>
     * </ul>
     */
    public AdbPairingSession screenLocked(Clock c) {
        if (!phase.open()) return this;
        if (phase == Phase.FOUND) return with(Phase.WAITING, AdbPairingFailure.SCREEN_LOCKED, null, until, c, true);
        if (phase == Phase.WAITING && (failure == AdbPairingFailure.NO_WINDOW || failure == AdbPairingFailure.PAIR_FAILED)) {
            return with(Phase.WAITING, AdbPairingFailure.SCREEN_LOCKED, null, until, c, true);
        }
        if (locked) return this;
        return with(phase, failure, port, until, c, true);
    }

    /**
     * 收到一条填码。格式不对 → 原地提示（P1），会话不变；格式对 → 正在配对。
     * 没有开着的会话（例如镜投被杀后通知还留着、会话已到期）也照收：当场开一个新会话再配对。
     */
    public AdbPairingSession submitted(Clock c, boolean validFormat) {
        if (phase == Phase.PAIRING) return this;
        AdbPairingSession s = phase.open() ? this
                : new AdbPairingSession(id + 1, Phase.WAITING, null, null, 0, c.elapsed, c.elapsed, c.boot());
        long u = c.elapsed + WINDOW_MS;
        if (!validFormat) {
            Phase p = s.phase == Phase.FOUND || s.port != null ? Phase.FOUND : Phase.WAITING;
            return s.with(p, AdbPairingFailure.BAD_FORMAT, s.port, u, c);
        }
        return s.with(Phase.PAIRING, null, s.port, u, c);
    }

    /**
     * 配对的结果。成功 → 镜投助手准备中；码错 → 保留应答过的端口等重填（P2）；都连不上 → 接着找（P3）；
     * 别的 → 「这次没配上」，输入框保留。不是这次会话的、或已经不在配对中的，丢掉。
     */
    public AdbPairingSession pairResult(Clock c, int sessionId, AdbPairingCoordinator.Fallback.Kind kind, Integer atPort) {
        if (sessionId != id || phase != Phase.PAIRING) return this;
        AdbPairingFailure f = AdbPairingFailure.ofPairing(kind);
        if (f == null) return with(Phase.PREPARING, null, null, 0, c, false);
        if (f == AdbPairingFailure.WRONG_CODE) return with(Phase.FOUND, f, atPort, until, c, false);
        // 锁过屏后连不上：多半是弹框被锁屏关掉了，按锁屏报（下一步一样是重新打开弹框，但提示里说清别锁屏）
        if (locked) f = AdbPairingFailure.SCREEN_LOCKED;
        return with(Phase.WAITING, f, null, until, c, false);
    }

    /**
     * 进程重启后判断「中途被杀的那次配对其实成了」（集成检视 a4）：已配对标记是<b>这次会话</b>写的才算，
     * 重配时不能凭旧的已配对标记判成功。
     */
    public static boolean pairedDuring(AdbPairingSession saved, boolean paired, int pairedSessionId) {
        return saved.phase == Phase.PAIRING && paired && pairedSessionId == saved.id;
    }

    /** 配对被打断（镜投在配对中途被杀，回来时结果不知道）：已配上的按已配上算，否则回到等填码，不报错。 */
    public AdbPairingSession interrupted(Clock c, boolean pairedMeanwhile) {
        if (phase != Phase.PAIRING) return this;
        if (pairedMeanwhile) return with(Phase.PREPARING, null, null, 0, c);
        return with(port != null ? Phase.FOUND : Phase.WAITING, null, port, until, c);
    }

    /** 会话中断开了 Wi‑Fi（P6）：结束会话。 */
    public AdbPairingSession wifiLost(Clock c) {
        if (!phase.open() || phase == Phase.PAIRING) return this;
        return fail(c, AdbPairingFailure.NO_WIFI, false);
    }

    /**
     * 看一眼时限：窗口到点并且不在配对中 → 等太久（P4），结束会话；中间重启过的也算到点。
     * 配对中途到点不打断，结果回来再说。
     */
    public AdbPairingSession tick(Clock c) {
        if (!phase.open() || phase == Phase.PAIRING) return this;
        if (rebooted(c) || c.elapsed >= until) return fail(c, AdbPairingFailure.TIMEOUT, false);
        return this;
    }

    /** 通知上的「不配了」、解除配对、页面上的停止：回到没有会话。 */
    public AdbPairingSession cancel(Clock c) {
        if (phase == Phase.IDLE) return this;
        return new AdbPairingSession(id, Phase.IDLE, null, null, 0, beganAt, c.elapsed, c.boot());
    }

    /** 配对后镜投助手就绪（交接后 2.5 秒没断开，引擎报的）。 */
    public AdbPairingSession helperReady(Clock c) {
        if (phase != Phase.PREPARING && phase != Phase.PROBLEM) return this;
        return with(Phase.DONE, null, null, 0, c);
    }

    /** 配对后镜投助手这一轮没起来（P9），或连接时发现配对失效（P7）等。 */
    public AdbPairingSession helperFailed(Clock c, AdbPairingFailure why) {
        if (phase != Phase.PREPARING) return this;
        return with(Phase.PROBLEM, why != null ? why : AdbPairingFailure.HELPER_FAILED, null, 0, c);
    }

    /** 用户又点了一次「准备」/ 引擎自动重来：从 PROBLEM 回到准备中。 */
    public AdbPairingSession helperRetrying(Clock c) {
        if (phase != Phase.PROBLEM) return this;
        return with(Phase.PREPARING, null, null, 0, c);
    }

    private AdbPairingSession fail(Clock c, AdbPairingFailure f, boolean newSession) {
        return new AdbPairingSession(newSession ? id + 1 : id, Phase.FAILED, f, null, 0,
                newSession ? c.elapsed : beganAt, c.elapsed, c.boot());
    }

    /** 上次记录之后重启过（开机时刻变了，或 elapsed 倒退）。 */
    public boolean rebooted(Clock c) {
        if (changedAt == 0 && bootWall == 0) return false;
        return c.elapsed < changedAt || Math.abs(c.boot() - bootWall) > BOOT_SLACK_MS;
    }

    // —— 持久化（SharedPreferences 里的一组键值；镜投被杀后回来能接着显示） ——

    public Map<String, String> toMap() {
        Map<String, String> m = new HashMap<>();
        m.put("id", Integer.toString(id));
        m.put("phase", phase.name());
        m.put("failure", failure == null ? "" : failure.name());
        m.put("port", port == null ? "" : Integer.toString(port));
        m.put("until", Long.toString(until));
        m.put("began", Long.toString(beganAt));
        m.put("changed", Long.toString(changedAt));
        m.put("boot", Long.toString(bootWall));
        m.put("locked", locked ? "1" : "");
        return m;
    }

    /** 读不出（没存过、版本不对、被改坏）返回 {@link #NONE}。 */
    public static AdbPairingSession fromMap(Map<String, String> m) {
        if (m == null || m.get("phase") == null) return NONE;
        try {
            Phase p = Phase.valueOf(m.get("phase"));
            String pt = m.get("port");
            Integer port = pt == null || pt.isEmpty() ? null : Integer.valueOf(pt);
            return new AdbPairingSession(Integer.parseInt(m.get("id")), p, AdbPairingFailure.parse(m.get("failure")), port,
                    Long.parseLong(m.get("until")), Long.parseLong(m.get("began")), Long.parseLong(m.get("changed")),
                    Long.parseLong(m.get("boot")), "1".equals(m.get("locked")));
        } catch (RuntimeException e) {
            return NONE;
        }
    }

    /**
     * 进程重新起来时读回的会话该怎么接着：配对中途被杀 → {@link #interrupted}；重启过或到点 → 等太久；
     * 已有结果的放了超过一个窗口（或重启过）→ 没有会话；其余照旧（通知由协调者按这份重新放好，不再响）。
     */
    public AdbPairingSession restore(Clock c, boolean pairedMeanwhile) {
        if (phase.open() && rebooted(c)) {
            if (phase == Phase.PAIRING && pairedMeanwhile) return with(Phase.PREPARING, null, null, 0, c);
            return fail(c, AdbPairingFailure.TIMEOUT, false);
        }
        // 已经有结果的（成功、没准备好、失败）：重启过或放了超过一个窗口，就当没有会话（下次进第 3 步是 V41）
        if (!phase.open() && phase != Phase.IDLE && (rebooted(c) || c.elapsed - changedAt >= WINDOW_MS)) {
            return new AdbPairingSession(id, Phase.IDLE, null, null, 0, beganAt, c.elapsed, c.boot());
        }
        AdbPairingSession s = phase == Phase.PAIRING ? interrupted(c, pairedMeanwhile) : this;
        return s.tick(c);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AdbPairingSession)) return false;
        AdbPairingSession s = (AdbPairingSession) o;
        return id == s.id && until == s.until && beganAt == s.beganAt && changedAt == s.changedAt && bootWall == s.bootWall
                && locked == s.locked && phase == s.phase && failure == s.failure && Objects.equals(port, s.port);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, phase, failure, port, until, beganAt, changedAt, bootWall, locked);
    }

    /** 日志用（不含配对码）。 */
    @Override
    public String toString() {
        return "会话#" + id + " " + phase + (failure != null ? "（" + failure.code + " " + failure + "）" : "")
                + (port != null ? " 端口 " + port : "") + (locked ? " 锁过屏" : "");
    }
}
