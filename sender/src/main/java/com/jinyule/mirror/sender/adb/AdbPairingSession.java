package com.jinyule.mirror.sender.adb;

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
        /** 没有会话（从没开始过，或用户点了「不配了」、解除配对）。页面 V41 / V62。 */
        IDLE,
        /** 只有二维码模式：已连电视、发了显示请求，等电视回「已显示」（DESIGN-qr-pairing §5.1）。V63，没有通知。 */
        TV_PENDING,
        /** 会话中，还没找到配对码弹框（填码通知已静静放好）。V42 / N1。二维码模式：电视已显示，等扫码（V64 / N11）。 */
        WAITING,
        /** 找到了本机的配对服务，等填码。V43 / N2。 */
        FOUND,
        /** 收到配对码，正在配对。V44 / N6。二维码模式：找到了自己的服务，正在用密码配对（V65 / N6）。 */
        PAIRING,
        /** 配对好了，镜投助手正在准备。V48 / N7。 */
        PREPARING,
        /** 镜投助手就绪。N8（8 秒后撤）；页面进 V10。 */
        DONE,
        /** 配对好了，但镜投助手没起来（或要回镜投处理）。N9；页面 V49。 */
        PROBLEM,
        /** 会话因失败结束（{@link #failure}：P4 等太久、P6 断了 Wi‑Fi、P5 通知不能用…）。V45 / V46。 */
        FAILED;

        /** 会话还开着（通知里的输入框在，滑动窗口在走；二维码模式下电视上的码还在）。 */
        public boolean open() {
            return this == TV_PENDING || this == WAITING || this == FOUND || this == PAIRING;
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

    /** 二维码模式：等电视回「已显示」最多这么久（连 3 秒 + 回包 5 秒，DESIGN-qr-pairing §3.2 V63）。 */
    public static final long QR_TV_PENDING_MS = 8_500L;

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
    /**
     * 二维码模式的字段（DESIGN-qr-pairing §5.1）；配对码模式为 null。<b>不含密码</b>：密码只在协调者内存里的
     * {@code char[]}，用完清零。
     */
    public final Qr qr;

    AdbPairingSession(int id, Phase phase, AdbPairingFailure failure, Integer port, long until, long beganAt,
            long changedAt, long bootWall) {
        this(id, phase, failure, port, until, beganAt, changedAt, bootWall, false);
    }

    AdbPairingSession(int id, Phase phase, AdbPairingFailure failure, Integer port, long until, long beganAt,
            long changedAt, long bootWall, boolean locked) {
        this(id, phase, failure, port, until, beganAt, changedAt, bootWall, locked, null);
    }

    AdbPairingSession(int id, Phase phase, AdbPairingFailure failure, Integer port, long until, long beganAt,
            long changedAt, long bootWall, boolean locked, Qr qr) {
        this.qr = qr;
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
        return new AdbPairingSession(id, p, f, port, until, beganAt, c.elapsed, c.boot(), lk, qr);
    }

    private AdbPairingSession withQr(Phase p, AdbPairingFailure f, long until, Clock c, boolean lk, Qr q) {
        return new AdbPairingSession(id, p, f, null, until, beganAt, c.elapsed, c.boot(), lk, q);
    }

    /** 这是二维码模式的会话（包括已结束的）。 */
    public boolean isQr() {
        return qr != null;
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
        if (phase.open() && qr == null) return with(phase, failure, port, c.elapsed + WINDOW_MS, c);
        return new AdbPairingSession(id + 1, Phase.WAITING, null, null, c.elapsed + WINDOW_MS, c.elapsed, c.elapsed, c.boot());
    }

    /** 点了通知、回到了配对页：窗口从现在重算。二维码模式的时限不滑动（DESIGN-qr-pairing §5.1），不动。 */
    public AdbPairingSession touch(Clock c) {
        if (!phase.open() || qr != null) return this;
        return with(phase, failure, port, c.elapsed + WINDOW_MS, c);
    }

    /** 后台找到了本机的配对服务。正在配对时不动（结果回来再说）。 */
    public AdbPairingSession found(Clock c, int foundPort) {
        if (qr != null || (phase != Phase.WAITING && phase != Phase.FOUND)) return this;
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
        // 二维码模式：扫码页被系统关掉，会话不结束（码还在电视上、还在显示期内），只记下来（N11 locked、V64 locked）
        if (qr != null) return locked ? this : with(phase, failure, port, until, c, true);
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
        if (qr != null && phase.open()) return this; // 二维码会话中不收填码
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
        if (qr != null) return qrPairResult(c, sessionId, AdbPairingFailure.ofQrPairing(kind));
        AdbPairingFailure f = AdbPairingFailure.ofPairing(kind);
        if (f == null) return with(Phase.PREPARING, null, null, 0, c, false);
        if (f == AdbPairingFailure.WRONG_CODE) return with(Phase.FOUND, f, atPort, until, c, false);
        // 锁过屏后连不上：多半是弹框被锁屏关掉了，按锁屏报（下一步一样是重新打开弹框，但提示里说清别锁屏）
        if (locked) f = AdbPairingFailure.SCREEN_LOCKED;
        return with(Phase.WAITING, f, null, until, c, false);
    }

    /**
     * 二维码模式的配对结果（§5.2 PAIRING 行）：一次配对定输赢，没配上就结束会话（码已作废，「再显示一次」换新码）。
     * {@code failure} 为 null 表示配好了；是抢先还是普通失败由协调者按每一下握手的迹象判（{@link AdbQrPairEvidence}，复检 M6）。
     */
    public AdbPairingSession qrPairResult(Clock c, int sessionId, AdbPairingFailure failure) {
        if (qr == null || sessionId != id || phase != Phase.PAIRING) return this;
        if (failure == null) return withQr(Phase.PREPARING, null, 0, c, false, qr);
        return fail(c, failure, false);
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
        if (qr != null && phase == Phase.TV_PENDING) {
            // 连电视 + 等回包超时（链接自己也会报；这里兜底）
            if (rebooted(c) || c.elapsed >= until) return fail(c, AdbPairingFailure.QR_TV_UNREACHABLE, false);
            return this;
        }
        if (rebooted(c) || c.elapsed >= until) return fail(c, AdbPairingFailure.TIMEOUT, false);
        return this;
    }

    /** 通知上的「不配了」、解除配对、页面上的停止：回到没有会话。 */
    public AdbPairingSession cancel(Clock c) {
        if (phase == Phase.IDLE) return this;
        // 二维码模式保留 qr（不含密码）：快照的 pairMode 保持上一次会话的模式
        return new AdbPairingSession(id, Phase.IDLE, null, null, 0, beganAt, c.elapsed, c.boot(), false, qr);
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
        return fail(c, f, newSession, qr);
    }

    private AdbPairingSession fail(Clock c, AdbPairingFailure f, boolean newSession, Qr q) {
        return new AdbPairingSession(newSession ? id + 1 : id, Phase.FAILED, f, null, 0,
                newSession ? c.elapsed : beganAt, c.elapsed, c.boot(), false, q);
    }

    /** 上次记录之后重启过（开机时刻变了，或 elapsed 倒退）。 */
    public boolean rebooted(Clock c) {
        if (changedAt == 0 && bootWall == 0) return false;
        return c.elapsed < changedAt || Math.abs(c.boot() - bootWall) > BOOT_SLACK_MS;
    }

    // —— 二维码模式（DESIGN-qr-pairing §5.1、§5.2） ——

    /**
     * 点「在电视上显示二维码」/「再显示一次」：新会话进 TV_PENDING（等电视回「已显示」最多 {@link #QR_TV_PENDING_MS}）。
     * 没连 Wi‑Fi → P6；通知权限没给 / 频道被关 → P5a / P5b，都不开始（二维码版也要通知，第 ② 层）。
     * 调用方先结束已开着的会话（旧码撤掉）。
     */
    public AdbPairingSession beginQr(Clock c, boolean wifi, AdbPairingNotifCheck.Result notif, Qr q) {
        AdbPairingFailure n = AdbPairingFailure.ofNotif(notif);
        if (n != null && n.endsSession) return fail(c, n, true, q);
        if (!wifi) return fail(c, AdbPairingFailure.NO_WIFI, true, q);
        return new AdbPairingSession(id + 1, Phase.TV_PENDING, null, null, c.elapsed + QR_TV_PENDING_MS, c.elapsed, c.elapsed,
                c.boot(), false, q);
    }

    /** 电视回了「已显示」：等扫码；到点时刻 = 现在 + 电视钳过的显示期（不滑动）。 */
    public AdbPairingSession qrShown(Clock c, long ttlMs) {
        if (qr == null || phase != Phase.TV_PENDING) return this;
        long deadline = c.elapsed + ttlMs;
        return withQr(Phase.WAITING, null, deadline, c, locked, qr.deadline(deadline));
    }

    /** 电视回了 refused：忙 / 旧版本（§5.2）。 */
    public AdbPairingSession qrRefused(Clock c, String why) {
        if (qr == null || phase != Phase.TV_PENDING) return this;
        return fail(c, AdbPairingFailure.ofQrRefused(why), false);
    }

    /**
     * 电视撤了码（hidden）。等显示时撤的按忙；等扫码时：到点（ttl）按超时，其余（user / left / busy / error …）按
     * 「电视上的二维码被关掉」。正在配对时不打断（配对在手机本机做），结果回来再说。
     */
    public AdbPairingSession qrHidden(Clock c, String why) {
        if (qr == null) return this;
        if (phase == Phase.TV_PENDING) return fail(c, AdbPairingFailure.QR_TV_BUSY, false);
        if (phase != Phase.WAITING) return this;
        if (com.jinyule.mirror.proto.Protocol.PAIR_QR_WHY_TTL.equals(why)) return fail(c, AdbPairingFailure.TIMEOUT, false);
        return fail(c, AdbPairingFailure.QR_TV_CLOSED, false);
    }

    /**
     * 到电视的连接出了问题（连不上、老电视、连接断了）。等扫码时连接断了：协调者先用同一个 sid 重连电视接着管，
     * 重连也没接上才走到这里，按「连接断了」（{@link AdbPairingFailure#QR_TV_LOST}，第 29 轮 N1；以前按
     * 「电视上的二维码被关掉」，冤枉用户按了返回）。
     */
    public AdbPairingSession qrLinkFailed(Clock c, QrDisplay.Failure f) {
        if (qr == null) return this;
        if (phase == Phase.TV_PENDING) {
            return fail(c, f == QrDisplay.Failure.UNSUPPORTED ? AdbPairingFailure.QR_TV_UNSUPPORTED
                    : AdbPairingFailure.QR_TV_UNREACHABLE, false);
        }
        if (phase == Phase.WAITING) return fail(c, AdbPairingFailure.QR_TV_LOST, false);
        return this;
    }

    /** 点了 N11「我已扫码」：记一次（{@code qrKicks}），清掉上一次「没找到」。 */
    public AdbPairingSession qrKicked(Clock c) {
        if (qr == null || phase != Phase.WAITING) return this;
        return withQr(Phase.WAITING, null, until, c, locked, qr.kicked());
    }

    /** 「我已扫码」后 5 秒内没找到自己的服务：N11 换 retry，会话不结束。 */
    public AdbPairingSession qrKickMissed(Clock c) {
        if (qr == null || phase != Phase.WAITING) return this;
        return withQr(Phase.WAITING, AdbPairingFailure.QR_NOT_FOUND, until, c, locked, qr);
    }

    /** 找到了自己的服务（名字对得上、本机地址）：开始用密码配对。 */
    public AdbPairingSession qrFound(Clock c, int foundPort) {
        if (qr == null || phase != Phase.WAITING) return this;
        // 复检 M5：过了显示截止才找到的不配（旧密码不再用），按超时作废
        if (rebooted(c) || c.elapsed >= qr.deadline) return fail(c, AdbPairingFailure.TIMEOUT, false);
        return new AdbPairingSession(id, Phase.PAIRING, null, foundPort, until, beganAt, c.elapsed, c.boot(), locked, qr);
    }

    /**
     * 二维码过了显示截止（复检 M5）：等扫码时、或者配对中但截止前开始的那一下握手已经收尾完 / 截止后没再开始，
     * 按超时作废。没过截止的不动。
     */
    public AdbPairingSession qrExpired(Clock c) {
        if (qr == null || !phase.open()) return this;
        // 已显示之前没有扫码截止时间；连电视超时另由 tick 判断。
        if (phase == Phase.TV_PENDING) return this;
        if (!rebooted(c) && c.elapsed < qr.deadline) return this;
        return fail(c, AdbPairingFailure.TIMEOUT, false);
    }

    /** 醒着时看到了陌生的二维码配对服务（§8.3）：V64 foreign，不配它。 */
    public AdbPairingSession qrForeign(Clock c) {
        if (qr == null || !phase.open() || qr.foreign) return this;
        return new AdbPairingSession(id, phase, failure, port, until, beganAt, c.elapsed, c.boot(), locked, qr.foreign());
    }

    /** 画中画进成没有（只记录，不改流程）。 */
    public AdbPairingSession qrPip(Clock c, boolean inPip) {
        if (qr == null || !phase.open() || qr.pip == inPip) return this;
        return new AdbPairingSession(id, phase, failure, port, until, beganAt, c.elapsed, c.boot(), locked, qr.pip(inPip));
    }

    /** 二维码模式的到点时刻（elapsed）；不在等扫码 / 配对中为 0。 */
    public long qrDeadline() {
        return qr == null ? 0 : qr.deadline;
    }

    /**
     * 二维码模式的会话字段（§5.1 表，全部落盘；<b>没有密码</b>）。不可变。
     */
    public static final class Qr {
        /** 本次显示的会话号（PAIR_QR 的 sid）。 */
        public final String sid;
        /** 本次服务名（找服务时比对用，不是秘密）。 */
        public final String service;
        /** 显示期到点（elapsed）= 收到 shown 的时刻 + 电视回的 ttlMs；还没 shown 为 0。 */
        public final long deadline;
        public final String host;
        public final int port;
        public final String tvName;
        public final String tvId;
        /** 本机 id（hide 要带）。 */
        public final String phoneId;
        public final int kicks;
        public final boolean pip;
        public final boolean foreign;

        public Qr(String sid, String service, long deadline, String host, int port, String tvName, String tvId, String phoneId,
                int kicks, boolean pip, boolean foreign) {
            this.sid = nz(sid);
            this.service = nz(service);
            this.deadline = deadline;
            this.host = nz(host);
            this.port = port;
            this.tvName = nz(tvName);
            this.tvId = nz(tvId);
            this.phoneId = nz(phoneId);
            this.kicks = kicks;
            this.pip = pip;
            this.foreign = foreign;
        }

        public static Qr start(String sid, String service, String host, int port, String tvName, String tvId, String phoneId) {
            return new Qr(sid, service, 0, host, port, tvName, tvId, phoneId, 0, false, false);
        }

        Qr deadline(long d) {
            return new Qr(sid, service, d, host, port, tvName, tvId, phoneId, kicks, pip, foreign);
        }

        Qr kicked() {
            return new Qr(sid, service, deadline, host, port, tvName, tvId, phoneId, kicks + 1, pip, foreign);
        }

        Qr foreign() {
            return new Qr(sid, service, deadline, host, port, tvName, tvId, phoneId, kicks, pip, true);
        }

        Qr pip(boolean v) {
            return new Qr(sid, service, deadline, host, port, tvName, tvId, phoneId, kicks, v, foreign);
        }

        private static String nz(String s) {
            return s == null ? "" : s;
        }

        void put(Map<String, String> m) {
            m.put("qr_sid", sid);
            m.put("qr_service", service);
            m.put("qr_deadline", Long.toString(deadline));
            m.put("qr_host", host);
            m.put("qr_port", Integer.toString(port));
            m.put("qr_tv", tvName);
            m.put("qr_tv_id", tvId);
            m.put("qr_phone_id", phoneId);
            m.put("qr_kicks", Integer.toString(kicks));
            m.put("qr_pip", pip ? "1" : "");
            m.put("qr_foreign", foreign ? "1" : "");
        }

        /** 没存过二维码字段为 null（配对码模式）。读坏了抛 RuntimeException（整个会话按读不出处理）。 */
        static Qr from(Map<String, String> m) {
            String sid = m.get("qr_sid");
            if (sid == null) return null;
            return new Qr(sid, m.get("qr_service"), Long.parseLong(m.get("qr_deadline")), m.get("qr_host"),
                    Integer.parseInt(m.get("qr_port")), m.get("qr_tv"), m.get("qr_tv_id"), m.get("qr_phone_id"),
                    Integer.parseInt(m.get("qr_kicks")), "1".equals(m.get("qr_pip")), "1".equals(m.get("qr_foreign")));
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Qr)) return false;
            Qr q = (Qr) o;
            return deadline == q.deadline && port == q.port && kicks == q.kicks && pip == q.pip && foreign == q.foreign
                    && sid.equals(q.sid) && service.equals(q.service) && host.equals(q.host) && tvName.equals(q.tvName)
                    && tvId.equals(q.tvId) && phoneId.equals(q.phoneId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(sid, service, deadline, host, port, tvName, tvId, phoneId, kicks, pip, foreign);
        }

        /** 日志用（不含密码；服务名和 sid 都不是秘密）。 */
        @Override
        public String toString() {
            return "二维码（sid " + sid + "，服务 " + service + "，电视 " + tvName + (kicks > 0 ? "，点过 " + kicks + " 次" : "")
                    + (pip ? "，小窗" : "") + (foreign ? "，见过陌生服务" : "") + "）";
        }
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
        if (qr != null) qr.put(m);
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
                    Long.parseLong(m.get("boot")), "1".equals(m.get("locked")), Qr.from(m));
        } catch (RuntimeException e) {
            return NONE;
        }
    }

    /**
     * 进程重新起来时读回的会话该怎么接着：配对中途被杀 → {@link #interrupted}；重启过或到点 → 等太久；
     * 已有结果的放了超过一个窗口（或重启过）→ 没有会话；其余照旧（通知由协调者按这份重新放好，不再响）。
     */
    public AdbPairingSession restore(Clock c, boolean pairedMeanwhile) {
        if (qr != null && phase.open()) {
            // 二维码模式（§5.2 restore 行）：密码已经没了，接不下去；中途被杀但这次会话已配上的按配上算
            if (phase == Phase.PAIRING && pairedMeanwhile && !rebooted(c)) return withQr(Phase.PREPARING, null, 0, c, false, qr);
            return fail(c, AdbPairingFailure.QR_FAILED, false);
        }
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
                && locked == s.locked && phase == s.phase && failure == s.failure && Objects.equals(port, s.port)
                && Objects.equals(qr, s.qr);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, phase, failure, port, until, beganAt, changedAt, bootWall, locked, qr);
    }

    /** 日志用（不含配对码）。 */
    @Override
    public String toString() {
        return "会话#" + id + " " + phase + (failure != null ? "（" + failure.code + " " + failure + "）" : "")
                + (port != null ? " 端口 " + port : "") + (locked ? " 锁过屏" : "") + (qr != null ? " " + qr : "");
    }
}
