package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.media.session.PlaybackState;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * DAY2 检视 Major 1 / Minor 3 / Minor 6：停止后盯梢的生产路径（{@link ParkedAppWatcher}，VdShellService 用的就是它）：
 * 调度、读状态失败、留着的回环什么时候撤。读状态、暂停、回环、调度都换成假的，按虚拟时钟走。
 */
public class ParkedAppWatcherTest {
    private static final String PKG = "tv.example.video";
    private static final int UID = 10329;

    /** 到上限后的第一次检查（每 POLL_MS 看一次）。 */
    private static final long FIRST_TICK_AT_MAX = (ParkedPlaybackGuard.MAX_MS + ParkedPlaybackGuard.POLL_MS - 1)
            / ParkedPlaybackGuard.POLL_MS * ParkedPlaybackGuard.POLL_MS;

    private final Object lock = new Object();
    private long now;
    private final List<Object[]> queue = new ArrayList<>();
    private final List<String> events = new ArrayList<>();
    private FakeProbe probe;
    private ParkedAppWatcher watcher;

    /** 假的被投 App + 系统：started 的播放器（-1 = 读不到）、媒体会话状态（-1 = 没有会话）、是不是在手机主屏前台。 */
    private final class FakeProbe implements ParkedAppWatcher.Probe {
        int started;
        int session = -1;
        boolean front;
        boolean frontQueried;
        int sessionPauses;
        int playerPauses;
        /** 收到暂停后播放器停下（读得到时 started 归 0）。 */
        boolean pauseStopsPlayers = true;

        @Override public int resolveUid(String pkg) { return UID; }
        @Override public int startedPlayers(int uid) { return started; }
        @Override public int sessionState(String pkg) { return session; }

        @Override
        public int pauseSession(String pkg) {
            if (session < 0) return 0;
            sessionPauses++;
            events.add(now + " 会话暂停");
            session = PlaybackState.STATE_PAUSED;
            return 1;
        }

        @Override
        public int pausePlayers(int uid) {
            playerPauses++;
            events.add(now + " 停播放器");
            if (started > 0 && pauseStopsPlayers) {
                int n = started;
                started = 0;
                return n;
            }
            return 0;
        }

        @Override
        public boolean frontOnPhone(String pkg) {
            frontQueried = true;
            return front;
        }
    }

    private final class FakeHeld implements ParkedAppWatcher.Held {
        boolean detached;
        long stoppedAt = -1;

        @Override public int uid() { return UID; }
        @Override public void detach() { detached = true; }

        @Override
        public void stop() {
            stoppedAt = now;
            events.add(now + " 撤回环");
        }
    }

    @Before
    public void setUp() {
        now = 0;
        probe = new FakeProbe();
        watcher = new ParkedAppWatcher(lock, probe, new ParkedAppWatcher.Scheduler() {
            @Override public void postDelayed(Runnable r, long delayMs) { queue.add(new Object[] {now + delayMs, r}); }
            @Override public void remove(Runnable r) { queue.removeIf(e -> e[1] == r); }
        }, () -> now);
    }

    /** 走到 until（10 ms 一步），到点的任务按顺序跑；每步先跑 world（假 App 自己的变化）。 */
    private void runUntil(long until, Runnable world) {
        for (; now <= until; now += 10) {
            if (world != null) world.run();
            while (true) {
                Object[] due = null;
                for (Object[] e : queue) {
                    if ((long) e[0] <= now && (due == null || (long) e[0] < (long) due[0])) due = e;
                }
                if (due == null) break;
                queue.remove(due);
                ((Runnable) due[1]).run();
            }
        }
        now = until;
    }

    /** 按 VdShellService.cleanupLocked 的顺序：任务退到后台时开始盯，过 SETTLE 撤采音（盯着就留回环）。 */
    private FakeHeld stopCast() {
        FakeHeld a = new FakeHeld();
        synchronized (lock) {
            watcher.watchLocked(PKG);
        }
        runUntil(StopPlan.SETTLE_MS, null);
        synchronized (lock) {
            watcher.stopOrHoldLocked(a);
        }
        return a;
    }

