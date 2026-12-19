package com.local.mirror.receiver;

/**
 * 等待页限时保持亮屏（BEHAVIOR-SPEC A16「屏保」第 9 轮，dev-verify-5-user C10）：纯逻辑，时间由调用方给（单调时钟）。
 * <p>
 * 酷开屏保是一个普通的全屏 Activity，盖上来后会吞掉确认键，只认返回键。等待页显示后先保持亮屏
 * {@link #KEEP_MS}，期间有遥控器按键、网络变化、会话 / 监听事件就重新计时；超时后放开，让屏保照常出现
 * （防烧屏、省电）。页面不可见时立即放开。播放页自己一直保持亮屏，不归这里管。
 */
final class WaitingAwake {
    /** 等待页保持亮屏的时长：最后一次事件之后 10 分钟。 */
    static final long KEEP_MS = 10 * 60 * 1000L;

    private boolean visible;
    private long until;

    /** 等待页显示出来（onResume）：开始计时。 */
    void onVisible(long now) {
        visible = true;
        until = now + KEEP_MS;
    }

    /** 等待页不可见了（onPause）：立即放开。 */
    void onHidden() {
        visible = false;
        until = 0;
    }

    /**
     * 有遥控器按键、网络变化、会话 / 监听事件：页面可见时重新计时（已经超时放开的也重新亮起来，
     * 能收到按键说明屏保没盖着）。页面不可见时不管。
     */
    void onActivity(long now) {
        if (visible) until = now + KEEP_MS;
    }

    /** 现在该不该保持亮屏。 */
    boolean keepOn(long now) {
        return visible && now < until;
    }

    /** 离放开还有多少毫秒；不该保持亮屏时为 0。 */
    long msLeft(long now) {
        return keepOn(now) ? until - now : 0;
    }
}
