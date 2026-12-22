package com.jinyule.mirror.sender;

/**
 * 配对通知的文案（IMPL-SPEC §12.10.12「新增 · 配对通知（n_pair_*）」，key 和规格一一对应：
 * 常量名 = key 大写）。和 {@link Copy} 一样只放常量；P1 起各包各建一个同包常量类，文案单测和断行单测按类扫描。
 * 通知由系统画，不走手机端的断行规则，但标点和空格仍按 §12.10.12 开头的规则写（全角标点、Wi‑Fi 用 U+2011）。
 *
 * <p>public：通知代码在 {@code adb} 包里。
 */
public final class CopyPairNotif {
    private CopyPairNotif() {
    }

    /**
     * 频道名（系统设置 › 通知里能看到）。二维码配对也用这个频道，名字从「配对码」改成「配对」（DESIGN-qr-pairing §3.5、§3.8；
     * 频道 id 不变，保留用户对频道的设置；已建好的频道由 AdbPairingNotifier 改名）。
     */
    public static final String N_PAIR_CHANNEL = "配对";
    /** 频道说明（DESIGN-qr-pairing §3.8 改）。 */
    public static final String N_PAIR_CHANNEL_DESC = "配对时用的通知，只在配对的那几分钟里出现";

    /** N1：会话开始、还没找到配对码弹框，静静放进通知栏。 */
    public static final String N_PAIR_QUIET_TITLE = "填配对码";
    public static final String N_PAIR_QUIET_TEXT = "在「无线调试」里点「使用配对码配对设备」，再把 6 位数字填在这里";
    /** N2：找到了本机的配对码弹框，会响会弹。 */
    public static final String N_PAIR_FOUND_TITLE = "已找到配对码弹框";
    public static final String N_PAIR_FOUND_TEXT = "把弹框里的 6 位数字填在这里，弹框不用关";

    /** 输入按钮、输入框提示、取消按钮。 */
    public static final String N_PAIR_ACTION = "填配对码";
    public static final String N_PAIR_INPUT = "6 位数字";
    public static final String N_PAIR_CANCEL = "不配了";

    /** N3（P1）：填的不是 6 位数字。 */
    public static final String N_PAIR_BAD_FORMAT = "要填 6 位数字，再填一次";
    /** N4（P2）：码不对或已失效。 */
    public static final String N_PAIR_BAD_CODE = "配对码不对或已失效。重新点「使用配对码配对设备」，填新的 6 位数字";
    /** N5（P3）：填了码但找不到配对码弹框。 */
    public static final String N_PAIR_NO_WINDOW = "没找到配对码弹框。重新点「使用配对码配对设备」，弹框开着时再填";
    /**
     * N5 变体（P3 锁屏）：锁屏时系统会关掉配对码弹框（规格表没有，POC 第二段实测后加；措辞照 N5）。
     */
    public static final String N_PAIR_LOCKED = "锁屏后配对码弹框会关掉。重新点「使用配对码配对设备」，弹框开着时再填，中途别锁屏";
    /** N6：正在配对。 */
    public static final String N_PAIR_WORKING = "正在配对…";
    /** N7：配对好了，回到镜投由它准备镜投助手（填码广播的窗口不够起助手，M7 正常路径；集成时按规格表改）。 */
    public static final String N_PAIR_PREPARING = "配对好了。点这里回到镜投，它会自己准备好镜投助手";
    /** N8：镜投助手就绪，8 秒后自动撤掉。 */
    public static final String N_PAIR_DONE_TITLE = "已准备好";
    public static final String N_PAIR_DONE_TEXT = "回到镜投就能单独投了";
    /** N9：配对好了，但助手没起来，或其他要回镜投处理的问题。 */
    public static final String N_PAIR_PROBLEM_TITLE = "配对好了，但还没准备好";
    public static final String N_PAIR_PROBLEM_TEXT = "回到镜投看看怎么处理";

    // ---- 二维码配对（DESIGN-qr-pairing §3.5、§3.8 n_pair_qr_*）----

    /** N11：电视已显示二维码，静静放进通知栏；点正文 = 「我已扫码」（广播，不打开页面）。 */
    public static final String N_PAIR_QR_TITLE = "扫完二维码后点这里";
    public static final String N_PAIR_QR_TEXT = "手机停在「正在配对」不动时，点一下这条通知，镜投会接着配好";
    /** N11 变体 retry：点了但 5 秒内没找到自己的服务。 */
    public static final String N_PAIR_QR_RETRY = "还没找到你扫的码。确认手机停在「正在配对」那一页，再点一次这条通知";
    /** N11 变体 locked：会话中锁过屏，扫码页被系统关掉了。 */
    public static final String N_PAIR_QR_LOCKED = "锁屏后扫码页关掉了。解锁后回到扫码页，再扫一次电视上的二维码";
    /** N11 按钮（另一个按钮沿用 {@link #N_PAIR_CANCEL}「不配了」）。 */
    public static final String N_PAIR_QR_TOCODE = "改用配对码";
    /** N12：扫了没配上，响一次。 */
    public static final String N_PAIR_QR_FAILED_TITLE = "没配上";
    public static final String N_PAIR_QR_FAILED_TEXT = "先在扫码页按返回退出，再点这里回到镜投";
    /** N12 变体 hijack：疑似被别的设备抢先。 */
    public static final String N_PAIR_QR_HIJACK_TITLE = "配对可能被别的设备抢先了";
    public static final String N_PAIR_QR_HIJACK_TEXT = "点这里回到镜投，看看怎么检查";
}
