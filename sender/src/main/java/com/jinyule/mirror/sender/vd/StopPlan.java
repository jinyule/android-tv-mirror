package com.jinyule.mirror.sender.vd;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 停止虚拟屏投屏的步骤顺序（WP-V-design.md 第 6 节），纯逻辑。
 *
 * <p>调研实测：撤销 AudioPolicy 时正在播放的音轨会落回手机扬声器。所以「结束投屏」要先暂停、再把任务退到手机后台、
 * 再释放虚拟屏、最后才撤销音频策略；「移回手机继续看」则先移任务（到手机前台）、再撤销策略（这时声音本来就该回到
 * 手机）、最后释放虚拟屏。
 *
 * <p>用户 12-20 走查：停止投屏后再投，App 从首页重新开始。原因是旧做法直接释放虚拟屏，DESTROY_CONTENT_ON_REMOVAL
 * 把上面的页面整个销毁了。现在停止时先 {@link Step#PARK_ON_PHONE}：任务移回手机主屏、恢复手机原来的前台（不抢前台），
 * 下次再投同一个 App 时把这个任务移回新虚拟屏，接着原来的页面。
 */
public final class StopPlan {
    public enum Step {
        /** 往虚拟屏注入 MEDIA_PAUSE。 */
        PAUSE_MEDIA,
        /** 等一会儿让播放器真的停下（{@link #SETTLE_MS}）。 */
        SETTLE,
        /** 把虚拟屏上的任务移回主屏（到前台，用户在手机上接着看）。 */
        MOVE_TO_PHONE,
        /** 把虚拟屏上的任务移回主屏后台：手机原来的前台不变，任务保留（最近任务里能看到，下次再投接着用）。 */
        PARK_ON_PHONE,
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
            s.add(Step.PARK_ON_PHONE);
        }
        s.add(Step.RELEASE_DISPLAY);
        if (audioOn) {
            // 释放虚拟屏后再等一下，让后台播放服务（如 B 站的后台播放）也有机会停，再撤销策略
            if (appOnDisplay) s.add(Step.SETTLE);
            s.add(Step.STOP_AUDIO);
        }
        return Collections.unmodifiableList(s);
    }
}
