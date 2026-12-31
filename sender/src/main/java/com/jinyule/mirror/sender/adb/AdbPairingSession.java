package com.jinyule.mirror.sender.adb;

import static com.jinyule.mirror.sender.adb.AdbPairingFailure.*;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** 配对会话的不可变状态（IMPL-SPEC §12.10.4、DESIGN-qr-pairing §5）。
 * elapsed 用于计时，wall − elapsed 用于识别重启。每次变化由协调者同步持久化。
 */
public final class AdbPairingSession {
    public enum Phase {
        IDLE, TV_PENDING, WAITING, FOUND, PAIRING, PREPARING, DONE, PROBLEM, FAILED;

        public boolean open() { return this == TV_PENDING || this == WAITING || this == FOUND || this == PAIRING; }
        public boolean paired() { return this == PREPARING || this == DONE || this == PROBLEM; }
    }

    /** 10 分钟滑动窗口：每次开始、点通知 / 回到配对页、填码都从当下重新算。 */
    public static final long WINDOW_MS = 10 * 60_000L;
    /** 开机时刻前后差这么多以内算同一次开机（墙上时钟会被网络校时拨动）。 */
    static final long BOOT_SLACK_MS = 60_000L;

    /** 二维码模式：等电视回「已显示」最多这么久（连 3 秒 + 回包 5 秒，DESIGN-qr-pairing §3.2 V63）。 */
    public static final long QR_TV_PENDING_MS = 8_500L;

    public static final AdbPairingSession NONE = new AdbPairingSession(0, Phase.IDLE, null, null, 0, 0, 0, 0, false);

    public final int id;
    public final Phase phase;
    /** FAILED / PROBLEM 时为结束原因，WAITING / FOUND 时为上一次填码错误。 */
    public final AdbPairingFailure failure;
    /** 已找到的配对端口（FOUND，或码错后保留的那个）；随填码带回来。 */
    public final Integer port;
    /** elapsed 截止时间，关闭后为 0。CODE 滑动，QR 只在 shown 时改为显示期限。 */
    public final long until;
    public final long beganAt, changedAt, bootWall;
    /** 锁屏会关掉弹框。重新找到弹框或收到配对结果时清除。 */
    public final boolean locked;
    /** CODE 为 null。二维码密码只由协调者持有，绝不落盘。 */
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

    public static final class Clock {
        public final long elapsed;
        public final long wall;

        public Clock(long elapsed, long wall) {
            this.elapsed = elapsed;
            this.wall = wall;
        }

        long boot() { return wall - elapsed; }
    }

    private AdbPairingSession with(Phase p, AdbPairingFailure f, Integer port, long until, Clock c) {
        return with(p, f, port, until, c, locked);
    }

    private AdbPairingSession with(Phase p, AdbPairingFailure f, Integer port, long until, Clock c, boolean lk) {
        return new AdbPairingSession(id, p, f, port, until, beganAt, c.elapsed, c.boot(), lk, qr);
    }

    private boolean waitingForScan() { return qr != null && phase == Phase.WAITING; }

    private AdbPairingSession waitForScan(Clock c, long until, Qr q) {
        return new AdbPairingSession(id, Phase.WAITING, null, null, until, beganAt, c.elapsed, c.boot(), locked, q);
    }

    public boolean isQr() { return qr != null; }
    public long windowLeft(long elapsed) { return phase.open() ? Math.max(0, until - elapsed) : 0; }

    // —— 事件 ——

    // 权限与通知总开关优先于 Wi-Fi，频道优先级低不阻断。
    private static AdbPairingFailure startFailure(boolean wifi, AdbPairingNotifCheck.Result notif) {
        AdbPairingFailure n = AdbPairingFailure.ofNotif(notif);
        if (n != null && n.endsSession) return n;
        return wifi ? null : NO_WIFI;
    }

    public AdbPairingSession begin(Clock c, boolean wifi, AdbPairingNotifCheck.Result notif) {
        AdbPairingFailure cause = startFailure(wifi, notif);
        if (cause != null) return fail(c, cause, true);
        if (phase.open() && qr == null) return touch(c);
        return new AdbPairingSession(id + 1, Phase.WAITING, null, null, c.elapsed + WINDOW_MS, c.elapsed, c.elapsed, c.boot());
    }

