package com.jinyule.mirror.sender;

/** 投屏中两种提示的文案（BEHAVIOR-SPEC 第 53 节），卡片和通知共用。 */
final class CopyTips {
    private CopyTips() {
    }

    static final String CHANNEL = "投屏提醒";
    static final String CHANNEL_DESC = "电视上没画面、网络慢的时候说一声，不响不振动";

    static final String BLACK_TITLE = "电视上是黑的？";
    static final String BLACK_BODY = "这个 App 可能不让录屏，不是镜投坏了。声音可能还在，换个 App 试试。";

    static final String SLOW_TITLE = "网络有点慢";
    static final String SLOW_QUALITY_BODY = "声音和画面可能会断。看视频的话，改用「观影」会稳一些，只是画面会比手上的操作慢一点。";
    static final String SLOW_QUALITY_USE = "改用观影";
    static final String SLOW_720_BODY = "声音和画面可能会断。改用 720p 会稳一些，画面没那么清楚。";
    static final String SLOW_720_USE = "改用 720p";
    static final String SLOW_NO = "不用";

    // 模式不在「画面设置」里，在投屏页的「模式」那一栏
    static final String DONE_QUALITY_TITLE = "已改用「观影」";
    static final String DONE_QUALITY_BODY = "只管这次投屏，可以在「模式」里换回来。";
    static final String SNACK_DONE_QUALITY = "已改用「观影」，可以在「模式」里换回来";
    static final String DONE_720_TITLE = "已改用 720p";
    static final String DONE_720_BODY = "只管这次投屏，可以在「画面设置」里换回来。";
    static final String SNACK_DONE_720 = "已改用 720p，可以在「画面设置」里换回来";
    static final String SNACK_NO = "这次投屏不再提醒";
}
