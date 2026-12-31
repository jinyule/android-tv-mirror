package com.jinyule.mirror.sender.vd;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 撤销音频策略会让声音回到手机。继续看时先把任务移回前台；停止时先暂停并停放到手机后台，
 * 避免释放虚拟屏时销毁页面。释放后再等一次，让后台播放器停下（WP-V-design.md 第 6 节）。
 */
public final class StopPlan {
    public enum Step { PAUSE_MEDIA, SETTLE, MOVE_TO_PHONE, PARK_ON_PHONE, STOP_AUDIO, RELEASE_DISPLAY }
    public static final long SETTLE_MS = 300;

    private StopPlan() {}

    public static List<Step> plan(boolean moveToPhone, boolean hasDisplay, boolean audioOn, boolean appStarted,
                                  boolean appOnPhone) {
        List<Step> s = new ArrayList<>();
        boolean appOnDisplay = hasDisplay && appStarted && !appOnPhone;
        if (moveToPhone && appOnDisplay) {
            s.add(Step.MOVE_TO_PHONE);
            if (audioOn) s.add(Step.STOP_AUDIO);
            s.add(Step.RELEASE_DISPLAY);
        } else {
            if (appOnDisplay) {
                s.add(Step.PAUSE_MEDIA);
                s.add(Step.SETTLE);
                s.add(Step.PARK_ON_PHONE);
            }
            if (hasDisplay) s.add(Step.RELEASE_DISPLAY);
            if (audioOn && appOnDisplay) s.add(Step.SETTLE);
            if (audioOn) s.add(Step.STOP_AUDIO);
        }
        return Collections.unmodifiableList(s);
    }
}
