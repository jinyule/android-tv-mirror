package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.KeyEvent;

import org.junit.Test;

/** 单独投时 App 没有媒体会话：会让人开始播放的键不能注入到虚拟屏（BEHAVIOR-SPEC 第 57 节）。 */
public class MediaKeyRouteTest {
    @Test
    public void playKeysAreNeverInjected() {
        assertFalse(MediaKeyRoute.mayInject(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
        assertFalse(MediaKeyRoute.mayInject(KeyEvent.KEYCODE_MEDIA_PLAY));
        assertTrue(MediaKeyRoute.mayInject(KeyEvent.KEYCODE_MEDIA_PAUSE));
        assertTrue(MediaKeyRoute.mayInject(KeyEvent.KEYCODE_BACK));
        assertTrue(MediaKeyRoute.isMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
        assertFalse(MediaKeyRoute.isMediaKey(KeyEvent.KEYCODE_BACK));
    }
}
