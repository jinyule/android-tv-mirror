package com.local.mirror.sender;

/**
 * 「一点就投到上次的电视」（长按图标的菜单、桌面图标）的文案。和 {@link Copy} 一样只放常量，文案单测和断行单测经
 * {@link CopyClasses#ADDED} 扫到这里。
 */
final class CopyShortcut {
    private CopyShortcut() {
    }

    /** 图标的名字；%s 是电视名。 */
    static final String SH_LABEL = "投到 %s";
    /** 电视只有地址、没有名字时用它代替（图标上不写地址）。 */
    static final String SH_TV = "电视";

    // ---- 点了图标以后 ----
    static final String SH_FINDING = "正在找「%s」…";
    /** 系统的录屏询问里点了取消。 */
    static final String SH_NOT_STARTED = "没有开始投屏";

    // ---- 投不了时，首页最上面的提示卡 ----
    static final String SH_NOT_FOUND_TITLE = "没找到「%s」";
    static final String SH_NOT_FOUND_BODY = "看看电视开着没有，和手机是不是连在同一个网络。刚开机的话，等电视开好了再试。";
    static final String SH_NO_NET_TITLE = "手机没有连接网络";
    static final String SH_NO_NET_BODY = "连上家里的 Wi‑Fi，再点「再试一次」。";
    static final String SH_REMOVED_TITLE = "这个图标的电视不在列表里了";
    static final String SH_REMOVED_BODY = "扫一下电视上的二维码加回来，再投一次，这个图标就能接着用。不要它了，在桌面上删掉就行。";
    static final String SH_NO_TV_TITLE = "还没有投过电视";
    static final String SH_NO_TV_BODY = "先添加电视。投过一次以后，点图标就能直接投。";
    static final String SH_RETRY = "再试一次";
    static final String SH_SCAN = "扫码添加电视";

    // ---- 放到桌面 ----
    static final String SH_PIN_ROW = "放到桌面";
    static final String SH_PIN_ROW_SUB = "以后点一下图标，就投到「%s」";
    static final String SH_PINNED = "已经放到桌面，点一下就投";
    /** 点了「放到桌面」，手机没有反应（桌面没弹询问）时。 */
    static final String SH_DRAG_TITLE = "图标没放上去？可以自己拖";
    static final String SH_DRAG_BODY = "长按桌面上的「镜投」图标，菜单里有写着「%s」的一项，按住它，拖到桌面空的地方。"
            + "有的手机要先在系统设置里允许镜投添加桌面图标。";
    /** 使用提示里的一条（桌面不支持由 App 来放图标时）。 */
    static final String SH_HELP_TITLE = "一点就投到上次的电视";
    static final String SH_HELP_BODY = "长按桌面上的「镜投」图标，点写着电视名的那一项，就能直接投。有的手机还能按住它，拖到桌面上。";
}
