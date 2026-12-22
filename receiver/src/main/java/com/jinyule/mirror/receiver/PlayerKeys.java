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
        /** 不归播放页处理（音量等），交给系统。 */
        PASS,
        /** 吞掉，不做任何事（首帧前的确认 / 左右 / 下）。 */
        IGNORE,
        /** 结束卡上按键：立即回等待页（A14）。 */
        DISMISS_END_CARD,
        /** 换手机提示上按确认：允许切换（A5）。 */
        APPROVE_TAKEOVER,
        /** 换手机提示上按返回：拒绝这台手机（A5）。 */
        DENY_TAKEOVER,
        /** 换手机提示在时按其他键：无效 + 一句「先处理换手机请求」（A5）。 */
        TAKEOVER_BLOCKED,
        /** 首帧前按返回：取消这次投屏（BYE user，A11）。 */
        CANCEL_SESSION,
        /** 统计切到下一档（A3）：关 → 简要 → 详细 → 关。 */
        CYCLE_STATS,
        /** 只关统计（A1）。 */
        CLOSE_STATS,
        /** 切模式（A9）。 */
        TOGGLE_MODE,
        /** 断流时切模式：立即说明，不发 MODE（A9 c）。 */
        MODE_BLOCKED,
        FIT_PREV,
        FIT_NEXT,
        /** 断流时切填充：立即说明，不发 VIEW（A8 规格补充）。 */
        FIT_BLOCKED,
        /** 下键：再看一次按键提示条（A4）。 */
        SHOW_KEY_HINT,
        /** 断开：BYE user → 结束卡 → 等待页（A1 / A14）。 */
        DISCONNECT
    }

    /** 判定用的播放页状态（由 {@link PlayerModel} 给出）。 */
    static final class State {
        boolean endCard;
        boolean takeoverPrompt;
        boolean beforeFirstFrame;
        boolean statsOn;
        boolean stalled;

        State endCard(boolean v) {
            endCard = v;
            return this;
        }

        State takeoverPrompt(boolean v) {
            takeoverPrompt = v;
            return this;
        }

        State beforeFirstFrame(boolean v) {
            beforeFirstFrame = v;
            return this;
        }

        State statsOn(boolean v) {
            statsOn = v;
            return this;
        }

        State stalled(boolean v) {
            stalled = v;
            return this;
        }
    }

    private PlayerKeys() {}

    /**
     * 「离开当前页」的系统键：主页、信源（创维机身按键有）、设置（{@code KEYCODE_SETTINGS}，原装遥控器没有，齿轮键是菜单 82）。
     * 酷开 / 创维 Android 5.0 先把它们交给前台应用、应用不处理才由系统处理（回主页、切信源…），所以页面一律不消费（第 36 轮）：
     * 播放页、等待页本来就归 {@link Key#OTHER} 交给系统；二维码页放行（{@code QrPairActivity.passToSystem}）；
     * 等待页变暗时也不吞，其中主页键还不先叫醒（{@link WaitingAwake#onKey}，第 37、39 轮）。
     */
    static boolean leavesPage(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_TV_INPUT:
            case KeyEvent.KEYCODE_SETTINGS:
                return true;
            default:
                return false;
        }
    }

    static Key classify(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                return Key.CONFIRM;
            case KeyEvent.KEYCODE_MENU:
                return Key.MENU;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return Key.LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return Key.RIGHT;
            case KeyEvent.KEYCODE_DPAD_UP:
                return Key.UP;
            case KeyEvent.KEYCODE_INFO:
                return Key.INFO;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return Key.DOWN;
            case KeyEvent.KEYCODE_BACK:
                return Key.BACK;
            default:
                return Key.OTHER;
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
        // 3. 首帧前过渡页：上 / 信息照常开统计；返回先关统计、再取消；其余无效（规格补充，用户已接受）
        if (st.beforeFirstFrame) {
            switch (k) {
                case UP:
                case INFO:
                    return Action.CYCLE_STATS;
                case BACK:
                    return st.statsOn ? Action.CLOSE_STATS : Action.CANCEL_SESSION;
                default:
                    return Action.IGNORE;
            }
        }
        // 4 / 5. 有统计浮层 / 普通播放：只有返回键不同（A1）；断流时确认 / 菜单 / 左右直接说明（A9 c、A8）
        switch (k) {
            case CONFIRM:
            case MENU:
                return st.stalled ? Action.MODE_BLOCKED : Action.TOGGLE_MODE;
            case LEFT:
                return st.stalled ? Action.FIT_BLOCKED : Action.FIT_PREV;
            case RIGHT:
                return st.stalled ? Action.FIT_BLOCKED : Action.FIT_NEXT;
            case UP:
            case INFO:
                return Action.CYCLE_STATS;
            case DOWN:
                return Action.SHOW_KEY_HINT;
            case BACK:
                return st.statsOn ? Action.CLOSE_STATS : Action.DISCONNECT;
            default:
                return Action.PASS;
        }
    }

    /**
     * 检视 M2：屏幕上画着的换手机提示和实际的提示轮次对不上时，指向提示的键（确认 / 返回）只用来收掉过时的画面，
     * 不执行任何动作——否则提示刚到期还在淡出时按返回会断开正在投的手机，或新一轮提示还没画出来时按键落到看不见的提示上。
     *
     * @param liveVisible 提示此刻是否有效（{@link TakeoverPolicy#promptVisible}）
     * @param liveCycle   有效提示的轮次
     * @param drawnCycle  最近一次画出来的提示轮次；-1 表示最近一次画面上没有提示
     * @param onScreen    提示的长条 / 角卡此刻还在屏幕上（含 150 ms 淡出）
     */
    static boolean staleTakeoverKey(Key k, boolean liveVisible, int liveCycle, int drawnCycle, boolean onScreen) {
        if (k != Key.CONFIRM && k != Key.BACK) return false;
        if (liveVisible) return drawnCycle != liveCycle;
        return onScreen;
    }
}
