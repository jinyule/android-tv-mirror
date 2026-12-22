package com.jinyule.mirror.sender.adb;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;

/**
 * 配对会话给界面看的只读快照（并进 ENG-A 的 {@code VdBuiltinSnapshot}）。
 * 页面只按这里画第 3 步，不直接碰协调者的内部状态（IMPL-SPEC §12.10.4「第 3 步的子状态」）。
 *
 * <p>{@link #pageState} / {@link #pageReason} 和 debug extra {@code vd_state} / {@code vd_reason} 同名，
 * 界面包可以拿它直接选状态。纯逻辑，JVM 单测见 AdbPairingSessionTest。
 */
public final class AdbPairingSnapshot {
    public final int sessionId;
    public final AdbPairingSession.Phase phase;
    /** 见 {@link AdbPairingSession#failure}。 */
    public final AdbPairingFailure failure;
    /** 滑动窗口还剩多久（毫秒）；会话没开着为 0。 */
    public final long windowLeftMs;
    /** 「配对码」通知能不能用（拍快照时实时读的；读不到为 OK）。 */
    public final AdbPairingNotifCheck.Result notif;
    /** 防冻结前台服务此刻是否开着（真机试验用，界面不显示）。 */
    public final boolean keepAlive;
    /** 二维码模式的字段（不含密码）；配对码模式为 null。 */
    public final AdbPairingSession.Qr qr;
    /** 二维码模式：会话中锁过屏（V64 locked）。 */
    public final boolean locked;

    public AdbPairingSnapshot(AdbPairingSession s, long elapsed, AdbPairingNotifCheck.Result notif, boolean keepAlive) {
        this.sessionId = s.id;
        this.phase = s.phase;
        this.failure = s.failure;
        this.windowLeftMs = s.windowLeft(elapsed);
        this.notif = notif == null ? AdbPairingNotifCheck.Result.OK : notif;
        this.keepAlive = keepAlive;
        this.qr = s.qr;
        this.locked = s.locked;
    }

    /** 会话开着（通知里的输入框在）。页面返回不取消会话。 */
    public boolean open() {
        return phase.open();
    }

    /**
     * 第 3 步该显示哪个状态：V41 还没开始 / V42 等弹框 / V43 已找到 / V44 正在配对 / V45 出错 / V46 通知不能用；
     * 配对成功之后：V48 准备中 / V49 没准备好 / V10 设置好了（第 4 步和成功页的细节以引擎状态为准）。
     * V46 只在没有会话、或会话因 P5 结束时由这里给；会话中通知被调低（P5c）的提醒卡由页面叠加。
     */
    public String pageState() {
        if (qr != null) return qrPageState();
        switch (phase) {
            case WAITING:
            case FOUND:
                if (failure != null && failure.pageReason != null && failure != AdbPairingFailure.NOTIF_LOW) return "V45";
                return phase == AdbPairingSession.Phase.WAITING ? "V42" : "V43";
            case PAIRING:
                return "V44";
            case PREPARING:
                return "V48";
            case PROBLEM:
                return "V49";
            case DONE:
                return "V10";
            case FAILED:
                if (failure == AdbPairingFailure.NOTIF_PERMISSION || failure == AdbPairingFailure.NOTIF_OFF) return "V46";
                return "V45";
            case IDLE:
            default:
                if (notif == AdbPairingNotifCheck.Result.NO_PERMISSION || notif == AdbPairingNotifCheck.Result.PERMISSION_BLOCKED
                        || notif == AdbPairingNotifCheck.Result.OFF) return "V46";
                return "V41";
        }
    }

    /**
     * 二维码版（DESIGN-qr-pairing §3.2、§3.9）：V62 还没开始 / V63 正在让电视显示 / V64 等扫码 / V65 正在配对 /
     * V66 出错 / V46 通知不能用；配好以后同配对码版。
     */
    private String qrPageState() {
        switch (phase) {
            case TV_PENDING:
                return "V63";
            case WAITING:
                return "V64";
            case PAIRING:
                return "V65";
            case PREPARING:
                return "V48";
            case PROBLEM:
                return "V49";
            case DONE:
                return "V10";
            case FAILED:
                if (failure == AdbPairingFailure.NOTIF_PERMISSION || failure == AdbPairingFailure.NOTIF_OFF) return "V46";
                return "V66";
            case IDLE:
            default:
                return "V62";
        }
    }

    /** {@link #pageState} 的变体（V45：code / window / locked / timeout / nowifi / unknown；V46：perm / off / low；V49：stopped）。 */
    public String pageReason() {
        String st = pageState();
        if ("V46".equals(st)) {
            AdbPairingFailure f = failure != null && phase == AdbPairingSession.Phase.FAILED ? failure : AdbPairingFailure.ofNotif(notif);
            return f == null ? "perm" : f.pageReason;
        }
        if ("V45".equals(st)) return failure != null && failure.pageReason != null ? failure.pageReason : "unknown";
        if ("V66".equals(st)) {
            // timeout / nowifi 复用配对码版的名字；其余是 QR_* 自己的（tvoff / tvold / tvbusy / tvclosed / tvlost / failed / hijack）
            if (failure == null || failure.pageReason == null || failure == AdbPairingFailure.UNKNOWN) return "failed";
            return failure.pageReason;
        }
        if ("V64".equals(st)) {
            if (locked) return "locked";
            if (qr != null && qr.foreign) return "foreign";
            return null;
        }
        if ("V49".equals(st)) return failure == AdbPairingFailure.HELPER_STOPPED ? "stopped" : null;
        return null;
    }

