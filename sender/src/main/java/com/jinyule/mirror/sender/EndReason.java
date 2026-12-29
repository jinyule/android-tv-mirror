package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.Protocol;

/**
 * 会话结束的结构化原因（BEHAVIOR-SPEC §4）。界面文字由 {@link ConnectFailure#endText} 统一生成，
 * 首页结果卡（A25–A27）、结果通知（A31）都从这里派生。不可变。
 */
final class EndReason {
    enum Kind {
        /** 本机用户停止（界面按钮、通知「停止」、开始了新的投屏）。A25：只弹轻提示，不留结果卡 / 结果通知。 */
        LOCAL_STOP,
        /** 电视端结束：BYE user / tv_exit / 其他未知取值（code 是原始 reason）。 */
        TV_ENDED,
        /** 电视端 BYE replaced：被另一台手机接管。 */
        REPLACED,
        /** HELLO_ACK denied（A26：retryAfterMs、denyScope）。 */
        DENIED,
        /** 其他终止性拒绝（协议版本不一致、未知拒绝原因；code 是原始 reason）。 */
        REJECTED,
        /** 收到电视授权，但未能在手机上保存。 */
        TRUST_SAVE_FAILED,
        /** 用户已删除这次连接所用的电视记录，不再重试。 */
        TARGET_DELETED,
        /** 首次连接等满预算（120 秒）仍没连上（failure 是最后一次的分类）。 */
        FIRST_TIMEOUT,
        /** 断线后重连预算（30 秒）用完。 */
        RECONNECT_FAILED,
        /** 系统停止了屏幕采集（锁屏、通知栏里停止等，C1：锁屏会立即停止）。 */
        PROJECTION_STOPPED,
        /** 编码出错（A27：可用 720p 重试）。detail 是原始错误。 */
        ENCODER_ERROR,
        /** A20：切换中旧电视已断（重连预算用完），新电视也没接上。target = 旧电视，other = 新电视。 */
        SWITCH_FAILED_OLD_LOST,
        /** 没有拿到 MediaProjection（授权被拒或系统返回失败）。 */
        NO_CAPTURE_GRANT,
        /** 前台服务被系统销毁。 */
        SERVICE_DESTROYED,
        /** 用户在系统录屏授权弹窗里点了取消（还没有会话，由首页记录，IMPL-SPEC P13）。 */
        AUTH_CANCELLED,
        /** 授权回来时投屏目标丢失（兜底，IMPL-SPEC P14）。 */
        TARGET_LOST,
        VD_LOST,
    }

    static final String DENY_SCOPE_BUSY = Protocol.DENY_SCOPE_BUSY;
    static final String DENY_SCOPE_IDLE = Protocol.DENY_SCOPE_IDLE;
    /** 老电视不带 retryAfterMs 时按 60 秒倒数（A26）。 */
    static final long DEFAULT_RETRY_AFTER_MS = Protocol.LEGACY_DENY_RETRY_AFTER_MS;

    final Kind kind;
    /** 结束时投的那台电视（可能为 null：还没开始就失败）。 */
    final Target target;
    /** A20 切换失败时的新电视。 */
    final Target other;
    /** 原始 BYE / 拒绝 reason。 */
    final String code;
    /** 等待 / 重连超时时最后一次失败的分类。 */
    final ConnectFailure failure;
    /** DENIED：距离「再请求不会被直接拒绝」还有多少毫秒（收到时刻起算）。 */
    final long retryAfterMs;
    /** DENIED：busy / idle。 */
    final String denyScope;
    /** 结束时刻（单调时钟毫秒，倒数用）。 */
    final long atMs;
    /** 原始错误描述（只进日志 / 详细信息）。 */
    final String detail;

    private EndReason(Kind kind, Target target, Target other, String code, ConnectFailure failure, long retryAfterMs,
                      String denyScope, long atMs, String detail) {
        this.kind = kind;
        this.target = target;
        this.other = other;
        this.code = code;
        this.failure = failure;
        this.retryAfterMs = retryAfterMs;
        this.denyScope = denyScope;
        this.atMs = atMs;
        this.detail = detail;
    }

    static EndReason of(Kind kind, Target target, long atMs) {
        return new EndReason(kind, target, null, null, null, 0, null, atMs, null);
    }

    static EndReason trustFailure(Connection.TrustException failure, Target target, long atMs) {
        return of(failure.result == Connection.Acceptance.DELETED ? Kind.TARGET_DELETED : Kind.TRUST_SAVE_FAILED,
                target, atMs);
    }

    static EndReason localStop(Target target, long atMs, String detail) {
        return localStop(target, atMs, detail, false);
    }

    /** LOCAL_STOP 的 code：还没投上（首次连接中）就停了 = 取消（轻提示「已取消投屏」）。 */
    static final String CODE_BEFORE_CAST = "before_cast";

    static EndReason localStop(Target target, long atMs, String detail, boolean beforeCast) {
        return new EndReason(Kind.LOCAL_STOP, target, null, beforeCast ? CODE_BEFORE_CAST : null, null, 0, null, atMs,
                detail);
    }

