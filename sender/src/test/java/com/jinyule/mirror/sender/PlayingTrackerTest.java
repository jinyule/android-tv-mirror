package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;

/** 认播放器只靠编号（BEHAVIOR-SPEC 第 57 节）。文字格式取自 AOSP 各版本的 AudioPlaybackConfiguration.toString。 */
public class PlayingTrackerTest {
    @Test
    public void samePlayerIsRecognisedAcrossDeviceAndStateChanges() {
        Object a13 = PlayingTracker.key("AudioPlaybackConfiguration piid:879 deviceId:0 type:unknown player type"
                + " u/pid:-1/-1 state:started attr:AudioAttributes: usage=USAGE_MEDIA sessionId:0", new Object());
        Object a13b = PlayingTracker.key("AudioPlaybackConfiguration piid:879 deviceId:3 type:unknown player type"
                + " u/pid:-1/-1 state:started attr:AudioAttributes: usage=USAGE_MEDIA sessionId:0", new Object());
        Object a16 = PlayingTracker.key("AudioPlaybackConfiguration piid:5095 deviceIds:[] type:unknown player type"
                + " u/pid:-1/-1 state:started", new Object());
        assertEquals(a13, a13b);
        assertNotEquals(a13, a16);
    }

    @Test
    public void withoutIdFallsBackToTheObject() {
        Object config = new Object();
        assertEquals(config, PlayingTracker.key("android.media.AudioPlaybackConfiguration@1f", config));
        assertTrue(PlayingTracker.keys(null).isEmpty());
        assertTrue(PlayingTracker.keys(Collections.emptyList()).isEmpty());
    }
}
