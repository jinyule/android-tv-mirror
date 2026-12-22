package com.jinyule.mirror.sender;

/** 电视自带的播放功能卡住了、投不了（BEHAVIOR-SPEC 第 58 节）的文案，和电视等待页上说的一样。 */
final class CopyTvStuck {
    private CopyTvStuck() {
    }

    static final String TS_EB = "电视要重新开机";
    static final String TS_T = "电视自带的播放功能卡住了，现在投不了";
    static final String TS_B = "把电视关机，拔掉电源等 10 秒，再开机就好。和手机、网络没关系，手机上不用改什么。";
    /** 切换电视时轻提示里括号内的短说法。 */
    static final String TS_SHORT = "它的播放功能卡住了，要关机、拔电源再开";
}