    /**
     * V45 的按钮：P2、P3（会话还开着，通知里的输入框还在）用「再打开无线调试」，不用重开会话；
     * 其余用「重新开始配对」。
     */
    public boolean needsRestart() {
        return !open();
    }

    /** 引擎快照的模式。 */
    public VdBuiltinSnapshot.PairMode engineMode() {
        return qr != null ? VdBuiltinSnapshot.PairMode.QR : VdBuiltinSnapshot.PairMode.CODE;
    }

    // —— 回报给引擎快照（ENG-A 0ac60a5 的 VdBuiltinSnapshot.PairSession / PairError） ——

    /**
     * 会话 → 引擎快照的子状态：V45 的几种（P2、P3、P4、P6、「这次没配上」）是 ERROR；P1 填错格式只在通知里提示，
     * 页面照旧是 WAITING / FOUND（错误照样带上）；配对成功之后都是 PAIRED（第 4 步看引擎的 helper）。
     * 因为通知不能用（P5a、P5b）而没开始的回报 ERROR + NOTIF_PERMISSION / NOTIF_OFF（V46；ENG-A b6afc02）。
     */
    public VdBuiltinSnapshot.PairSession enginePhase() {
        if (qr != null) {
            switch (phase) {
                case TV_PENDING:
                    return VdBuiltinSnapshot.PairSession.TV_PENDING;
                case WAITING:
                    return VdBuiltinSnapshot.PairSession.WAITING; // 「没找到」只换通知文案，页面照旧 V64
                case PAIRING:
                    return VdBuiltinSnapshot.PairSession.WORKING;
                case PREPARING:
                case DONE:
                case PROBLEM:
                    return VdBuiltinSnapshot.PairSession.PAIRED;
                case FAILED:
                    return VdBuiltinSnapshot.PairSession.ERROR;
                case IDLE:
                default:
                    return VdBuiltinSnapshot.PairSession.NONE;
            }
        }
        switch (phase) {
            case WAITING:
            case FOUND:
                if (failure != null && failure != AdbPairingFailure.BAD_FORMAT && failure != AdbPairingFailure.NOTIF_LOW) {
                    return VdBuiltinSnapshot.PairSession.ERROR;
                }
                return phase == AdbPairingSession.Phase.WAITING ? VdBuiltinSnapshot.PairSession.WAITING
                        : VdBuiltinSnapshot.PairSession.FOUND;
            case PAIRING:
                return VdBuiltinSnapshot.PairSession.WORKING;
            case PREPARING:
            case DONE:
            case PROBLEM:
                return VdBuiltinSnapshot.PairSession.PAIRED;
            case FAILED:
                return VdBuiltinSnapshot.PairSession.ERROR;
            case IDLE:
            default:
                return VdBuiltinSnapshot.PairSession.NONE;
        }
    }

    public VdBuiltinSnapshot.PairError engineError() {
        if (phase.paired() || failure == null) return VdBuiltinSnapshot.PairError.NONE;
        if (qr != null && phase != AdbPairingSession.Phase.FAILED) return VdBuiltinSnapshot.PairError.NONE;
        switch (failure) {
            case QR_TV_UNREACHABLE:
                return VdBuiltinSnapshot.PairError.QR_TV_UNREACHABLE;
            case QR_TV_UNSUPPORTED:
                return VdBuiltinSnapshot.PairError.QR_TV_UNSUPPORTED;
            case QR_TV_BUSY:
                return VdBuiltinSnapshot.PairError.QR_TV_BUSY;
            case QR_TV_CLOSED:
                return VdBuiltinSnapshot.PairError.QR_TV_CLOSED;
            case QR_TV_LOST:
                return VdBuiltinSnapshot.PairError.QR_TV_LOST;
            case QR_FAILED:
                return VdBuiltinSnapshot.PairError.QR_FAILED;
            case QR_HIJACK:
                return VdBuiltinSnapshot.PairError.QR_HIJACK;
            case BAD_FORMAT:
                return VdBuiltinSnapshot.PairError.BAD_FORMAT;
            case WRONG_CODE:
                return VdBuiltinSnapshot.PairError.BAD_CODE;
            case NO_WINDOW:
                return VdBuiltinSnapshot.PairError.NO_WINDOW;
            case SCREEN_LOCKED:
                // ENG-A 已在 PairError 里加了 SCREEN_LOCKED（集成时接上；pageReason() 仍是 "locked"）
                return VdBuiltinSnapshot.PairError.SCREEN_LOCKED;
            case TIMEOUT:
                return VdBuiltinSnapshot.PairError.TIMEOUT;
            case NO_WIFI:
                return VdBuiltinSnapshot.PairError.NO_WIFI;
            case NOTIF_PERMISSION:
                return VdBuiltinSnapshot.PairError.NOTIF_PERMISSION;
            case NOTIF_OFF:
                return VdBuiltinSnapshot.PairError.NOTIF_OFF;
            case NOTIF_LOW:
                return VdBuiltinSnapshot.PairError.NONE;
            default:
                return VdBuiltinSnapshot.PairError.UNKNOWN;
        }
    }

    @Override
    public String toString() {
        return "会话#" + sessionId + " " + phase + (failure != null ? "（" + failure.code + "）" : "") + " → " + pageState()
                + (pageReason() != null ? "/" + pageReason() : "");
    }
}
