package com.jinyule.mirror.sender.adb;

/** 配对和助手的失败分类（IMPL-SPEC §12.10.6、DESIGN-qr-pairing §5.3）。
 * endsSession 为假时保留会话；pageReason 对应 vd_reason，不单独显示的为 null。
 */
public enum AdbPairingFailure {
    BAD_FORMAT("P1", false, null),
    WRONG_CODE("P2", false, "code"),
    NO_WINDOW("P3", false, "window"),
    /** 锁屏会关闭配对弹框，须重新打开。 */
    SCREEN_LOCKED("P3", false, "locked"),
    TIMEOUT("P4", true, "timeout"),
    NOTIF_PERMISSION("P5a", true, "perm"),
    NOTIF_OFF("P5b", true, "off"),
    /** 不弹横幅，仍可在通知栏填码。 */
    NOTIF_LOW("P5c", false, "low"),
    NO_WIFI("P6", true, "nowifi"),
    /** 设备不再接受本机钥匙，重新配对成功才清除。 */
    REVOKED("P7", true, null),
    KEY_UNREADABLE("P8", true, "key"),
    HELPER_FAILED("P9", true, null),
    /** 助手起来后 2.5 秒内又停了。 */
    HELPER_STOPPED("P9", true, "stopped"),
    WIRELESS_OFF("P10", true, null),
    WIRELESS_NOT_ALLOWED("P10", true, "na"),
    DEV_OFF("P11", true, null),
    NO_WIRELESS("P12", true, null),
    HOTSPOT("P13", true, null),
    GRANT_REFUSED("P14", false, null),
    PAIR_FAILED("P2", false, "unknown"),
    // —— 二维码配对（DESIGN-qr-pairing §5.3；页面 V66 的变体名）——

    QR_TV_UNREACHABLE("P15", true, "tvoff"),
    QR_TV_UNSUPPORTED("P15", true, "tvold"),
    QR_TV_BUSY("P15", true, "tvbusy"),
    QR_TV_CLOSED("P16", true, "tvclosed"),
    /** 重连失败，与电视明确撤码分开。 */
    QR_TV_LOST("P16b", true, "tvlost"),
    QR_FAILED("P17", true, "failed"),
    /** 疑似被抢先，实际会话还要结合 AdbQrPairEvidence 判断。 */
    QR_HIJACK("P18", true, "hijack"),
    QR_NOT_FOUND("P17", false, null),
    UNKNOWN("-", true, "unknown");

    public final String code;
    public final boolean endsSession;
    public final String pageReason;

    AdbPairingFailure(String code, boolean endsSession, String pageReason) {
        this.code = code;
        this.endsSession = endsSession;
        this.pageReason = pageReason;
    }

    /** 成功返回 null。配对码错误和没找到弹框都保留输入框。 */
    public static AdbPairingFailure ofPairing(AdbPairingCoordinator.Fallback.Kind kind) {
        if (kind == null) return UNKNOWN;
        return switch (kind) {
            case SUCCESS -> null;
            case WRONG_CODE -> WRONG_CODE;
            case NOT_FOUND -> NO_WINDOW;
            case FAILED -> PAIR_FAILED;
        };
    }

    public static AdbPairingFailure ofPairingReason(AdbPairingException.Reason reason) {
        if (reason == null) return UNKNOWN;
        return switch (reason) {
            case WRONG_CODE -> WRONG_CODE;
            case CONNECT_FAILED -> NO_WINDOW;
            default -> PAIR_FAILED;
        };
    }

    /** 只有明确拒绝才是配对失效；无线调试开关由选路另判。 */
    public static AdbPairingFailure ofConnect(AdbConnectionException.Reason reason) {
        if (reason == AdbConnectionException.Reason.UNAUTHORIZED) return REVOKED;
        return HELPER_FAILED;
    }

    public static AdbPairingFailure ofNotif(AdbPairingNotifCheck.Result r) {
        if (r == null) return null;
        return switch (r) {
            case NO_PERMISSION, PERMISSION_BLOCKED -> NOTIF_PERMISSION;
            case OFF -> NOTIF_OFF;
            case LOW -> NOTIF_LOW;
            case OK -> null;
        };
    }

    public static AdbPairingFailure ofAutoOn(WirelessDebugAutoOn.Outcome o) {
        if (o == null || o == WirelessDebugAutoOn.Outcome.ON) return null;
        return switch (o) {
            case NOT_ALLOWED, REFUSED -> WIRELESS_NOT_ALLOWED;
            case NO_WIFI -> NO_WIFI;
            case UNSUPPORTED -> NO_WIRELESS;
            default -> WIRELESS_OFF;
        };
    }

    /** 二维码密码由本机生成，密码不符或服务在连接前消失提示可能被抢先。 */
    public static AdbPairingFailure ofQrPairing(AdbPairingCoordinator.Fallback.Kind kind) {
        if (kind == null) return QR_FAILED;
        return switch (kind) {
            case SUCCESS -> null;
            case WRONG_CODE, NOT_FOUND -> QR_HIJACK;
            case FAILED -> QR_FAILED;
        };
    }

    public static AdbPairingFailure ofQrRefused(String why) {
        if (com.jinyule.mirror.proto.Protocol.PAIR_QR_WHY_VERSION.equals(why)
                || com.jinyule.mirror.proto.Protocol.PAIR_QR_WHY_BAD.equals(why)) {
            return QR_TV_UNSUPPORTED;
        }
        return QR_TV_BUSY;
    }

    /** 持久化用枚举名，不识别的旧值按无失败处理。 */
    public static AdbPairingFailure parse(String name) {
        if (name == null || name.isEmpty()) return null;
        try {
            return valueOf(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