    public AdbPairingSession touch(Clock c) {
        if (!phase.open() || qr != null) return this;
        return with(phase, failure, port, c.elapsed + WINDOW_MS, c);
    }

    public AdbPairingSession found(Clock c, int foundPort) {
        if (qr != null || (phase != Phase.WAITING && phase != Phase.FOUND)) return this;
        return with(Phase.FOUND, null, foundPort, until, c, false);
    }

    /** CODE 已找到弹框或连不上时立即提示重新打开，其余只记锁屏。QR 保留固定显示期。 */
    public AdbPairingSession screenLocked(Clock c) {
        if (!phase.open()) return this;
        if (qr == null && (phase == Phase.FOUND
                || phase == Phase.WAITING && (failure == NO_WINDOW || failure == PAIR_FAILED))) {
            return with(Phase.WAITING, SCREEN_LOCKED, null, until, c, true);
        }
        return locked ? this : with(phase, failure, port, until, c, true);
    }

    /** 旧通知迟到也可新开会话。格式错只提示重填，保留端口。 */
    public AdbPairingSession submitted(Clock c, boolean validFormat) {
        if (phase == Phase.PAIRING) return this;
        if (qr != null && phase.open()) return this; // 二维码会话中不收填码
        AdbPairingSession s = phase.open() ? this
                : new AdbPairingSession(id + 1, Phase.WAITING, null, null, 0, c.elapsed, c.elapsed, c.boot());
        long u = c.elapsed + WINDOW_MS;
        if (!validFormat) {
            Phase p = s.phase == Phase.FOUND || s.port != null ? Phase.FOUND : Phase.WAITING;
            return s.with(p, BAD_FORMAT, s.port, u, c);
        }
        return s.with(Phase.PAIRING, null, s.port, u, c);
    }

    /** 码错保留应答端口；连不上时优先提示锁屏。过期会话不接收结果。 */
    public AdbPairingSession pairResult(Clock c, int sessionId, AdbPairingCoordinator.Fallback.Kind kind, Integer atPort) {
        if (sessionId != id || phase != Phase.PAIRING) return this;
        if (qr != null) return qrPairResult(c, sessionId, AdbPairingFailure.ofQrPairing(kind));
        AdbPairingFailure f = AdbPairingFailure.ofPairing(kind);
        if (f == null) return with(Phase.PREPARING, null, null, 0, c, false);
        if (f == WRONG_CODE) return with(Phase.FOUND, f, atPort, until, c, false);
        // 锁过屏后连不上：多半是弹框被锁屏关掉了，按锁屏报（下一步一样是重新打开弹框，但提示里说清别锁屏）
        if (locked) f = SCREEN_LOCKED;
        return with(Phase.WAITING, f, null, until, c, false);
    }

    /** QR 一次定输赢，由协调者综合握手迹象区分普通失败和可能被抢先。 */
    public AdbPairingSession qrPairResult(Clock c, int sessionId, AdbPairingFailure failure) {
        if (qr == null || sessionId != id || phase != Phase.PAIRING) return this;
        if (failure == null) return with(Phase.PREPARING, null, null, 0, c, false);
        return fail(c, failure, false);
    }

    /** 重配时旧的已配对标记不算，必须由本次会话写入。 */
    public static boolean pairedDuring(AdbPairingSession saved, boolean paired, int pairedSessionId) {
        return saved.phase == Phase.PAIRING && paired && pairedSessionId == saved.id;
    }

    public AdbPairingSession interrupted(Clock c, boolean pairedMeanwhile) {
        if (phase != Phase.PAIRING) return this;
        if (pairedMeanwhile) return with(Phase.PREPARING, null, null, 0, c);
        return with(port != null ? Phase.FOUND : Phase.WAITING, null, port, until, c);
    }

