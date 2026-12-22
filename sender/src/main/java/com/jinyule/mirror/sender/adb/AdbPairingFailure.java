package com.jinyule.mirror.sender.adb;

/**
 * 内置配对和镜投助手的失败分类（IMPL-SPEC §12.10.6 的 P1–P14）：每一类对应一个具体的下一步。
 * 纯逻辑（JVM 单测见 AdbPairingFailureTest）。
 *
 * <p>{@link #endsSession} 为真的会结束配对会话（撤掉通知，页面显示出错）；为假的留在会话里，
 * 通知原地提示、输入框保留（P1、P2、P3 和「这次没配上」）。
 *
 * <p>{@link #pageReason} 是页面用的变体名，和 debug extra {@code vd_reason} 同名：
 * V45 用 {@code code / window / locked / timeout / nowifi / unknown}，V46 用 {@code perm / off / low}，
 * V50 用 {@code na}，V49 用 {@code stopped}；不在页面上单独显示的为 null。
 */
public enum AdbPairingFailure {
    /** P1 填的不是 6 位数字：原地重填。 */
    BAD_FORMAT("P1", false, null),
    /** P2 码不对或已失效（SPAKE2 校验失败）：拿新码，在原通知里再填。 */
    WRONG_CODE("P2", false, "code"),
    /** P3 填码后所有候选端口都连不上、再找 5 秒也没有：弹框开着时再填。 */
    NO_WINDOW("P3", false, "window"),
    /**
     * P3 变体：锁过屏，配对码弹框被系统关了（锁屏时配对端口不再监听，锁屏上也看不到、拉不下镜投的通知；POC 第二段实测）。
     * 下一步和 P3 一样：重新打开配对码弹框再填；提示里多一句「配对时别锁屏」。不结束会话。
     */
    SCREEN_LOCKED("P3", false, "locked"),
    /** P4 10 分钟滑动窗口到点：重新开始配对。 */
    TIMEOUT("P4", true, "timeout"),
    /** P5a 没给通知权限（Android 13+）。 */
    NOTIF_PERMISSION("P5a", true, "perm"),
    /** P5b 「配对码」频道或整个 App 的通知被关。 */
    NOTIF_OFF("P5b", true, "off"),
    /** P5c 频道被调到 HIGH 以下，不弹横幅；不挡流程，下拉通知栏照样能填。 */
    NOTIF_LOW("P5c", false, "low"),
    /** P6 不在 Wi‑Fi，或会话中断了 Wi‑Fi。 */
    NO_WIFI("P6", true, "nowifi"),
    /** P7 配对失效：连本机无线调试时对方不认钥匙。粘住，重新配对成功才清。 */
    REVOKED("P7", true, null),
    /** P8 钥匙读不出来（解密失败）。 */
    KEY_UNREADABLE("P8", true, "key"),
    /** P9 配对后连不上、助手起不来。 */
    HELPER_FAILED("P9", true, null),
    /** P9 助手起来了但 2.5 秒内又停了（5 次里多数是这种时 V49 用 stopped 文案）。 */
    HELPER_STOPPED("P9", true, "stopped"),
    /** P10 无线调试关着、自动打不开（没授权、用户关了自动准备、被系统拨回或写入被拒）。 */
    WIRELESS_OFF("P10", true, null),
    /** P10 变体：这个 Wi‑Fi 没被「始终允许」（写开后被系统拨回，按网络记下）。 */
    WIRELESS_NOT_ALLOWED("P10", true, "na"),
    /** P11 开发者选项被关了。 */
    DEV_OFF("P11", true, null),
    /** P12 这台手机没有无线调试。 */
    NO_WIRELESS("P12", true, null),
    /** P13 手机开着热点给电视用（读得到才判断）。 */
    HOTSPOT("P13", true, null),
    /** P14 系统不让镜投拿「自动打开无线调试」的授权：不挡主流程。 */
    GRANT_REFUSED("P14", false, null),
    /** 连上了配对服务但没配成（握手失败、对方中途断开、钥匙临时准备不出）：输入框保留，换新码再填。 */
    PAIR_FAILED("P2", false, "unknown"),
    // —— 二维码配对（DESIGN-qr-pairing §5.3；页面 V66 的变体名）——

    /** P15 连不上电视 / 电视 5 秒没回包。 */
    QR_TV_UNREACHABLE("P15", true, "tvoff"),
    /** P15 电视的接收端是旧版本（连上后没回包就断开 / refused version / bad）。 */
    QR_TV_UNSUPPORTED("P15", true, "tvold"),
    /** P15 电视忙（另一台手机的码、换手机请求、限频、页面拉不起来）。 */
    QR_TV_BUSY("P15", true, "tvbusy"),
    /** P16 电视上的二维码被关掉（电视那边按了返回键、切走、换手机提示盖上来）。 */
    QR_TV_CLOSED("P16", true, "tvclosed"),
    /**
     * P16b 到电视的连接断了，重连也没接上（电视关机 / 断网、码已不在、电视正给别的手机显示；第 29 轮 N1）。
     * 用户什么都没按，不能说成「按了返回」。
     */
    QR_TV_LOST("P16b", true, "tvlost"),
    /** P17 扫到了、找到了自己的服务但没配上；或进程被杀后接不下去。 */
    QR_FAILED("P17", true, "failed"),
    /** P18 疑似被抢先：服务连不上 / 握手前被关 / 连上前消失 / 密码不对。 */
    QR_HIJACK("P18", true, "hijack"),
    /**
     * 二维码会话中点了「我已扫码」但 5 秒内没找到自己的服务：不结束会话，N11 换 retry 文案（页面不单独显示）。
     */
    QR_NOT_FOUND("P17", false, null),
    /** 其他：重新开始配对。 */
    UNKNOWN("-", true, "unknown");

