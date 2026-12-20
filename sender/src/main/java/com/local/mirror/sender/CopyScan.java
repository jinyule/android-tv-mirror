package com.local.mirror.sender;

/**
 * 扫码添加电视（发现二维码，WP-SCAN D-Phone）的文案。和 {@link Copy} 一样只放常量；文案单测和断行单测经
 * {@link CopyClasses#ADDED} 扫到这里。界面上不出现 adb、shell、端口、Binder。
 */
final class CopyScan {
    private CopyScan() {
    }

    // ---- 首页「电视」区块的「搜索 / 扫码」切换 ----
    static final String SC_TOGGLE_SEARCH = "搜索";
    static final String SC_TOGGLE_SCAN = "扫码";
    /** 读屏：切换按钮整体的说明。 */
    static final String SC_TOGGLE_DESC = "找电视的方式：搜索或扫码";
    /** 搜不到电视时的空态（代替 {@link Copy#P_LIST_EMPTY}，把扫码放在第一条）。 */
    static final String SC_LIST_EMPTY = "没有搜到电视。可以：\n· 扫电视等待页上的二维码，不用填地址\n"
            + "· 确认手机和电视连在同一个 Wi‑Fi / 路由器";
    /** 空态下面的主按钮。 */
    static final String SC_EMPTY_BTN = "扫码添加电视";

    // ---- 扫码页 ----
    static final String SC_TITLE = "扫码添加电视";
    static final String SC_HINT = "对准电视上的二维码";
    static final String SC_HINT_SUB = "在电视上打开「镜投接收端」，二维码在等待页右侧，按键说明上方";
    static final String SC_CLOSE = "关闭";
    static final String SC_USE_SEARCH = "改用搜索";
    /** 离电视远、码太小时拉近（数码变焦）。 */
    static final String SC_ZOOM_IN = "拉近";
    static final String SC_ZOOM_OUT = "还原";
    /** 扫到的是「二维码配对」的码（WIFI:T:ADB;），不当成无效码。 */
    static final String SC_WRONG_PAIR = "这个码要在手机设置的「无线调试」里扫";
    static final String SC_WRONG_OTHER = "这不是镜投的二维码";
    /** 是镜投电视的码，但这个版本的镜投看不懂（电视比手机新）。 */
    static final String SC_WRONG_OLD = "这个码要先更新手机上的镜投才能用";
    /** 回到首页的轻提示；%s 是电视名。 */
    static final String SC_ADDED = "已添加 %s，可以开始投屏了";
    /** 同上，码里没有电视名（新电视的码为了远处好扫不带名字）、列表里也还没搜到名字时。 */
    static final String SC_ADDED_NONAME = "已添加这台电视，可以开始投屏了";

    // ---- 相机 ----
    static final String SC_CAM_ASK_TITLE = "扫码要用相机";
    static final String SC_CAM_ASK_BODY = "镜投只在这个页面打开相机，不拍照，也不保存画面。";
    static final String SC_CAM_ALLOW = "允许使用相机";
    static final String SC_CAM_DENIED_TITLE = "没有相机权限，扫不了码";
    static final String SC_CAM_DENIED_BODY = "到设置里允许镜投使用相机，回到这里就能扫。也可以改用搜索，或者输入电视地址。";
    static final String SC_OPEN_SETTINGS = "打开设置";
    static final String SC_CAM_FAIL = "相机打不开，可能正被别的应用使用。关掉它再试一次。";
    static final String SC_NO_CAMERA = "这台手机没有能用的相机。可以改用搜索，或者输入电视地址。";
    static final String SC_RETRY = "再试一次";
}