    public AdbPairingSession wifiLost(Clock c) {
        if (!phase.open() || phase == Phase.PAIRING) return this;
        return fail(c, NO_WIFI, false);
    }

    /** 配对中不打断。TV_PENDING 未显示，超时应报电视不可达。 */
    public AdbPairingSession tick(Clock c) {
        if (!phase.open() || phase == Phase.PAIRING) return this;
        if (!rebooted(c) && c.elapsed < until) return this;
        return fail(c, qr != null && phase == Phase.TV_PENDING ? QR_TV_UNREACHABLE : TIMEOUT, false);
    }

    public AdbPairingSession cancel(Clock c) {
        if (phase == Phase.IDLE) return this;
        // 二维码模式保留 qr（不含密码）：快照的 pairMode 保持上一次会话的模式
        return with(Phase.IDLE, null, null, 0, c, false);
    }

    public AdbPairingSession helperReady(Clock c) {
        if (phase != Phase.PREPARING && phase != Phase.PROBLEM) return this;
        return with(Phase.DONE, null, null, 0, c);
    }

    public AdbPairingSession helperFailed(Clock c, AdbPairingFailure why) {
        if (phase != Phase.PREPARING) return this;
        return with(Phase.PROBLEM, why != null ? why : HELPER_FAILED, null, 0, c);
    }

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

    /** 调用方先撤旧码。进 TV_PENDING 后仅等电视确认显示。 */
    public AdbPairingSession beginQr(Clock c, boolean wifi, AdbPairingNotifCheck.Result notif, Qr q) {
        AdbPairingFailure cause = startFailure(wifi, notif);
        if (cause != null) return fail(c, cause, true, q);
        return new AdbPairingSession(id + 1, Phase.TV_PENDING, null, null, c.elapsed + QR_TV_PENDING_MS, c.elapsed, c.elapsed,
                c.boot(), false, q);
    }

    public AdbPairingSession qrShown(Clock c, long ttlMs) {
        if (qr == null || phase != Phase.TV_PENDING) return this;
        long deadline = c.elapsed + ttlMs;
        return waitForScan(c, deadline, qr.deadline(deadline));
    }

    public AdbPairingSession qrRefused(Clock c, String why) {
        if (qr == null || phase != Phase.TV_PENDING) return this;
        return fail(c, AdbPairingFailure.ofQrRefused(why), false);
    }

    /** 电视明确撤码。正在本机配对时不打断。 */
    public AdbPairingSession qrHidden(Clock c, String why) {
        if (qr == null) return this;
        if (phase == Phase.TV_PENDING) return fail(c, QR_TV_BUSY, false);
        if (phase != Phase.WAITING) return this;
        if (com.jinyule.mirror.proto.Protocol.PAIR_QR_WHY_TTL.equals(why)) return fail(c, TIMEOUT, false);
        return fail(c, QR_TV_CLOSED, false);
    }

    /** 等扫码时优先同 sid 重连，重连也失败才报 QR_TV_LOST。 */
    public AdbPairingSession qrLinkFailed(Clock c, QrDisplay.Failure f) {
        if (qr == null) return this;
        if (phase == Phase.TV_PENDING) {
            return fail(c, f == QrDisplay.Failure.UNSUPPORTED ? QR_TV_UNSUPPORTED
                    : QR_TV_UNREACHABLE, false);
        }
        if (phase == Phase.WAITING) return fail(c, QR_TV_LOST, false);
        return this;
    }

    public AdbPairingSession qrKicked(Clock c) {
        if (!waitingForScan()) return this;
        return waitForScan(c, until, qr.kicked());
    }

    public AdbPairingSession qrKickMissed(Clock c) {
        if (!waitingForScan()) return this;
        return with(Phase.WAITING, QR_NOT_FOUND, null, until, c);
    }

    public AdbPairingSession qrFound(Clock c, int foundPort) {
        if (!waitingForScan()) return this;
        // 复检 M5：过了显示截止才找到的不配（旧密码不再用），按超时作废
        if (rebooted(c) || c.elapsed >= qr.deadline) return fail(c, TIMEOUT, false);
        return with(Phase.PAIRING, null, foundPort, until, c);
    }

