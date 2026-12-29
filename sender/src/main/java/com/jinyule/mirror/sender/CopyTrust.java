package com.jinyule.mirror.sender;

/**
 * 第一次投到一台电视（BEHAVIOR-SPEC 第 51 节）的文案。和 {@link Copy} 一样只放常量；文案单测和断行单测经
 * {@link CopyClasses#ADDED} 扫到这里。
 */
final class CopyTrust {
    private CopyTrust() {
    }

    // ---- 等电视上按确认 ----
    static final String TR_WAIT_T = "第一次投到这台电视";
    private static final String TR_WAIT_TAIL = "请在电视上按「确认」，以后不用再按。\n遥控器不在手边？扫一下电视上的码，就不用等。";
    /** %1$s 是「手机名」，和电视上显示的一样。 */
    static final String TR_WAIT_B = "电视上正在问要不要让这台手机投（%1$s）。" + TR_WAIT_TAIL;
    static final String TR_WAIT_B_NONAME = "电视上正在问要不要让这台手机投。" + TR_WAIT_TAIL;
    static final String TR_BUSY_T = "稍等片刻";
    static final String TR_BUSY_B = "电视正在处理别的请求，处理完就会问到你，不用重新点。\n不想等？扫一下电视上的码，能直接投。";
    static final String TR_SCAN = "去扫码";
    // 电视说等下去也不会问了（问过好几次没人同意，或刚被拒）
    static final String TR_SCANONLY_EB = "现在只能扫码";
    static final String TR_SCANONLY_TITLE = "请扫一下\n电视上的码";
    static final String TR_SCANONLY_T = "现在只能扫码投屏";
    private static final String TR_NO_CODE = "电视上没看到码，就在电视上打开镜投。";
    static final String TR_SCANONLY_B = "刚才没人在电视上同意，电视暂时不再弹出来问。扫一下电视上的码，就能直接投。" + TR_NO_CODE;
    static final String TR_SCANONLY_DOCK = "扫一下电视上的码就能投";
    /** %1$s 是电视名。 */
    static final String TR_SCANONLY_SW = "现在只能扫码：%1$s";
    /** %1$s 是已等时长。 */
    static final String TR_SCANONLY_N = "请扫一下电视上的码 · 已等 %1$s";

    // ---- 没投成 ----
    static final String TR_SAVE_T = "手机没能保存投屏授权";
    static final String TR_SAVE_B = "请检查手机的可用存储空间，腾出空间后再试。";
    static final String TR_SAVE_N = "手机没能保存投屏授权，请检查存储空间后再试。";
    /** %1$s 是仍在投的电视名。 */
    static final String TR_SAVE_SW = "手机没能保存授权，请检查存储空间。仍在投 %1$s";
    static final String TR_REMOVED_T = "这台电视的记录已删除";
    static final String TR_REMOVED_B = "要再投到这台电视，请重新搜索或扫码添加。";
    static final String TR_DENIED_EB = "电视上没有同意";
    static final String TR_DENIED_T = "电视上没有同意这次投屏";
    static final String TR_DENIED_B = "有人按了「返回」，或者离开了那个画面。扫一下电视上的码就能直接投，不用再问。";
    /** %1$d 是秒数。 */
    static final String TR_DENIED_LEFT = "约 %1$d 秒后再点开始，电视上会重新问。";
    static final String TR_TIMEOUT_T = "等了 2 分钟，电视上没人按「确认」";
    static final String TR_HINT = "第一次投到这台电视，要在电视上按「确认」。也可以扫一下电视上的码，直接投。";
    static final String TR_HINT_BUSY = "电视一直在处理别的请求，没有问到你。扫一下电视上的码，能直接投。";
    static final String TR_HINT_SCAN = "电视暂时不再弹出来问。扫一下电视上的码，能直接投。" + TR_NO_CODE;
    static final String TR_SHORT_SCAN = "现在只能扫码";
    static final String TR_SHORT = "没人按确认";
}
