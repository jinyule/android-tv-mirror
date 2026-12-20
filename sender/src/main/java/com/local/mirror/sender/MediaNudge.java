package com.local.mirror.sender;

import android.view.KeyEvent;

/**
 * A34（用户 12-20 选定）：整屏投时「开始采集前就在播的 App」采不到声音（DAY-audio-silent，OriginOS 实测要暂停再继续
 * 才会被采到），镜投自动帮用户按一下「暂停 / 播放」，没把握时交给用户自己按。
 * <ul>
 * <li>媒体键发给系统认定的「当前媒体会话」，不一定是正在出声的 App：先只发 {@link KeyEvent#KEYCODE_MEDIA_PAUSE}，
 * 限定时间内看到「在播的播放器」确实变少了，才发 {@link KeyEvent#KEYCODE_MEDIA_PLAY}。不用 PLAY_PAUSE 切换键。</li>
 * <li>暂停没让任何播放器停下：不发播放（不确定键落到了谁，避免把本来暂停着的 App 播起来），请用户自己暂停再播放。</li>
 * <li>发了播放，但 {@link #PLAY_WAIT_MS} 内在播个数没回到暂停前：请用户点一下播放。</li>
 * <li>每次投屏会话最多自动处理 {@link #MAX_PER_SESSION} 次；用完后再静音，请用户自己暂停再播放（只提示一次）。</li>
 * </ul>
 * 本类不依赖 Android 运行时（键码只是常量），可以在 JVM 上单测；所有方法在同一个线程（{@link Env#postDelayed} 的线程）上调用。
 */
final class MediaNudge {
    private static final String TAG = "镜投.音频";

    interface Env {
        /** 此刻在播的媒体播放器个数（会被采集的用途：媒体 / 游戏 / 未知）。 */
        int playingCount();

        /** 发一次媒体键（按下 + 抬起）。 */
        void sendKey(int keyCode);

        void postDelayed(Runnable r, long delayMs);

        /** 给用户的轻提示（不弹窗）。 */
        void hint(String text);
    }

    static final int MAX_PER_SESSION = 2;
    /** 发键后每隔多久看一次播放器个数。 */
    static final long POLL_MS = 100;
    /** 发暂停后最多等多久看到播放器停下。 */
    static final long PAUSE_WAIT_MS = 1500;
    /** 看到停下后隔多久发播放（让 App 的暂停走完）。 */
    static final long PLAY_DELAY_MS = 300;
    /** 发播放后最多等多久看到播放器恢复。 */
    static final long PLAY_WAIT_MS = 2000;
    /** 整个「暂停 → 播放 → 确认」最长耗时（会话结束后监听要留到这之后再撤）。 */
    static final long MAX_DURATION_MS = PAUSE_WAIT_MS + PLAY_DELAY_MS + PLAY_WAIT_MS + POLL_MS;

    enum Result { STARTED, BUSY, NOTHING_PLAYING, HANDED_TO_USER, DONE }

    private final Env env;
    private int used;
    private boolean busy;
    private boolean limitHinted;
    private int playsSent;
    private int recovered;
    private int hints;

    MediaNudge(Env env) {
        this.env = env;
    }

    /** 采集持续静音而有媒体在播时调用（每段静音一次）。 */
    Result trigger() {
        if (busy) return Result.BUSY;
        if (used >= MAX_PER_SESSION) {
            if (limitHinted) return Result.DONE;
            limitHinted = true;
            Log.i(TAG, "自动暂停 / 播放已用完 " + MAX_PER_SESSION + " 次，仍没有声音，请用户自己暂停再播放");
            hint(Copy.P_AUDIO_SILENT_PAUSE_PLAY);
            return Result.HANDED_TO_USER;
        }
        int before = env.playingCount();
        if (before <= 0) return Result.NOTHING_PLAYING;
        used++;
        busy = true;
        Log.i(TAG, "自动暂停 / 播放（第 " + used + " 次）：先发暂停，在播 " + before + " 个");
        env.sendKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
        waitPaused(before, 0);
        return Result.STARTED;
    }

    private void waitPaused(int before, long waited) {
        env.postDelayed(() -> {
            long now = waited + POLL_MS;
            int n = env.playingCount();
            if (n < before) {
                Log.i(TAG, "暂停生效（在播 " + before + " → " + n + " 个），" + PLAY_DELAY_MS + "ms 后发播放");
                env.postDelayed(() -> {
                    env.sendKey(KeyEvent.KEYCODE_MEDIA_PLAY);
                    playsSent++;
                    waitResumed(before, 0);
                }, PLAY_DELAY_MS);
            } else if (now >= PAUSE_WAIT_MS) {
                Log.i(TAG, "暂停没让任何播放器停下（在播仍是 " + n + " 个），不发播放，请用户自己暂停再播放");
                busy = false;
                hint(Copy.P_AUDIO_SILENT_PAUSE_PLAY);
            } else {
                waitPaused(before, now);
            }
        }, POLL_MS);
    }

    private void waitResumed(int before, long waited) {
        env.postDelayed(() -> {
            long now = waited + POLL_MS;
            int n = env.playingCount();
            if (n >= before) {
                Log.i(TAG, "已自动暂停再播放，在播恢复到 " + n + " 个");
                recovered++;
                busy = false;
            } else if (now >= PLAY_WAIT_MS) {
                Log.i(TAG, "发了播放但没恢复（在播 " + n + " 个，暂停前 " + before + " 个），请用户点一下播放");
                busy = false;
                hint(Copy.P_AUDIO_SILENT_TAP_PLAY);
            } else {
                waitResumed(before, now);
            }
        }, POLL_MS);
    }

    private void hint(String text) {
        hints++;
        env.hint(text);
    }

    int used() {
        return used;
    }

    int playsSent() {
        return playsSent;
    }

    int recovered() {
        return recovered;
    }

    int hints() {
        return hints;
    }
}
