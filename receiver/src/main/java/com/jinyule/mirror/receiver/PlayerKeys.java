package com.jinyule.mirror.receiver;

import android.view.KeyEvent;

/**
 * 播放页按键判定（BEHAVIOR-SPEC §1.2 按键总表，合成 A1、A4、A5、A9、A10、A11、A14），纯逻辑。
 * 任一时刻按从上到下的优先级只落在一个状态里：结束卡 → 换手机提示 → 首帧前过渡页 → 有统计浮层 → 普通播放。
 * 长按连发（repeatCount != 0）由调用方先过滤（只认第一次按下）。
 */
final class PlayerKeys {
    enum Key { CONFIRM, MENU, LEFT, RIGHT, UP, INFO, DOWN, BACK, OTHER }

    enum Action {
        PASS, IGNORE, DISMISS_END_CARD,
        APPROVE_TAKEOVER, DENY_TAKEOVER, TAKEOVER_BLOCKED,
        CANCEL_SESSION, CYCLE_STATS, CLOSE_STATS,
        TOGGLE_MODE, MODE_BLOCKED, FIT_PREV, FIT_NEXT, FIT_BLOCKED,
        SHOW_KEY_HINT, DISCONNECT
    }

    /** 判定用的播放页状态（由 {@link PlayerModel} 给出）。 */
    static final class State {
        boolean endCard, takeoverPrompt, beforeFirstFrame, statsOn, stalled;

        State endCard(boolean v) { endCard = v; return this; }
        State takeoverPrompt(boolean v) { takeoverPrompt = v; return this; }
        State beforeFirstFrame(boolean v) { beforeFirstFrame = v; return this; }
        State statsOn(boolean v) { statsOn = v; return this; }
        State stalled(boolean v) { stalled = v; return this; }
    }

    private PlayerKeys() {}

    /** 创维先把系统键交给前台应用，必须放行。齿轮键是 MENU（82），不属于 SETTINGS。 */
    static boolean leavesPage(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_HOME || keyCode == KeyEvent.KEYCODE_TV_INPUT
                || keyCode == KeyEvent.KEYCODE_SETTINGS;
    }

    static Key classify(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return Key.CONFIRM;
            case KeyEvent.KEYCODE_MENU: return Key.MENU;
            case KeyEvent.KEYCODE_DPAD_LEFT: return Key.LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return Key.RIGHT;
            case KeyEvent.KEYCODE_DPAD_UP: return Key.UP;
            case KeyEvent.KEYCODE_INFO: return Key.INFO;
            case KeyEvent.KEYCODE_DPAD_DOWN: return Key.DOWN;
            case KeyEvent.KEYCODE_BACK: return Key.BACK;
            default: return Key.OTHER;
        }
    }

    static Action decide(Key k, State st) {
        if (k == Key.OTHER) return Action.PASS;
        // 1. 结束卡：任意键（主页除外，系统处理）立即回等待页
        if (st.endCard) return Action.DISMISS_END_CARD;
        // 2. 换手机提示（含缩到角落）：只认确认 / 返回
        if (st.takeoverPrompt) {
            if (k == Key.CONFIRM) return Action.APPROVE_TAKEOVER;
            if (k == Key.BACK) return Action.DENY_TAKEOVER;
            return Action.TAKEOVER_BLOCKED;
        }
        // 首帧前也可看统计；返回先关统计，再取消或断开。
        if (k == Key.UP || k == Key.INFO) return Action.CYCLE_STATS;
        if (k == Key.BACK) {
            if (st.statsOn) return Action.CLOSE_STATS;
            return st.beforeFirstFrame ? Action.CANCEL_SESSION : Action.DISCONNECT;
        }
        if (st.beforeFirstFrame) return Action.IGNORE;
        // 断流时只说明，不发送 MODE 或 VIEW。
        switch (k) {
            case CONFIRM:
            case MENU: return st.stalled ? Action.MODE_BLOCKED : Action.TOGGLE_MODE;
            case LEFT: return st.stalled ? Action.FIT_BLOCKED : Action.FIT_PREV;
            case RIGHT: return st.stalled ? Action.FIT_BLOCKED : Action.FIT_NEXT;
            case DOWN: return Action.SHOW_KEY_HINT;
            default: return Action.PASS;
        }
    }

    /** M2 确认/返回只对当前轮次生效。旧提示淡出中或新提示尚未画出时吃掉该键，防止误断开。 */
    static boolean staleTakeoverKey(Key k, boolean liveVisible, int liveCycle, int drawnCycle, boolean onScreen) {
        if (k != Key.CONFIRM && k != Key.BACK) return false;
        if (liveVisible) return drawnCycle != liveCycle;
        return onScreen;
    }
}
