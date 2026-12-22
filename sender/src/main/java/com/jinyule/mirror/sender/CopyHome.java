package com.jinyule.mirror.sender;

/**
 * 首页「投什么」两种投法、第一次投整个屏幕前的提醒、给电视起名、找不到电视的文案（IMPL-SPEC §6.14）。
 * 和 {@link Copy} 一样只放常量；文案单测和断行单测经 {@link CopyClasses#ADDED} 扫到这里。
 */
final class CopyHome {
    private CopyHome() {
    }

    // ---- 首页「投什么」两张卡 ----
    static final String HM_SCREEN = "整个屏幕";
    static final String HM_SCREEN_ALL = "手机上看到的都投过去";
    static final String HM_SCREEN_COST = "弹出的消息也看得到，锁屏会停";
    static final String HM_APP_FREE = "手机照常用";
    /** 只在 Android 13 及以上写。 */
    static final String HM_APP_LOCK = "锁屏不断";
    static final String HM_APP_PRIVATE = "消息不上电视";
    /** 选着只投一个 App、这台手机又做不到时点了开始。 */
    static final String HM_APP_CANT = "这台手机不能只投一个 App，可以改投整个屏幕";
    static final String HM_APP_PICKED = "现在选的是「%1$s」";
    /** 选的是整个屏幕时，写上次单独投的 App。 */
    static final String HM_APP_LAST = "上次选的是「%1$s」";

    // ---- 第一次投整个屏幕前提醒 ----
    static final String HM_REMIND_TITLE = "弹出的消息，电视上也看得到";
    static final String HM_REMIND_BODY = "投整个屏幕时，手机上看到的都会出现在电视上，包括微信、短信弹出的提醒。锁屏会停止投屏。";
    static final String HM_REMIND_TIP = "怕别人看到，可以只投一个 App，或者先打开手机的「勿扰（免打扰）」。";
    /** 这台手机不能只投一个 App。 */
    static final String HM_REMIND_TIP_OLD = "怕别人看到，可以先打开手机的「勿扰（免打扰）」。";
    static final String HM_REMIND_GO = "知道了，继续";
    static final String HM_REMIND_APP = "改用只投一个 App";
    static final String HM_REMIND_ONCE = "只提醒这一次";

    // ---- 给电视起名 ----
    /** 读屏：列表里笔的图标。 */
    static final String HM_NAME_PEN = "给「%1$s」起名字";
    static final String HM_NAME_TITLE = "给这台电视起名字";
    static final String HM_NAME_DESC = "只有这部手机看得到，电视上还是原来的名字。";
    static final String HM_NAME_PRESETS = "点一个就行";
    static final String[] HM_NAME_PRESET = {"客厅", "主卧", "次卧", "书房", "餐厅", "爸妈家"};
    static final String HM_NAME_OWN = "自己写";
    static final String HM_NAME_HINT = "最多 12 个字";
    static final String HM_NAME_EMPTY = "先写个名字，或者点上面的常用名字";
    static final String HM_NAME_TAKEN = "另一台电视已经叫这个名字了，换一个好分清";
    static final String HM_NAME_OK = "好了";
    static final String HM_NAME_RESTORE = "恢复原名";
    static final String HM_NAME_CANCEL = "先不改";
    static final String HM_NAME_DONE = "改好了，叫「%1$s」";
    static final String HM_NAME_RESTORED = "已恢复原名「%1$s」";
    /** 起过名的电视，小字里写它原来的名字。 */
    static final String HM_NAME_WAS = "原名 %1$s";

    // ---- 找不到电视 ----
    static final String HM_FIND_ROW = "找不到电视？";
    static final String HM_FIND_ROW_SUB = "扫电视上的码，或者对一下网络";
    static final String HM_FIND_SCAN_T = "最快：扫电视上的码";
    static final String HM_FIND_SCAN_B = "电视上打开「镜投接收端」，扫屏幕上的二维码，不用填地址。";
    static final String HM_FIND_SCAN_BTN = "扫电视上的码";
    static final String HM_FIND_NET_T = "扫不了，就对一下网络名字";
    static final String HM_FIND_STEP1 = "电视上打开「镜投接收端」，看左下角「电视连的网络」后面写的是什么";
    static final String HM_FIND_STEP2 = "再看手机连的是哪个 Wi‑Fi";
    static final String HM_FIND_WIFI_BTN = "看手机的 Wi‑Fi";
    static final String HM_FIND_DIFF = "**名字不一样**：把手机换到和电视一样的 Wi‑Fi。";
    static final String HM_FIND_CABLE = "**电视写着「网线」**：手机连同一个路由器的 Wi‑Fi。还搜不到，就让电视也连这个 Wi‑Fi。";
    static final String HM_FIND_GUEST = "**名字里有「访客」**：换成家里平时用的那个。";
    static final String HM_FIND_UNKNOWN = "**电视上没写名字**：在电视的网络设置里看它连的是哪个。";
}
