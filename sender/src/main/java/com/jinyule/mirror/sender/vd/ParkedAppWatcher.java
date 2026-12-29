package com.jinyule.mirror.sender.vd;

import android.media.session.PlaybackState;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 停止投屏后盯刚被投的 App（DAY2 新问题 A）的生产代码：调度、读状态、补发暂停、留着 / 撤掉回环。判断在
 * {@link ParkedPlaybackGuard}。从 {@link VdShellService} 拆出来，读状态、暂停、回环、调度都是接缝，单测能注入「读播放器状态
 * 失败、又没有媒体会话」这类生产路径（DAY2 检视 Major 1 / Minor 3 / Minor 6）。
 *
 * <p>带 Locked 后缀的方法由调用方持 {@link #lock} 调；tick 自己在调度线程上拿 lock。
 */
final class ParkedAppWatcher {
    private static final String TAG = "镜投.虚拟屏服务";

    /** 读状态、暂停（生产实现在 VdShellService：AudioPlaybackConfiguration 反射、媒体会话、任务列表）。持 lock 调。 */
    interface Probe {
        /** 包的 uid；查不到返回 -1。 */
        int resolveUid(String pkg);

        /** uid 下 started 的播放器个数；读不到（反射、权限、OEM 的 AudioManager 调用失败，uid 不明）返回 -1。 */
        int startedPlayers(int uid);

        /** 它的媒体会话的 {@link PlaybackState} 状态；没有会话或读失败返回 -1。 */
        int sessionState(String pkg);

        /** 让它的媒体会话暂停：1 发出去了，0 没有会话，-1 发失败。 */
        int pauseSession(String pkg);

        /** 直接停 uid 下 started 的播放器，返回停了几个（读不到也是 0）。 */
        int pausePlayers(int uid);

        /** 这个包是不是手机主屏最上面的任务（用户在手机上看着它）。 */
        boolean frontOnPhone(String pkg);
    }

    /** 留着的回环（生产是 {@link ShellAudio}）。 */
    interface Held {
        int uid();

        /** 不再写管道、回环接着读（这时 App 出声也不外放）。 */
        void detach();

        /** 撤策略。 */
        void stop();
    }

    /** 调度（生产是助手主线程的 Handler）。 */
    interface Scheduler {
        void postDelayed(Runnable r, long delayMs);

        void remove(Runnable r);
    }

    /** 一轮盯：哪个 App、它的 uid、判断逻辑。 */
    final class Watch implements Runnable {
        final String pkg;
        final int uid;
        final ParkedPlaybackGuard guard;

        Watch(String pkg, int uid, ParkedPlaybackGuard guard) {
            this.pkg = pkg;
            this.uid = uid;
            this.guard = guard;
        }

        @Override
        public void run() {
            tick(this);
        }
    }

    private final Object lock;
    private final Probe probe;
    private final Scheduler scheduler;
    private final LongSupplier clock;
    /** 停止后还在盯的 App（包名 → 这一轮）。受 lock 保护。 */
    private final Map<String, Watch> watches = new HashMap<>();
    /** 停止时先留着的回环（uid → 采音）：盯着的 App 这时再出声也只进回环、不外放，确认它停稳再撤。受 lock 保护。 */
    private final Map<Integer, Held> held = new HashMap<>();

    ParkedAppWatcher(Object lock, Probe probe, Scheduler scheduler, LongSupplier clock) {
        this.lock = lock;
        this.probe = probe;
        this.scheduler = scheduler;
        this.clock = clock;
    }

    /**
     * 合成这一刻的播放状态：有 started 的播放器或媒体会话在播 → 在播；播放器列表读到了、一个都没 started → 没在播；
     * 播放器读不到时，只有媒体会话明确说暂停 / 停止 / 出错才算没在播，否则（没有会话、会话状态不明）是读不到。
     */
    static ParkedPlaybackGuard.Playback playback(int started, int sessionState) {
        if (started > 0 || sessionState == PlaybackState.STATE_PLAYING) return ParkedPlaybackGuard.Playback.PLAYING;
        if (started == 0) return ParkedPlaybackGuard.Playback.QUIET;
        switch (sessionState) {
            case PlaybackState.STATE_PAUSED:
            case PlaybackState.STATE_STOPPED:
            case PlaybackState.STATE_ERROR:
                return ParkedPlaybackGuard.Playback.QUIET;
            default:
                return ParkedPlaybackGuard.Playback.UNKNOWN;
        }
    }

    /**
     * 持 lock：任务刚退到手机后台，开始盯 pkg（同一个包已在盯就从头算）。它此刻就在手机主屏前台（移回失败、主屏没有可恢复的
     * 前台任务）就当用户接管，不盯、不暂停（DAY2 检视 Minor 3）。
     */
    void watchLocked(String pkg) {
        if (pkg == null) return;
        Watch old = watches.remove(pkg);
        if (old != null) scheduler.remove(old);
        if (probe.frontOnPhone(pkg)) {
            Log.i(TAG, "停止投屏：" + pkg + " 已在手机主屏前台，当用户在看，不盯、不再暂停");
            if (old != null) releaseIfIdleLocked(old.uid, "用户在手机上打开了它");
            return;
        }
        int uid = probe.resolveUid(pkg);
        if (old != null && old.uid != uid) releaseIfIdleLocked(old.uid, "应用 uid 改变");
        Watch w = new Watch(pkg, uid, new ParkedPlaybackGuard(clock.getAsLong()));
        watches.put(pkg, w);
        Log.i(TAG, "停止投屏：盯着 " + pkg + "（uid " + uid + "）最多 " + ParkedPlaybackGuard.MAX_MS
                + " ms，在手机后台接着播就再暂停");
        scheduler.postDelayed(w, ParkedPlaybackGuard.POLL_MS);
    }

    /** 持 lock：不盯了（又投了它），留着的回环一并撤。 */
    void cancelLocked(String pkg, String why) {
        Watch w = pkg == null ? null : watches.remove(pkg);
        if (w == null) return;
        scheduler.remove(w);
        Log.i(TAG, "停止后盯 " + pkg + " 提前结束：" + why + "（补发暂停 " + w.guard.pauses() + " 次）");
        releaseIfIdleLocked(w.uid, why);
    }

    /** 持 lock：撤采音；这个 uid 还在停止后的盯梢里就先留着回环（不写管道），等盯完再撤。 */
    void stopOrHoldLocked(Held a) {
        int uid = a.uid();
        boolean watched = false;
        for (Watch w : watches.values()) watched |= w.uid == uid;
        if (!watched) {
            a.stop();
            return;
        }
        a.detach();
        Held prev = held.put(uid, a);
        if (prev != null && prev != a) prev.stop();
        Log.i(TAG, "停止投屏：uid " + uid + " 的回环先留着（这时再出声也不会外放），等确认 App 停稳再撤");
    }

    private void releaseIfIdleLocked(int uid, String why) {
        for (Watch w : watches.values()) if (w.uid == uid) return;
        releaseHeldLocked(uid, why);
    }

    /** 同一 uid 重新采集时必须先强制撤掉旧回环。持 lock。 */
    void releaseHeldLocked(int uid, String why) {
        Held h = held.remove(uid);
        if (h == null) return;
        Log.i(TAG, "撤掉停止时留着的 uid " + uid + " 回环：" + why);
        h.stop();
    }

    /** 持 lock：status 文本。 */
    void describeLocked(StringBuilder sb) {
        if (!watches.isEmpty()) sb.append("；停止后盯着 ").append(watches.keySet());
        if (!held.isEmpty()) sb.append("；留着的回环 uid ").append(held.keySet());
    }

    boolean watchingLocked(String pkg) {
        return watches.containsKey(pkg);
    }

    boolean holdingLocked(int uid) {
        return held.containsKey(uid);
    }

    private void tick(Watch w) {
        synchronized (lock) {
            if (watches.get(w.pkg) != w) return;
            // Minor 3：每次都按此刻的事实看，它在手机主屏前台就是用户在看（不管开始时在不在前台）
            boolean watching = probe.frontOnPhone(w.pkg);
            int started = watching ? 0 : probe.startedPlayers(w.uid);
            int session = watching ? -1 : probe.sessionState(w.pkg);
            ParkedPlaybackGuard.Playback p = playback(started, session);
            ParkedPlaybackGuard.Action a = w.guard.tick(clock.getAsLong(), p, watching);
            switch (a) {
                case PAUSE:
                    String how = pause(w, w.guard.pauses() > 1);
                    Log.i(TAG, "停止投屏后 " + w.pkg + " 在手机后台接着播（播放器 " + started + " 个 started，媒体会话"
                            + (session == PlaybackState.STATE_PLAYING ? "在播" : "没在播") + "），补发暂停第 "
                            + w.guard.pauses() + " 次：" + how);
                    scheduler.postDelayed(w, ParkedPlaybackGuard.POLL_MS);
                    break;
                case WAIT:
                    scheduler.postDelayed(w, ParkedPlaybackGuard.POLL_MS);
                    break;
                case DONE:
                default:
                    watches.remove(w.pkg);
                    if (w.guard.endedUnknown()) {
                        // Major 1：一直读不到播放状态，当它可能在播：补一次暂停（会话 + 直接停播放器），照样撤回环（不能无限留）
                        Log.w(TAG, "停止后盯 " + w.pkg + "：" + w.guard.reason() + "，可能还在播，撤回环前补一次暂停："
                                + pause(w, true));
                    } else if (!w.guard.settled()) {
                        // 放弃前最后一下：直接停这个 uid 的播放器（只动它自己的），再撤回环
                        Log.w(TAG, "停止后盯 " + w.pkg + "：" + w.guard.reason() + "，放弃前再暂停一次：" + pause(w, true));
                    } else {
                        Log.i(TAG, "停止后盯 " + w.pkg + " 结束：" + w.guard.reason());
                    }
                    releaseIfIdleLocked(w.uid, w.guard.reason());
                    break;
            }
        }
    }

    /**
     * 只暂停这一个 App：优先它自己的媒体会话；没有会话、发失败、或 alsoPlayers（补发过还在播、放弃前最后一下），再直接停它 uid
     * 下 started 的播放器。不发全局媒体键：那会落到「最近在播」的会话上，可能把用户的音乐暂停掉。
     */
    private String pause(Watch w, boolean alsoPlayers) {
        StringBuilder how = new StringBuilder();
        int s = probe.pauseSession(w.pkg);
        if (s > 0) how.append("媒体会话");
        else if (s < 0) how.append("媒体会话失败");
        if (s <= 0 || alsoPlayers) {
            if (how.length() > 0) how.append("，");
            how.append("直接停播放器 ").append(probe.pausePlayers(w.uid)).append(" 个");
        }
        return how.toString();
    }
}
