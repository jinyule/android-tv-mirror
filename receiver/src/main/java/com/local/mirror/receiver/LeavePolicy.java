package com.local.mirror.receiver;

/**
 * 离开播放页就结束投屏（DESIGN 第 7 节）的判定，纯逻辑：
 * - 播放页 onStop：自己回等待页、Activity 重建、没有会话时什么都不做；屏保盖上来时不断开，改为定时盯着（WATCH）；其余结束投屏（EXIT）。
 * - 盯着期间（每 {@link #WATCH_INTERVAL_MS}）：播放页回到前台或会话已结束就不用再盯；屏保还在就继续盯；
 *   屏保不在了、播放页也没回来（例如在屏保里按主页键去了别处），结束投屏（Fable 复检 N6）。
 */
final class LeavePolicy {
    enum Action { NONE, EXIT, WATCH }

    static final long WATCH_INTERVAL_MS = 5000;

    private LeavePolicy() {}

    static Action onStop(boolean leaving, boolean changingConfig, boolean hasSession, String screenSaver) {
        if (leaving || changingConfig || !hasSession) return Action.NONE;
        return screenSaver != null ? Action.WATCH : Action.EXIT;
    }

    static Action onWatchTick(boolean playerStarted, boolean hasSession, String screenSaver) {
        if (playerStarted || !hasSession) return Action.NONE;
        return screenSaver != null ? Action.WATCH : Action.EXIT;
    }
}