    /**
     * Major 1：读不到播放器状态（反射 / 权限 / OEM 失败）、又没有媒体会话（B 站在 iQOO 上就是这样）。修前把读不到当成没在播，
     * 3 秒窗口一到就撤回环；这期间 App 在后台自己接着播就从手机扬声器出声。修后：回环留到最长时限，撤之前补一次暂停。
     */
    @Test
    public void unreadablePlaybackWithoutSessionKeepsLoopbackUntilMaxThenPausesAndReleases() {
        probe.started = -1;
        FakeHeld a = stopCast();
        assertTrue("盯着的 uid：回环先留着", a.detached);
        assertEquals(-1, a.stoppedAt);
        runUntil(ParkedPlaybackGuard.WINDOW_MS + 500, null);
        assertEquals("读不到不算停稳，窗口过了也不撤", -1, a.stoppedAt);
        synchronized (lock) {
            assertTrue(watcher.watchingLocked(PKG));
            assertTrue(watcher.holdingLocked(UID));
        }
        assertEquals("读不到不补发暂停", 0, probe.playerPauses);
        runUntil(ParkedPlaybackGuard.MAX_MS + 300, null);
        assertTrue("到最长时限照样撤（不能无限留）", a.stoppedAt >= ParkedPlaybackGuard.MAX_MS);
        assertEquals("撤之前补一次暂停（按 uid 停播放器）", 1, probe.playerPauses);
        assertEquals(List.of(FIRST_TICK_AT_MAX + " 停播放器", FIRST_TICK_AT_MAX + " 撤回环"), events);
        synchronized (lock) {
            assertFalse(watcher.watchingLocked(PKG));
            assertFalse(watcher.holdingLocked(UID));
        }
        assertTrue(queue.isEmpty());
    }

    /** 同上，有媒体会话：撤之前的那次暂停也走会话。 */
    @Test
    public void unreadableWithUnknownSessionStatePausesSessionAndPlayersAtMax() {
        probe.started = -1;
        probe.session = PlaybackState.STATE_BUFFERING;
        FakeHeld a = stopCast();
        runUntil(ParkedPlaybackGuard.MAX_MS + 300, null);
        assertEquals(1, probe.sessionPauses);
        assertEquals(1, probe.playerPauses);
        assertEquals(FIRST_TICK_AT_MAX, a.stoppedAt);
    }

    /** 读不到播放器、但媒体会话明确说暂停：算没在播，到上限撤，不补暂停。 */
    @Test
    public void unreadablePlayersButPausedSessionCountsAsQuiet() {
        probe.started = -1;
        probe.session = PlaybackState.STATE_PAUSED;
        FakeHeld a = stopCast();
        runUntil(ParkedPlaybackGuard.MAX_MS + 300, null);
        assertEquals(FIRST_TICK_AT_MAX, a.stoppedAt);
        assertEquals(0, probe.sessionPauses + probe.playerPauses);
    }

    /** 读得到：B 站换屏重建后 1.5 秒接着播 → 补发暂停（没有会话，直接停播放器），再静够才撤回环；撤在暂停之后。 */
    @Test
    public void resumedPlayerIsPausedBeforeLoopbackIsReleased() {
        FakeHeld a = stopCast();
        runUntil(ParkedPlaybackGuard.MAX_MS + 1_000, () -> {
            if (now == 1_480) probe.started = 1;
        });
        assertEquals(1, probe.playerPauses);
        assertEquals(2, events.size());
        assertTrue(events.get(0).endsWith("停播放器"));
        long pausedAt = Long.parseLong(events.get(0).split(" ")[0]);
        assertTrue(pausedAt >= 1_480 && pausedAt < 1_480 + ParkedPlaybackGuard.POLL_MS + 20);
        assertTrue("暂停后再静 1.5 秒才撤", a.stoppedAt >= pausedAt + ParkedPlaybackGuard.QUIET_AFTER_PAUSE_MS);
        assertTrue(a.stoppedAt >= ParkedPlaybackGuard.WINDOW_MS);
    }

