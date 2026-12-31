package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.Protocol;

/** 会话结束原因（BEHAVIOR-SPEC §4），供 ConnectFailure.endText、首页结果卡和结果通知共用。 */
final class EndReason {
    enum Kind {
        LOCAL_STOP,             // A25：按钮、通知或开始新投屏，只弹轻提示
        TV_ENDED, REPLACED,     // BYE replaced 表示被接管，其余原始 reason 留在 code
        DENIED, REJECTED,       // HELLO_ACK denied 有 A26 倒数，其他拒绝直接结束
        TRUST_SAVE_FAILED,      // 电视已授权，手机保存失败
        TARGET_DELETED,         // 用户删除目标后不再重试
        FIRST_TIMEOUT, RECONNECT_FAILED, // 首连 120 秒、重连 30 秒，failure 保留最后分类
        PROJECTION_STOPPED,     // 系统停止采集，锁屏立即停止
        ENCODER_ERROR,          // A27：detail 是原始错误，可用 720p 重试
        SWITCH_FAILED_OLD_LOST, // A20：旧电视断开，新电视也没接上
        NO_CAPTURE_GRANT, SERVICE_DESTROYED,
        AUTH_CANCELLED, TARGET_LOST, // P13、P14：录屏授权取消或授权回来时丢失目标
        VD_LOST
    }

    static final String DENY_SCOPE_BUSY = Protocol.DENY_SCOPE_BUSY;
    static final String DENY_SCOPE_IDLE = Protocol.DENY_SCOPE_IDLE;
    /** 老电视不带 retryAfterMs 时按 60 秒倒数（A26）。 */
    static final long DEFAULT_RETRY_AFTER_MS = Protocol.LEGACY_DENY_RETRY_AFTER_MS;

    final Kind kind;
    /** 切换失败时 target 是旧电视，other 是新电视。还没开始就失败时 target 可空。 */
    final Target target, other;
    /** 原始 BYE / 拒绝 reason 和仅用于日志或详细信息的描述。 */
    final String code, detail;
    final ConnectFailure failure;
    /** DENIED 按 busy / idle 区分，重试毫秒数从单调时钟 atMs 起算。 */
    final String denyScope;
    final long retryAfterMs, atMs;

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
        return ended(kind, target, atMs, null, null);
    }

    private static EndReason ended(Kind kind, Target target, long atMs, String code, String detail) {
        return new EndReason(kind, target, null, code, null, 0, null, atMs, detail);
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
        return ended(Kind.LOCAL_STOP, target, atMs, beforeCast ? CODE_BEFORE_CAST : null, detail);
    }

    static final String CODE_VD_STOPPED = "vd_stopped";
    static final String CODE_VD_STOPPED_ON_PHONE = "vd_stopped_onphone";
    static final String CODE_VD_MOVED = "vd_moved";

    /** 内置路径助手重绑失败用 V59；Shizuku 的 code 仍为空，显示 V24。 */
    static final String CODE_VD_LOST_HELPER = "vd_lost_helper";

    static EndReason vdLost(Target target, long atMs, boolean viaHelper) {
        return ended(Kind.VD_LOST, target, atMs, viaHelper ? CODE_VD_LOST_HELPER : null, null);
    }

    static EndReason vdStop(Target target, long nowMs, String app, String code) {
        return ended(Kind.LOCAL_STOP, target, nowMs, code, app);
    }

    String byeCodeForVd() {
        return kind == Kind.VD_LOST ? Protocol.BYE_VD_LOST : Protocol.BYE_USER;
    }

    /** PROJECTION_STOPPED 的 code：停止时屏幕已关（锁屏）。 */
    static final String CODE_SCREEN_OFF = "screen_off";

    /** 系统停止了屏幕采集；screenOff 时 code = {@link #CODE_SCREEN_OFF}（锁屏），否则为 null（在状态栏停止了共享）。 */
    static EndReason projectionStopped(Target target, long atMs, boolean screenOff) {
        return ended(Kind.PROJECTION_STOPPED, target, atMs, screenOff ? CODE_SCREEN_OFF : null, null);
    }

    static EndReason encoderError(Target target, long atMs, String detail) {
        return ended(Kind.ENCODER_ERROR, target, atMs, null, detail);
    }

    static EndReason timeout(boolean firstConnection, Target target, ConnectFailure last, long atMs) {
        return new EndReason(firstConnection ? Kind.FIRST_TIMEOUT : Kind.RECONNECT_FAILED, target, null, null, last, 0,
                null, atMs, null);
    }

    /** 电视端 BYE：replaced → REPLACED，其他（user、tv_exit、空、未知取值）→ TV_ENDED。 */
    static EndReason bye(String reason, Target target, long atMs) {
        Kind k = Protocol.BYE_REPLACED.equals(reason) ? Kind.REPLACED : Kind.TV_ENDED;
        return ended(k, target, atMs, reason, null);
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
        return ended(Kind.REJECTED, target, atMs, e.mediaStuck ? CODE_MEDIA_STUCK : e.reason, null);
    }

    static EndReason switchFailedOldLost(Target oldTv, Target newTv, ConnectFailure last, long atMs) {
        return new EndReason(Kind.SWITCH_FAILED_OLD_LOST, oldTv, newTv, null, last, 0, null, atMs, null);
    }

    /** A25 / A31：是不是本机用户自己停的（只弹轻提示，不留结果卡、不发结果通知）。 */
    boolean byLocalUser() { return kind == Kind.LOCAL_STOP; }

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