    /** 已显示且过期，未获得握手收尾资格时调用。 */
    public AdbPairingSession qrExpired(Clock c) {
        if (qr == null || !phase.open() || phase == Phase.TV_PENDING) return this;
        if (!rebooted(c) && c.elapsed < qr.deadline) return this;
        return fail(c, TIMEOUT, false);
    }

    /** 仅标记陌生服务，不配它。 */
    public AdbPairingSession qrForeign(Clock c) {
        if (qr == null || !phase.open() || qr.foreign) return this;
        return new AdbPairingSession(id, phase, failure, port, until, beganAt, c.elapsed, c.boot(), locked, qr.foreign());
    }

    public AdbPairingSession qrPip(Clock c, boolean inPip) {
        if (qr == null || !phase.open() || qr.pip == inPip) return this;
        return new AdbPairingSession(id, phase, failure, port, until, beganAt, c.elapsed, c.boot(), locked, qr.pip(inPip));
    }

    public long qrDeadline() { return qr == null ? 0 : qr.deadline; }

    public static final class Qr {
        public final String sid;
        public final String service;
        /** 显示期到点（elapsed）= 收到 shown 的时刻 + 电视回的 ttlMs；还没 shown 为 0。 */
        public final long deadline;
        public final String host;
        public final int port;
        public final String tvName, tvId;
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

        private static String nz(String s) { return s == null ? "" : s; }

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

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Qr q)) return false;
            return deadline == q.deadline && port == q.port && kicks == q.kicks && pip == q.pip && foreign == q.foreign
                    && sid.equals(q.sid) && service.equals(q.service) && host.equals(q.host) && tvName.equals(q.tvName)
                    && tvId.equals(q.tvId) && phoneId.equals(q.phoneId);
        }

        @Override public int hashCode() {
            return Objects.hash(sid, service, deadline, host, port, tvName, tvId, phoneId, kicks, pip, foreign);
        }

        @Override public String toString() {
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

    /** 恢复配对码窗口，过期结果清除。QR 密码已丢失，仅可恢复同一次开机、本次会话已成功的结果。 */
    public AdbPairingSession restore(Clock c, boolean pairedMeanwhile) {
        if (qr != null && phase.open()) {
            // 二维码模式（§5.2 restore 行）：密码已经没了，接不下去；中途被杀但这次会话已配上的按配上算
            if (phase == Phase.PAIRING && pairedMeanwhile && !rebooted(c)) return with(Phase.PREPARING, null, null, 0, c, false);
            return fail(c, QR_FAILED, false);
        }
        if (phase.open() && rebooted(c)) {
            if (phase == Phase.PAIRING && pairedMeanwhile) return with(Phase.PREPARING, null, null, 0, c);
            return fail(c, TIMEOUT, false);
        }
        // 已经有结果的（成功、没准备好、失败）：重启过或放了超过一个窗口，就当没有会话（下次进第 3 步是 V41）
        if (!phase.open() && phase != Phase.IDLE && (rebooted(c) || c.elapsed - changedAt >= WINDOW_MS)) {
            return new AdbPairingSession(id, Phase.IDLE, null, null, 0, beganAt, c.elapsed, c.boot());
        }
        return interrupted(c, pairedMeanwhile).tick(c);
    }

    @Override public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AdbPairingSession s)) return false;
        return id == s.id && until == s.until && beganAt == s.beganAt && changedAt == s.changedAt && bootWall == s.bootWall
                && locked == s.locked && phase == s.phase && failure == s.failure && Objects.equals(port, s.port)
                && Objects.equals(qr, s.qr);
    }

    @Override public int hashCode() {
        return Objects.hash(id, phase, failure, port, until, beganAt, changedAt, bootWall, locked, qr);
    }

    @Override public String toString() {
        return "会话#" + id + " " + phase + (failure != null ? "（" + failure.code + " " + failure + "）" : "")
                + (port != null ? " 端口 " + port : "") + (locked ? " 锁过屏" : "") + (qr != null ? " " + qr : "");
    }
}
