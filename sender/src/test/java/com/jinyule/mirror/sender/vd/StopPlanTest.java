package com.jinyule.mirror.sender.vd;

import static com.jinyule.mirror.sender.vd.StopPlan.Step.MOVE_TO_PHONE;
import static com.jinyule.mirror.sender.vd.StopPlan.Step.PARK_ON_PHONE;
import static com.jinyule.mirror.sender.vd.StopPlan.Step.PAUSE_MEDIA;
import static com.jinyule.mirror.sender.vd.StopPlan.Step.RELEASE_DISPLAY;
import static com.jinyule.mirror.sender.vd.StopPlan.Step.SETTLE;
import static com.jinyule.mirror.sender.vd.StopPlan.Step.STOP_AUDIO;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class StopPlanTest {
    @Test
    public void endCastPausesBeforeReleasingAndUnregistersAudioLast() {
        List<StopPlan.Step> p = StopPlan.plan(false, true, true, true, false);
        assertEquals(Arrays.asList(PAUSE_MEDIA, SETTLE, PARK_ON_PHONE, RELEASE_DISPLAY, SETTLE, STOP_AUDIO), p);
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
        assertEquals(Arrays.asList(PAUSE_MEDIA, SETTLE, PARK_ON_PHONE, RELEASE_DISPLAY),
                StopPlan.plan(false, true, false, true, false));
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

    /**
     * 用户 12-20 反馈：停止投屏后再投，App 从首页重新开始。停止时要先暂停、再把任务退到手机后台（保留任务），
     * 最后才释放虚拟屏（DESTROY_CONTENT_ON_REMOVAL 只会销毁还留在虚拟屏上的任务）。
     */
    @Test
    public void stopKeepsTaskByParkingItOnPhoneBeforeRelease() {
        List<StopPlan.Step> p = StopPlan.plan(false, true, true, true, false);
        assertTrue(p.contains(PARK_ON_PHONE));
        assertTrue("先暂停再移：" + p, p.indexOf(PAUSE_MEDIA) < p.indexOf(PARK_ON_PHONE));
        assertTrue("移走之后才释放虚拟屏：" + p, p.indexOf(PARK_ON_PHONE) < p.indexOf(RELEASE_DISPLAY));
        // 退到后台不是移回前台：不抢手机前台
        assertTrue(!p.contains(MOVE_TO_PHONE));
        // 没启动过 App、App 已在手机上、移回手机前台：都不退后台
        assertTrue(!StopPlan.plan(false, true, true, false, false).contains(PARK_ON_PHONE));
        assertTrue(!StopPlan.plan(false, true, true, true, true).contains(PARK_ON_PHONE));
        assertTrue(!StopPlan.plan(true, true, true, true, false).contains(PARK_ON_PHONE));
    }
}
