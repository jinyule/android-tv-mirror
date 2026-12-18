package com.local.mirror.receiver;

/**
 * 离开播放页就结束投屏（DESIGN 第 7 节）的判定，纯逻辑：
 * - 播放页 onStop：自己回等待页、Activity 重建、没有会话时什么都不做；屏保盖上来时不断开，改为定时盯着（WATCH）；其余结束投屏（EXIT）。
 * - 盯着期间（每 {@link #WATCH_INTERVAL_MS}）：播放页回到前台或会话已结束就不用再盯；屏保还在就继续盯；
 *   屏保不在了、播放页也没回来（例如在屏保里按主页键去了别处），结束投屏（Fable 复检 N6）。
 */
final class LeavePolicy {
    enum Action {
        NONE, EXIT, WATCH,
        /** 结束卡显示期间离开（n5 + m3）：A15 照样把等待中的手机记为拒绝，然后直接关页面、不回等待页。 */
        CLOSE_END_CARD
    }

    /** 播放页要回等待页时（结束卡到点、按键撤卡、会话结束）的判定（A14 M4）。 */
    enum GoWaiting {
        /** 已经在离开了，什么都不做。 */
        SKIP,
        /** 已经有新会话：留在播放页按新会话走。 */
        STAY,
        GO
    }

    static final long WATCH_INTERVAL_MS = 5000;

    private LeavePolicy() {}

    /** 带结束卡状态的 onStop 判定：结束卡期间（没有会话）离开 → {@link Action#CLOSE_END_CARD}。 */
    static Action onStop(boolean leaving, boolean changingConfig, boolean endCard, boolean hasSession, String screenSaver) {
        if (endCard && !leaving && !changingConfig) return Action.CLOSE_END_CARD;
        return onStop(leaving, changingConfig, hasSession, screenSaver);
    }

    static GoWaiting goWaiting(boolean leaving, boolean liveSession) {
        if (leaving) return GoWaiting.SKIP;
        return liveSession ? GoWaiting.STAY : GoWaiting.GO;
    }

    static Action onStop(boolean leaving, boolean changingConfig, boolean hasSession, String screenSaver) {
        if (leaving || changingConfig || !hasSession) return Action.NONE;
        return screenSaver != null ? Action.WATCH : Action.EXIT;
    }

    static Action onWatchTick(boolean playerStarted, boolean hasSession, String screenSaver) {
        if (playerStarted || !hasSession) return Action.NONE;
        return screenSaver != null ? Action.WATCH : Action.EXIT;
    }
}
