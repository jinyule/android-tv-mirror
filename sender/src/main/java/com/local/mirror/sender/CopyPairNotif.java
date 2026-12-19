package com.local.mirror.sender;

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

    /** 频道名（系统设置 › 通知里能看到）。 */
    public static final String N_PAIR_CHANNEL = "配对码";
    /** 频道说明（规格没列，按频道名的用途写；不出现端口、adb）。 */
    public static final String N_PAIR_CHANNEL_DESC = "配对时在这里填配对码，只在配对的那几分钟里出现";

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
}