    /** 一直没在播：可能还在缓冲，留到上限才撤，不发暂停。 */
    @Test
    public void quietAppIsHeldUntilMaxThenReleased() {
        FakeHeld a = stopCast();
        runUntil(ParkedPlaybackGuard.MAX_MS + 300, null);
        assertEquals(FIRST_TICK_AT_MAX, a.stoppedAt);
        assertEquals(0, probe.playerPauses);
    }

    /**
     * Minor 3：开始盯时它已经在手机主屏前台（移回失败、主屏没有可恢复的前台任务）→ 当用户在看：不盯、不暂停，采音照常撤。
     * 修前记下 frontAtStart 后再也不认「用户打开了它」，它在播就会被暂停。
     */
    @Test
    public void appAlreadyInFrontAtStartIsUserTakeover() {
        probe.front = true;
        probe.started = 1;
        FakeHeld a = stopCast();
        assertFalse("不盯就不留回环", a.detached);
        assertEquals(StopPlan.SETTLE_MS, a.stoppedAt);
        runUntil(ParkedPlaybackGuard.MAX_MS + 300, null);
        assertEquals(0, probe.playerPauses + probe.sessionPauses);
        assertTrue(queue.isEmpty());
    }

    /** Minor 3：盯的途中用户在手机上打开它：此刻在前台就收工、撤回环，不再暂停（不管它在不在播）。 */
    @Test
    public void userOpeningItMidWatchEndsWatchAndReleases() {
        FakeHeld a = stopCast();
        runUntil(2_000, () -> {
            if (now == 1_200) {
                probe.front = true;
                probe.started = 1;
            }
        });
        assertTrue(a.stoppedAt >= 1_200 && a.stoppedAt < 1_200 + ParkedPlaybackGuard.POLL_MS + 20);
        assertEquals(0, probe.playerPauses);
        assertTrue(queue.isEmpty());
    }

    /** 从手机扬声器放出来的时长：回环已经撤了、它在播、又不是用户在前台看着。 */
    private long leakedMs;

    private void countLeak(FakeHeld a) {
        if (a.stoppedAt >= 0 && probe.started > 0 && !probe.front) leakedMs += 10;
    }

    /**
     * 真机时间线（12-22，B 站竖屏视频页，手机刚换到另一台路由器）：退到后台后播放页重建、重新缓冲，3.67 秒才在后台开播。
     * 修前盯满 3 秒「一直没在播」就收工、撤回环，0.5 秒后它从手机扬声器放出来，一直放到用户把它划掉。
     */
    @Test
    public void slowRebufferingResumeNeverReachesSpeaker() {
        assertLateResumeStaysSilent(3_670);
    }

    /** 网络更慢，12 秒才缓冲好：一样不外放。 */
    @Test
    public void evenSlowerResumeNeverReachesSpeaker() {
        assertLateResumeStaysSilent(12_000);
    }

    private void assertLateResumeStaysSilent(long resumeAt) {
        FakeHeld a = stopCast();
        runUntil(40_000, () -> {
            if (now == resumeAt) probe.started = 1;
            countLeak(a);
        });
        assertEquals("从手机扬声器放出来的毫秒数", 0, leakedMs);
        assertEquals("停住了", 0, probe.started);
        assertEquals("只停一次", 1, probe.playerPauses);
        assertTrue("停住、再静 1.5 秒就撤回环，不用等到上限", a.stoppedAt >= resumeAt + ParkedPlaybackGuard.QUIET_AFTER_PAUSE_MS
                && a.stoppedAt < resumeAt + ParkedPlaybackGuard.QUIET_AFTER_PAUSE_MS + 500);
        assertTrue(queue.isEmpty());
    }