    static final String CODE_VD_STOPPED = "vd_stopped";
    static final String CODE_VD_STOPPED_ON_PHONE = "vd_stopped_onphone";
    static final String CODE_VD_MOVED = "vd_moved";

    /**
     * VD_LOST 的 code：投屏中镜投助手停了、重绑也没救回来（内置路径，结果卡 V59；经 Shizuku 时 code 为空，仍是 V24）。
     * 由引擎在 {@code VdBuiltinSnapshot.castViaHelper} 为真时使用（WP-P1-UI-B；IMPL-SPEC §12.10.7）。
     */
    static final String CODE_VD_LOST_HELPER = "vd_lost_helper";

    static EndReason vdLost(Target target, long atMs, boolean viaHelper) {
        return new EndReason(Kind.VD_LOST, target, null, viaHelper ? CODE_VD_LOST_HELPER : null, null, 0, null, atMs,
                null);
    }

    static EndReason vdStop(Target target, long nowMs, String app, String code) {
        return new EndReason(Kind.LOCAL_STOP, target, null, code, null, 0, null, nowMs, app);
    }

    String byeCodeForVd() {
        return kind == Kind.VD_LOST ? Protocol.BYE_VD_LOST : Protocol.BYE_USER;
    }

    /** PROJECTION_STOPPED 的 code：停止时屏幕已关（锁屏）。 */
    static final String CODE_SCREEN_OFF = "screen_off";

    /** 系统停止了屏幕采集；screenOff 时 code = {@link #CODE_SCREEN_OFF}（锁屏），否则为 null（在状态栏停止了共享）。 */
    static EndReason projectionStopped(Target target, long atMs, boolean screenOff) {
        return new EndReason(Kind.PROJECTION_STOPPED, target, null, screenOff ? CODE_SCREEN_OFF : null, null, 0, null,
                atMs, null);
    }

    static EndReason encoderError(Target target, long atMs, String detail) {
        return new EndReason(Kind.ENCODER_ERROR, target, null, null, null, 0, null, atMs, detail);
    }

    static EndReason timeout(boolean firstConnection, Target target, ConnectFailure last, long atMs) {
        return new EndReason(firstConnection ? Kind.FIRST_TIMEOUT : Kind.RECONNECT_FAILED, target, null, null, last, 0,
                null, atMs, null);
    }

    /** 电视端 BYE：replaced → REPLACED，其他（user、tv_exit、空、未知取值）→ TV_ENDED。 */
    static EndReason bye(String reason, Target target, long atMs) {
        Kind k = Protocol.BYE_REPLACED.equals(reason) ? Kind.REPLACED : Kind.TV_ENDED;
        return new EndReason(k, target, null, reason, null, 0, null, atMs, null);
    }

    /** DENIED 的 code：第一次来访，电视上没有同意（第 51 节）。 */
    static final String CODE_FIRST_VISIT = "first_visit";

    /** REJECTED 的 code：电视自带的播放功能卡住了（第 58 节）。 */
    static final String CODE_MEDIA_STUCK = Protocol.REJECT_MEDIA_STUCK;

    /** 终止性拒绝：denied → DENIED（字段缺省按 busy + 60 秒，未知 scope 按 busy），其他 → REJECTED。 */
    static EndReason rejected(Connection.RejectedException e, Target target, long atMs) {
        if (Protocol.REASON_DENIED.equals(e.reason)) {
            String scope = DENY_SCOPE_IDLE.equals(e.denyScope) ? DENY_SCOPE_IDLE : DENY_SCOPE_BUSY;
            long after = e.retryAfterMs >= 0 ? Math.min(e.retryAfterMs, DEFAULT_RETRY_AFTER_MS) : DEFAULT_RETRY_AFTER_MS;
            if (DENY_SCOPE_IDLE.equals(scope)) after = 0;
            return new EndReason(Kind.DENIED, target, null, e.firstVisit ? CODE_FIRST_VISIT : e.reason, null, after, scope,
                    atMs, null);
        }
        return new EndReason(Kind.REJECTED, target, null, e.mediaStuck ? CODE_MEDIA_STUCK : e.reason, null, 0, null, atMs,
                null);
    }

    static EndReason switchFailedOldLost(Target oldTv, Target newTv, ConnectFailure last, long atMs) {
        return new EndReason(Kind.SWITCH_FAILED_OLD_LOST, oldTv, newTv, null, last, 0, null, atMs, null);
    }

    /** A25 / A31：是不是本机用户自己停的（只弹轻提示，不留结果卡、不发结果通知）。 */
    boolean byLocalUser() {
        return kind == Kind.LOCAL_STOP;
    }

    /** A26：被拒后还剩多少秒（向上取整），0 表示倒数已结束或不倒数（idle）。 */
    long denyLeftSec(long nowMs) {
        if (kind != Kind.DENIED || DENY_SCOPE_IDLE.equals(denyScope)) return 0;
        long left = retryAfterMs - Math.max(0, nowMs - atMs);
        return left <= 0 ? 0 : (left + 999) / 1000;
    }

    @Override
    public String toString() {
        return kind + (code != null ? "(" + code + ")" : "") + (failure != null ? "[" + failure + "]" : "")
                + (target != null ? " @" + target : "");
    }
}
