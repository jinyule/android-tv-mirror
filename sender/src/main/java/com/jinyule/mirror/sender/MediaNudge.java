package com.jinyule.mirror.sender;

import android.view.KeyEvent;

import java.util.HashSet;
import java.util.Set;

/**
 * A34（用户 12-20 选定）：整屏投时「开始采集前就在播的 App」采不到声音（DAY-audio-silent，OriginOS 实测要暂停再继续
 * 才会被采到），镜投自动帮用户按一下「暂停 / 播放」，没把握时交给用户自己按。
 *
 * <p>媒体键由系统交给「最近放过声音、而且有媒体会话」的 App，不一定是正在出声的那个；普通 App 查不到键落到了谁。
 * 所以宁可少帮一次，也不能把后台停着的 App 叫醒（BEHAVIOR-SPEC 第 57 节，12-22 真机出过一次）：
 * <ul>
 * <li>先只发 {@link KeyEvent#KEYCODE_MEDIA_PAUSE}，不用 PLAY_PAUSE 切换键。原来在播的播放器在 {@link #PROMPT_MS} 内停下，
 * 才当作是这个键停的；停得更晚分不清是不是它自己放完了，不发播放。</li>
 * <li>要发播放时再看一眼：已经有播放器在播（换了下一段，或自己又播了）、投屏已经结束，都不发。</li>
 * <li>发了 {@link KeyEvent#KEYCODE_MEDIA_PLAY} 后盯着：起来的不是原来那个播放器，马上再发暂停；{@link #PLAY_WAIT_MS}
 * 内谁也没起来，也补一次暂停把播放键撤回来，免得哪个 App 晚一点才被叫醒。</li>
 * <li>每次投屏会话最多自动处理 {@link #MAX_PER_SESSION} 次；用完后再静音，请用户自己暂停再播放（只提示一次）。</li>
 * </ul>
 * 本类不依赖 Android 运行时（键码只是常量），可以在 JVM 上单测；所有方法在同一个线程（{@link Env#postDelayed} 的线程）上调用。
 */
final class MediaNudge {
    private static final String TAG = "镜投.音频";

    interface Env {
        /** 单调时钟，毫秒。 */
        long nowMs();

        /** 此刻在播的媒体播放器（会被采集的用途：媒体 / 游戏 / 未知）。同一个播放器每次相等，暂停再继续也不变。 */
        Set<Object> playing();

        /** 还在投屏。 */
        boolean casting();

        /** 发一次媒体键（按下 + 抬起）。 */
        void sendKey(int keyCode);

        void postDelayed(Runnable r, long delayMs);

        /** 给用户的轻提示（不弹窗）。 */
        void hint(String text);
    }

    static final int MAX_PER_SESSION = 2;
    /** 发键后每隔多久看一次播放器。 */
    static final long POLL_MS = 50;
    /**
     * 发暂停后多久以内停下才算是这个键停的。真机日志里 B 站 19 次都在 2～55ms 内停下（几种发键路径合计）；误判的那次是声音
     * 自己放完，隔了 1141ms。留到 300ms 是给慢一点的手机和 App 的余量。
     */
    static final long PROMPT_MS = 300;
    /** 发暂停后最多等多久（过了 {@link #PROMPT_MS} 只是为了记日志，不会再发播放）。 */
    static final long PAUSE_WAIT_MS = 1500;
    /** 看到停下后隔多久发播放（让 App 的暂停走完）。 */
    static final long PLAY_DELAY_MS = 300;
    /** 发播放后盯多久。真机上被系统冻住的 B 站从发键到出声约 0.84 秒。 */
    static final long PLAY_WAIT_MS = 3000;
    /** 叫错了 App 时，暂停没生效就隔这么久再发，最多发 {@link #MAX_REPAUSE} 次。 */
    static final long REPAUSE_MS = 300;
    static final int MAX_REPAUSE = 4;
    /** 叫错的 App 停下后再静这么久才算完：它可能刚起来，停一下又接着放。 */
    static final long REPAUSE_QUIET_MS = 1000;

    enum Result { STARTED, BUSY, NOTHING_PLAYING, HANDED_TO_USER, DONE }

    private final Env env;
    private int used;
    private boolean busy;
    private boolean limitHinted;
    private int playsSent;
    private int recovered;
    private int misfires;
    private int hints;

    MediaNudge(Env env) {
        this.env = env;
    }

    /** 采集持续静音而有媒体在播时调用（每段静音一次）。 */
    Result trigger() {
        if (busy) return Result.BUSY;
        if (!env.casting()) return Result.DONE;
        if (used >= MAX_PER_SESSION) {
            if (limitHinted) return Result.DONE;
            limitHinted = true;
            Log.i(TAG, "自动暂停 / 播放已用完 " + MAX_PER_SESSION + " 次，仍没有声音，请用户自己暂停再播放");
            hint(Copy.P_AUDIO_SILENT_PAUSE_PLAY);
            return Result.HANDED_TO_USER;
        }
        Set<Object> before = env.playing();
        if (before.isEmpty()) return Result.NOTHING_PLAYING;
        used++;
        busy = true;
        Log.i(TAG, "自动暂停 / 播放（第 " + used + " 次）：先发暂停，在播 " + before.size() + " 个");
        long sentAt = env.nowMs();
        env.sendKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
        waitPaused(before, sentAt);
        return Result.STARTED;
    }

