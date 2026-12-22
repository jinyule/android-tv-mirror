package com.jinyule.mirror.sender.vd;

import android.view.KeyEvent;

/**
 * 单独投的媒体键怎么发（BEHAVIOR-SPEC 第 57 节）。目标 App 有媒体会话时直接发给那个会话；没有时，往虚拟屏注入的媒体键
 * App 自己不处理就会被系统转给「最近放过声音」的 App（PhoneFallbackEventHandler），可能把手机后台停着的另一个叫起来放。
 */
final class MediaKeyRoute {
    private MediaKeyRoute() {
    }

    static boolean isMediaKey(int key) {
        return key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || key == KeyEvent.KEYCODE_MEDIA_PAUSE
                || key == KeyEvent.KEYCODE_MEDIA_PLAY;
    }

    /** 没能发给目标 App 的会话时，能不能改成注入到虚拟屏：会让人开始播放的键不行，暂停和别的键照旧。 */
    static boolean mayInject(int key) {
        return key != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && key != KeyEvent.KEYCODE_MEDIA_PLAY;
    }
}