    /** 规格里的编号（P1…P14；P5 分 a/b/c）。 */
    public final String code;
    public final boolean endsSession;
    public final String pageReason;

    AdbPairingFailure(String code, boolean endsSession, String pageReason) {
        this.code = code;
        this.endsSession = endsSession;
        this.pageReason = pageReason;
    }

    /** 配对阶段（填码后）的失败：码错 → P2；都连不上 → P3；别的 → 「这次没配上」。成功返回 null。 */
    public static AdbPairingFailure ofPairing(AdbPairingCoordinator.Fallback.Kind kind) {
        if (kind == null) return UNKNOWN;
        switch (kind) {
            case SUCCESS:
                return null;
            case WRONG_CODE:
                return WRONG_CODE;
            case NOT_FOUND:
                return NO_WINDOW;
            case FAILED:
            default:
                return PAIR_FAILED;
        }
    }

    /** 单个端口上配对的失败原因（{@link AdbPairingException.Reason}）。 */
    public static AdbPairingFailure ofPairingReason(AdbPairingException.Reason reason) {
        if (reason == null) return UNKNOWN;
        switch (reason) {
            case WRONG_CODE:
                return WRONG_CODE;
            case CONNECT_FAILED:
                return NO_WINDOW;
            case NOT_LOCAL:
            case TLS_FAILED:
            case PROTOCOL:
            default:
                return PAIR_FAILED;
        }
    }

    /**
     * 连本机无线调试（起助手前）的失败：对方不认钥匙 → P7 配对失效；其他 → P9（会自动重试）。
     * 「连不上」本身分不清是无线调试关了还是端口变了，由选路按 {@code wd} 再判断是不是 P10。
     */
    public static AdbPairingFailure ofConnect(AdbConnectionException.Reason reason) {
        if (reason == AdbConnectionException.Reason.UNAUTHORIZED) return REVOKED;
        return HELPER_FAILED;
    }

    /** 通知能不能用（§12.10.6 P5）。能用返回 null。 */
    public static AdbPairingFailure ofNotif(AdbPairingNotifCheck.Result r) {
        if (r == null) return null;
        switch (r) {
            case NO_PERMISSION:
            case PERMISSION_BLOCKED:
                return NOTIF_PERMISSION;
            case OFF:
                return NOTIF_OFF;
            case LOW:
                return NOTIF_LOW;
            case OK:
            default:
                return null;
        }
    }

    /** 无线调试自动打开的结果（§12.10.6 P10）。打开了返回 null。 */
    public static AdbPairingFailure ofAutoOn(WirelessDebugAutoOn.Outcome o) {
        if (o == null || o == WirelessDebugAutoOn.Outcome.ON) return null;
        switch (o) {
            case NOT_ALLOWED:
            case REFUSED:
                return WIRELESS_NOT_ALLOWED;
            case NO_WIFI:
                return NO_WIFI;
            case UNSUPPORTED:
                return NO_WIRELESS;
            default:
                return WIRELESS_OFF;
        }
    }

    /** 二维码模式下配对（找到自己的服务以后）的失败（§5.2 PAIRING 行）：成功返回 null。 */
    public static AdbPairingFailure ofQrPairing(AdbPairingCoordinator.Fallback.Kind kind) {
        if (kind == null) return QR_FAILED;
        switch (kind) {
            case SUCCESS:
                return null;
            case WRONG_CODE: // 密码是自己生成的，不会错：只可能是二维码被换掉
            case NOT_FOUND: // 端口连不上 / 服务在连上前消失
                return QR_HIJACK;
            case FAILED:
            default:
                return QR_FAILED;
        }
    }

    /**
     * 电视回 {@code refused} 的原因 → 失败（§5.2）：busy / prompt / rate / error → 忙；version / bad → 旧版本
     * （手机发的字段电视不认，多半是版本不一致）。
     */
    public static AdbPairingFailure ofQrRefused(String why) {
        if (com.jinyule.mirror.proto.Protocol.PAIR_QR_WHY_VERSION.equals(why)
                || com.jinyule.mirror.proto.Protocol.PAIR_QR_WHY_BAD.equals(why)) {
            return QR_TV_UNSUPPORTED;
        }
        return QR_TV_BUSY;
    }

    /** 持久化用的名字；读不出的旧值返回 null。 */
    public static AdbPairingFailure parse(String name) {
        if (name == null || name.isEmpty()) return null;
        try {
            return valueOf(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
