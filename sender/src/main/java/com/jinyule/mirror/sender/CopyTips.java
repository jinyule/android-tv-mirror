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
    static final String SLOW_BODY = "画面可能会卡。换成 720p 会顺一些，画面没那么清楚。";
    static final String SLOW_USE = "改用 720p";
    static final String SLOW_NO = "不用";

    static final String DONE_TITLE = "已改用 720p";
    static final String DONE_BODY = "只管这次投屏，可以在「画面设置」里换回来。";
    static final String SNACK_DONE = "已改用 720p，可以在「画面设置」里换回来";
    static final String SNACK_NO = "这次投屏不再提醒";
}
