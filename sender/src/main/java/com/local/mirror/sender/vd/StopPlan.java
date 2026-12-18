package com.local.mirror.sender.vd;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 停止虚拟屏投屏的步骤顺序（WP-V-design.md 第 6 节），纯逻辑。
 *
 * <p>调研实测：撤销 AudioPolicy 时正在播放的音轨会落回手机扬声器。所以「结束投屏」要先暂停、再销毁虚拟屏
 * （DESTROY_CONTENT_ON_REMOVAL 会结束上面的 Activity）、最后才撤销音频策略；「移回手机继续看」则先移任务、
 * 再撤销策略（这时声音本来就该回到手机）、最后释放虚拟屏。
 */
public final class StopPlan {
    public enum Step {
        /** 往虚拟屏注入 MEDIA_PAUSE。 */
        PAUSE_MEDIA,
        /** 等一会儿让播放器真的停下（{@link #SETTLE_MS}）。 */
        SETTLE,
        /** 把虚拟屏上的任务移回主屏。 */
        MOVE_TO_PHONE,
        /** 撤销音频策略、关管道。 */
        STOP_AUDIO,
        /** 释放虚拟屏。 */
        RELEASE_DISPLAY
    }

    public static final long SETTLE_MS = 300;

    private StopPlan() {
    }

    /**
     * @param moveToPhone 用户选「在手机上继续看」
     * @param hasDisplay  虚拟屏还在
     * @param audioOn     音频策略还在
     * @param appStarted  虚拟屏上启动过 App
     * @param appOnPhone  App 已经在手机上
     */
    public static List<Step> plan(boolean moveToPhone, boolean hasDisplay, boolean audioOn, boolean appStarted,
                                  boolean appOnPhone) {
        List<Step> s = new ArrayList<>();
        if (!hasDisplay) {
            // 虚拟屏已经没了（服务重启、系统回收）：只剩收尾音频
            if (audioOn) s.add(Step.STOP_AUDIO);
            return Collections.unmodifiableList(s);
        }
        boolean appOnDisplay = appStarted && !appOnPhone;
        if (moveToPhone && appOnDisplay) {
            s.add(Step.MOVE_TO_PHONE);
            if (audioOn) s.add(Step.STOP_AUDIO);
            s.add(Step.RELEASE_DISPLAY);
            return Collections.unmodifiableList(s);
        }
        if (appOnDisplay) {
            s.add(Step.PAUSE_MEDIA);
            s.add(Step.SETTLE);
        }
        s.add(Step.RELEASE_DISPLAY);
        if (audioOn) {
            // 销毁 Activity 后再等一下，让后台播放服务（如 B 站的后台播放）也有机会停，再撤销策略
            if (appOnDisplay) s.add(Step.SETTLE);
            s.add(Step.STOP_AUDIO);
        }
        return Collections.unmodifiableList(s);
    }
}
