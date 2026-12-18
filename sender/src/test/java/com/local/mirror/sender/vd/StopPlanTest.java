package com.local.mirror.sender.vd;

import static com.local.mirror.sender.vd.StopPlan.Step.MOVE_TO_PHONE;
import static com.local.mirror.sender.vd.StopPlan.Step.PAUSE_MEDIA;
import static com.local.mirror.sender.vd.StopPlan.Step.RELEASE_DISPLAY;
import static com.local.mirror.sender.vd.StopPlan.Step.SETTLE;
import static com.local.mirror.sender.vd.StopPlan.Step.STOP_AUDIO;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class StopPlanTest {
    @Test
    public void endCastPausesBeforeReleasingAndUnregistersAudioLast() {
        List<StopPlan.Step> p = StopPlan.plan(false, true, true, true, false);
        assertEquals(Arrays.asList(PAUSE_MEDIA, SETTLE, RELEASE_DISPLAY, SETTLE, STOP_AUDIO), p);
        // 调研实测的坑：撤销策略时还在播的音轨会落回扬声器 → 撤销必须在暂停和销毁之后
        assertTrue(p.indexOf(STOP_AUDIO) > p.indexOf(RELEASE_DISPLAY));
        assertTrue(p.indexOf(PAUSE_MEDIA) < p.indexOf(RELEASE_DISPLAY));
    }

    @Test
    public void moveToPhoneMovesFirstThenAudioThenRelease() {
        assertEquals(Arrays.asList(MOVE_TO_PHONE, STOP_AUDIO, RELEASE_DISPLAY), StopPlan.plan(true, true, true, true, false));
        assertEquals(Arrays.asList(MOVE_TO_PHONE, RELEASE_DISPLAY), StopPlan.plan(true, true, false, true, false));
    }

    @Test
    public void moveToPhoneWithoutAppJustEnds() {
        assertEquals(Arrays.asList(RELEASE_DISPLAY, STOP_AUDIO), StopPlan.plan(true, true, true, false, false));
    }

    @Test
    public void noAudio() {
        assertEquals(Arrays.asList(PAUSE_MEDIA, SETTLE, RELEASE_DISPLAY), StopPlan.plan(false, true, false, true, false));
    }

    @Test
    public void displayAlreadyGone() {
        assertEquals(Arrays.asList(STOP_AUDIO), StopPlan.plan(false, false, true, true, false));
        assertTrue(StopPlan.plan(true, false, false, true, false).isEmpty());
    }

    /** 检视 M3 / V27：App 已在手机上时不发暂停（不能暂停用户正在手机上看的 App），也不再移动它。 */
    @Test
    public void appOnPhoneIsNeitherPausedNorMoved() {
        assertEquals(Arrays.asList(RELEASE_DISPLAY), StopPlan.plan(false, true, false, true, true));
        assertEquals(Arrays.asList(RELEASE_DISPLAY, STOP_AUDIO), StopPlan.plan(false, true, true, true, true));
        assertEquals(Arrays.asList(RELEASE_DISPLAY), StopPlan.plan(true, true, false, true, true));
    }
}
