package com.jinyule.mirror.sender.adb;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairError;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairMode;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairSession;
import com.jinyule.mirror.sender.adb.AdbPairingSession.Phase;
import static com.jinyule.mirror.sender.adb.AdbPairingFailure.*;
import static com.jinyule.mirror.sender.adb.AdbPairingNotifCheck.Result.*;

/** 第 3 步只读快照。pageState / pageReason 对应 vd_state / vd_reason，qr 不含密码。 */
public final class AdbPairingSnapshot {
    public final int sessionId;
    public final Phase phase;
    public final AdbPairingFailure failure;
    public final long windowLeftMs;
    public final AdbPairingNotifCheck.Result notif;
    public final boolean keepAlive;
    public final AdbPairingSession.Qr qr;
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

    public boolean open() {
        return phase.open();
    }

    // 格式错只在输入框提示，频道优先级低只叠加提示卡。两者都保留当前页面。
    public String pageState() {
        return switch (phase) {
            case PREPARING -> "V48";
            case PROBLEM -> "V49";
            case DONE -> "V10";
            case PAIRING -> qr == null ? "V44" : "V65";
            case FAILED -> failure == NOTIF_PERMISSION || failure == NOTIF_OFF ? "V46" : qr == null ? "V45" : "V66";
            case WAITING, FOUND -> {
                if (qr != null) yield phase == Phase.WAITING ? "V64" : "V62";
                if (failure != null && failure.pageReason != null && failure != NOTIF_LOW) yield "V45";
                yield phase == Phase.WAITING ? "V42" : "V43";
            }
            case TV_PENDING, IDLE -> {
                if (qr != null) yield phase == Phase.TV_PENDING ? "V63" : "V62";
                yield notif == NO_PERMISSION || notif == PERMISSION_BLOCKED || notif == OFF ? "V46" : "V41";
            }
        };
    }

    public String pageReason() {
        String reason = failure == null ? null : failure.pageReason;
        return switch (pageState()) {
            case "V46" -> {
                var f = phase == Phase.FAILED && failure != null ? failure : AdbPairingFailure.ofNotif(notif);
                yield f == null ? "perm" : f.pageReason;
            }
            case "V45" -> reason == null ? "unknown" : reason;
            case "V66" -> reason == null || failure == UNKNOWN ? "failed" : reason;
            case "V64" -> locked ? "locked" : qr != null && qr.foreign ? "foreign" : null;
            case "V49" -> failure == HELPER_STOPPED ? "stopped" : null;
            default -> null;
        };
    }

    public boolean needsRestart() { return !open(); }
    public PairMode engineMode() { return qr == null ? PairMode.CODE : PairMode.QR; }

    public PairSession enginePhase() {
        return switch (phase) {
            case IDLE -> PairSession.NONE;
            case TV_PENDING -> qr == null ? PairSession.NONE : PairSession.TV_PENDING;
            case PAIRING -> PairSession.WORKING;
            case PREPARING, DONE, PROBLEM -> PairSession.PAIRED;
            case FAILED -> PairSession.ERROR;
            case WAITING, FOUND -> {
                if (qr != null) yield phase == Phase.WAITING ? PairSession.WAITING : PairSession.NONE;
                if (failure != null && failure != BAD_FORMAT && failure != NOTIF_LOW) yield PairSession.ERROR;
                yield phase == Phase.WAITING ? PairSession.WAITING : PairSession.FOUND;
            }
        };
    }

    public PairError engineError() {
        if (phase.paired() || failure == null || qr != null && phase != Phase.FAILED) return PairError.NONE;
        return switch (failure) {
            case QR_TV_UNREACHABLE -> PairError.QR_TV_UNREACHABLE;
            case QR_TV_UNSUPPORTED -> PairError.QR_TV_UNSUPPORTED;
            case QR_TV_BUSY -> PairError.QR_TV_BUSY;
            case QR_TV_CLOSED -> PairError.QR_TV_CLOSED;
            case QR_TV_LOST -> PairError.QR_TV_LOST;
            case QR_FAILED -> PairError.QR_FAILED;
            case QR_HIJACK -> PairError.QR_HIJACK;
            case BAD_FORMAT -> PairError.BAD_FORMAT;
            case WRONG_CODE -> PairError.BAD_CODE;
            case NO_WINDOW -> PairError.NO_WINDOW;
            case SCREEN_LOCKED -> PairError.SCREEN_LOCKED;
            case TIMEOUT -> PairError.TIMEOUT;
            case NO_WIFI -> PairError.NO_WIFI;
            case NOTIF_PERMISSION -> PairError.NOTIF_PERMISSION;
            case NOTIF_OFF -> PairError.NOTIF_OFF;
            case NOTIF_LOW -> PairError.NONE;
            default -> PairError.UNKNOWN;
        };
    }

    @Override
    public String toString() {
        return "会话#" + sessionId + " " + phase + (failure != null ? "（" + failure.code + "）" : "") + " → " + pageState()
                + (pageReason() != null ? "/" + pageReason() : "");
    }
}
