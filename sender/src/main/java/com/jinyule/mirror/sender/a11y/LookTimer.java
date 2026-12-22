package com.jinyule.mirror.sender.a11y;

/**
 * 「下一次什么时候看设置窗口」（纯计数，JVM 单测见 LookTimerTest）。窗口内容一变，就等它安静 {@link #QUIET_MS} 再看；
 * 但有的页面一直在变（荣耀 MagicOS 8 的开发人员选项页每约 100 ms 报一次内容变化，停不下来），所以最多比原定时间晚
 * {@link #MAX_DEFER_MS}，到点一定看，不会被事件一直往后推。
 */
final class LookTimer {
    static final long QUIET_MS = 150;
    static final long MAX_DEFER_MS = 600;

    private long latest;

    /** 定好 {@code ms} 后看；返回要等多久。 */
    long schedule(long now, long ms) {
        latest = now + ms + MAX_DEFER_MS;
        return ms;
    }

    /** 窗口有变化：返回从现在起再等多久看。 */
    long onEvent(long now) {
        return Math.max(0, Math.min(QUIET_MS, latest - now));
    }
}