    /** 盯得久了以后，用户第 5 秒打开它（一直没播过）：马上撤回环，接着开播不拦。 */
    @Test
    public void userOpeningItLateReleasesAtOnceAndIsNotPaused() {
        FakeHeld a = stopCast();
        runUntil(40_000, () -> {
            if (now == 5_000) probe.front = true;
            if (now == 5_600) probe.started = 1;
        });
        assertTrue("到前台就撤", a.stoppedAt >= 5_000 && a.stoppedAt < 5_000 + ParkedPlaybackGuard.POLL_MS + 20);
        assertEquals(0, probe.playerPauses + probe.sessionPauses);
        assertEquals(1, probe.started);
    }

    /** 没打开 App，用耳机或通知点播放：分不出是不是它自己播的，拦一次；停住收工以后再点就不拦了。 */
    @Test
    public void playFromHeadsetIsStoppedOnceThenLeftAlone() {
        FakeHeld a = stopCast();
        runUntil(40_000, () -> {
            if (now == 8_000 || now == 10_500) probe.started = 1;
        });
        assertEquals(1, probe.playerPauses);
        assertEquals("第二次点播放照常出声", 1, probe.started);
        assertTrue(a.stoppedAt < 10_500);
    }

    /** 又投了它：马上撤留着的回环，之后的 tick 不再动。 */
    @Test
    public void recastCancelsWatchAndReleasesAtOnce() {
        probe.started = -1;
        FakeHeld a = stopCast();
        runUntil(1_000, null);
        synchronized (lock) {
            watcher.cancelLocked(PKG, "又投了它");
        }
        assertEquals(1_000, a.stoppedAt);
        assertTrue(queue.isEmpty());
        runUntil(ParkedPlaybackGuard.MAX_MS + 300, null);
        assertEquals(0, probe.playerPauses);
    }

    /** 不在盯的 uid：撤采音就直接撤，不留。 */
    @Test
    public void unwatchedAudioStopsAtOnce() {
        FakeHeld a = new FakeHeld();
        synchronized (lock) {
            watcher.stopOrHoldLocked(a);
        }
        assertFalse(a.detached);
        assertEquals(0, a.stoppedAt);
    }

    @Test
    public void playbackMapping() {
        assertEquals(ParkedPlaybackGuard.Playback.PLAYING, ParkedAppWatcher.playback(2, -1));
        assertEquals(ParkedPlaybackGuard.Playback.PLAYING, ParkedAppWatcher.playback(-1, PlaybackState.STATE_PLAYING));
        assertEquals(ParkedPlaybackGuard.Playback.PLAYING, ParkedAppWatcher.playback(0, PlaybackState.STATE_PLAYING));
        assertEquals(ParkedPlaybackGuard.Playback.QUIET, ParkedAppWatcher.playback(0, -1));
        assertEquals(ParkedPlaybackGuard.Playback.QUIET, ParkedAppWatcher.playback(-1, PlaybackState.STATE_PAUSED));
        assertEquals(ParkedPlaybackGuard.Playback.QUIET, ParkedAppWatcher.playback(-1, PlaybackState.STATE_STOPPED));
        assertEquals(ParkedPlaybackGuard.Playback.UNKNOWN, ParkedAppWatcher.playback(-1, -1));
        assertEquals(ParkedPlaybackGuard.Playback.UNKNOWN, ParkedAppWatcher.playback(-1, PlaybackState.STATE_NONE));
        assertEquals(ParkedPlaybackGuard.Playback.UNKNOWN, ParkedAppWatcher.playback(-1, PlaybackState.STATE_BUFFERING));
    }

    @Test public void sharedUidProperty() {
        com.jinyule.mirror.proto.testing.Prop.forAll("shared uid", 100, r -> {
            setUp();
            queue.clear();
            List<String> packages = new ArrayList<>();
            int count = r.nextInt(2, 10);
            for (int i = 0; i < count; i++) {
                packages.add(PKG + i);
                watcher.watchLocked(PKG + i);
            }
            FakeHeld held = new FakeHeld();
            watcher.stopOrHoldLocked(held);
            while (!packages.isEmpty()) {
                watcher.cancelLocked(packages.remove(r.nextInt(packages.size())), "cancel");
                assertEquals(packages.isEmpty(), held.stoppedAt >= 0);
            }
        });
    }
}
