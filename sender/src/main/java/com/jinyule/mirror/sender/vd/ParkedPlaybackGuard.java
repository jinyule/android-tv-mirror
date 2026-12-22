package com.jinyule.mirror.sender.vd;

/**
 * 停止投屏后盯一会儿刚被投的那个 App（纯逻辑，DAY2 新问题 A）。
 *
 * <p>真机（iQOO，B 站）：停止时先往虚拟屏发了暂停、也生效了，可任务移回手机主屏后 B 站换屏重建播放页，约 1.5 秒后
 * 在手机后台自己接着播（扬声器）。停止前的那次暂停被它丢掉了。所以任务退到手机后台以后，助手接着盯：这个 App（按 uid /
 * 包名）在播就再暂停，最多 {@link #MAX_PAUSES} 次；暂停后再静 {@link #QUIET_AFTER_PAUSE_MS} 就收。用户在手机上把它打开到
 * 前台（自己要看）、或又投了它，就不管了。
 *
 * <p>一直没见它开播时不能早收（DAY3，真机）：重建播放页后要重新缓冲，网络慢时 3.67 秒才开播，原来盯满 3 秒就收工，正好
 * 漏掉、从扬声器一直放。安静说明不了它停稳了，可能还在缓冲，所以盯到 {@link #MAX_MS} 才收。
 *
 * <p>读不到播放状态时（{@link Playback#UNKNOWN}）当「可能在播」：不算停稳，盯到最长时限再补一次暂停、撤回环。
 *
 * <p>只看、只暂停这一个 App：用户别的正在播的东西（音乐 App）不在判断里，也不会被暂停。
 */
public final class ParkedPlaybackGuard {
    public enum Action {
        /** 接着盯，{@link #POLL_MS} 后再看。 */
        WAIT,
        /** 这个 App 在播：再暂停一次。 */
        PAUSE,
        /** 收工（{@link #reason()} 说明为什么）。 */
        DONE
    }

    /**
     * 这一刻读到的播放状态（DAY2 检视 Major 1）：读不到（反射、权限、OEM 的 AudioManager 调用失败，又没有可用的媒体会话）
     * 是 {@link #UNKNOWN}，当「可能在播」——不算停稳、回环接着留，到 {@link #MAX_MS} 才放弃。
     */
    public enum Playback {
        PLAYING,
        QUIET,
        UNKNOWN
    }

    /** 多久看一次。 */
    public static final long POLL_MS = 150;
    /** 退到后台后至少盯这么久，补发过暂停、已经停住了也一样（B 站网络好时在 1.5 秒左右接着播）。 */
    public static final long WINDOW_MS = 3_000;
    /** 补发暂停后，要再静这么久才收（换屏重建的播放器可能再起一次）。 */
    public static final long QUIET_AFTER_PAUSE_MS = 1_500;
    /** 补发暂停后这么久之内还显示在播不算（暂停生效、状态刷新要一点时间），不重复发。 */
    public static final long PAUSE_GRACE_MS = 450;
    /** 最多补发几次暂停，之后不再管（不死循环）。 */
    public static final int MAX_PAUSES = 3;
    /** 一直没见它开播（或一直读不到）时盯多久；到了还在播也不再补发。这之后才开播的就拦不住了。 */
    public static final long MAX_MS = 20_000;

    private final long start;
    private long lastPause = -1;
    private int pauses;
    private String reason;
    private boolean settled;
    private int unknowns;
    private boolean endedUnknown;

    /** @param parkedAt 任务退到手机后台的时刻（uptimeMillis） */
    public ParkedPlaybackGuard(long parkedAt) {
        start = parkedAt;
    }

    /**
     * 看一次。
     *
     * @param now          此刻（与 parkedAt 同一个钟）
     * @param playing      这个 App 此刻在播（它的 uid 有 started 的播放器，或它的媒体会话是 PLAYING）；假 = 确认没在播
     * @param userWatching 用户在手机上把它打开到了前台（这时在播是用户要的）
     */
    public Action tick(long now, boolean playing, boolean userWatching) {
        return tick(now, playing ? Playback.PLAYING : Playback.QUIET, userWatching);
    }

    /**
     * 看一次（三态）。{@link Playback#UNKNOWN}：不补发暂停（不知道它在不在播），也不算停稳；一直读不到就到 {@link #MAX_MS}
     * 收工、{@link #settled()} 为假、{@link #endedUnknown()} 为真，由调用方补一次暂停再撤回环（不能无限留着，否则这个 App
     * 在手机上一直没声音）。
     */
    public Action tick(long now, Playback playback, boolean userWatching) {
        if (reason != null) return Action.DONE;
        long elapsed = now - start;
        if (userWatching) return done("用户在手机上打开了它", true);
        if (playback == Playback.UNKNOWN) {
            unknowns++;
            if (elapsed >= MAX_MS) {
                endedUnknown = true;
                return done("到了最长时限仍读不到播放状态（读不到 " + unknowns + " 次）", false);
            }
            return Action.WAIT;
        }
        if (playback == Playback.PLAYING) {
            if (lastPause >= 0 && now - lastPause < PAUSE_GRACE_MS) return Action.WAIT;
            if (pauses >= MAX_PAUSES) return done("补发 " + pauses + " 次暂停后还在播，不再管", false);
            if (elapsed >= MAX_MS) return done("到了最长时限还在播", false);
            pauses++;
            lastPause = now;
            return Action.PAUSE;
        }
        // 没见它开播过：可能还在缓冲，等到上限。见过、停住了：再静一会儿就收（补发次数有限，不会拖过上限太久）
        if (pauses == 0 ? elapsed >= MAX_MS : elapsed >= WINDOW_MS && now - lastPause >= QUIET_AFTER_PAUSE_MS) {
            return done(pauses == 0 ? "一直没在播" : "补发 " + pauses + " 次暂停后停住了", true);
        }
        return Action.WAIT;
    }

    private Action done(String why, boolean stopped) {
        reason = why;
        settled = stopped;
        return Action.DONE;
    }

    /** 读不到播放状态的次数。 */
    public int unknowns() {
        return unknowns;
    }

    /** 是不是因为一直读不到播放状态、到最长时限才收工。 */
    public boolean endedUnknown() {
        return endedUnknown;
    }

    /** 补发了几次暂停。 */
    public int pauses() {
        return pauses;
    }

    /** 收工的原因；还在盯时为 null。 */
    public String reason() {
        return reason;
    }

    /** 收工时 App 是不是停住了（没在播，或用户自己在手机上看）：false 表示放弃时它还在播。 */
    public boolean settled() {
        return reason != null && settled;
    }
}