    private void waitPaused(Set<Object> before, long sentAt) {
        env.postDelayed(() -> {
            Set<Object> now = env.playing();
            long took = env.nowMs() - sentAt;
            Set<Object> stopped = minus(before, now);
            if (!stopped.isEmpty() && took <= PROMPT_MS) {
                Log.i(TAG, "暂停生效（" + took + "ms 内停下 " + stopped.size() + " 个），" + PLAY_DELAY_MS + "ms 后发播放");
                env.postDelayed(() -> play(before, stopped), PLAY_DELAY_MS);
            } else if (!stopped.isEmpty()) {
                // 多半是停得慢，被我们按停了：用户只要点一下播放
                giveUp("发暂停后 " + took + "ms 才停下，分不清是不是它自己放完了", Copy.P_AUDIO_SILENT_TAP_PLAY);
            } else if (took >= PAUSE_WAIT_MS) {
                giveUp("暂停没让任何播放器停下（在播仍是 " + now.size() + " 个）", Copy.P_AUDIO_SILENT_PAUSE_PLAY);
            } else {
                waitPaused(before, sentAt);
            }
        }, POLL_MS);
    }

    /** 没把握：不发播放，请用户自己来。 */
    private void giveUp(String why, String text) {
        Log.i(TAG, why + "，不发播放，请用户自己来");
        busy = false;
        if (env.casting()) hint(text);
    }

    private void play(Set<Object> before, Set<Object> stopped) {
        Set<Object> now = env.playing();
        if (!minus(stopped, now).equals(stopped)) {
            Log.i(TAG, "停下的播放器自己又播了，不用发播放");
            busy = false;
            return;
        }
        if (!minus(now, before).isEmpty()) {
            // 可能是换了下一段，也可能是一声音效、别的 App：分不清，被我们按停的那个还停着
            Log.i(TAG, "暂停后冒出了别的播放器，不发播放，请用户点一下播放");
            busy = false;
            hint(Copy.P_AUDIO_SILENT_TAP_PLAY);
            return;
        }
        if (!env.casting()) {
            Log.i(TAG, "投屏已经结束，不发播放，请用户点一下播放");
            busy = false;
            hint(Copy.P_AUDIO_SILENT_TAP_PLAY);
            return;
        }
        long sentAt = env.nowMs();
        env.sendKey(KeyEvent.KEYCODE_MEDIA_PLAY);
        playsSent++;
        waitResumed(before, stopped, sentAt);
    }

    private void waitResumed(Set<Object> before, Set<Object> stopped, long sentAt) {
        env.postDelayed(() -> {
            Set<Object> now = env.playing();
            long took = env.nowMs() - sentAt;
            if (!minus(stopped, now).equals(stopped)) {
                Log.i(TAG, "已自动暂停再播放，" + took + "ms 恢复");
                recovered++;
                busy = false;
            } else if (!minus(now, before).isEmpty()) {
                misfires++;
                Log.w(TAG, "发播放 " + took + "ms 后起来的不是原来那个播放器，马上再暂停");
                repause(before, 1);
            } else if (took >= PLAY_WAIT_MS) {
                Log.i(TAG, "发了播放但没恢复，补一次暂停把播放键撤回，请用户点一下播放");
                env.sendKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
                busy = false;
                hint(Copy.P_AUDIO_SILENT_TAP_PLAY);
            } else {
                waitResumed(before, stopped, sentAt);
            }
        }, POLL_MS);
    }

    /** 叫错了：投屏结束了也要停住它，不能留它在手机上放。 */
    private void repause(Set<Object> before, int sent) {
        long sentAt = env.nowMs();
        env.sendKey(KeyEvent.KEYCODE_MEDIA_PAUSE);
        waitQuiet(before, sent, sentAt);
    }

    private void waitQuiet(Set<Object> before, int sent, long sentAt) {
        env.postDelayed(() -> {
            boolean strange = !minus(env.playing(), before).isEmpty();
            long took = env.nowMs() - sentAt;
            if (strange && took >= REPAUSE_MS) {
                if (sent < MAX_REPAUSE) {
                    repause(before, sent + 1);
                } else {
                    giveUp("补发 " + sent + " 次暂停仍没停住", Copy.P_AUDIO_SILENT_PAUSE_PLAY);
                }
            } else if (!strange && took >= REPAUSE_QUIET_MS) {
                giveUp("叫错的 App 已停住（补发暂停 " + sent + " 次）", Copy.P_AUDIO_SILENT_PAUSE_PLAY);
            } else {
                waitQuiet(before, sent, sentAt);
            }
        }, POLL_MS);
    }

    private static Set<Object> minus(Set<Object> a, Set<Object> b) {
        Set<Object> r = new HashSet<>(a);
        r.removeAll(b);
        return r;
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

    /** 播放键叫错 App 的次数。 */
    int misfires() {
        return misfires;
    }

    int hints() {
        return hints;
    }
}
