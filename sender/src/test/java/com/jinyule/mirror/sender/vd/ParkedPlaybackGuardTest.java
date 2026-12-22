package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

/**
 * DAY2 新问题 A：单独投 B 站正在播的视频 → 停止。镜投按 StopPlan 先暂停（生效了）、再把任务退到手机后台，可 B 站换屏后
 * 重建播放页，约 1.5 秒后在手机后台自己接着播（扬声器）。下面用一个假 App 按真机时间线走一遍收尾。
 */
public class ParkedPlaybackGuardTest {
    /** 真机：13:05:56.943 移回手机 → 58.423 AudioTrack start，约 1480 ms。 */
    private static final long RESUME_AFTER_PARK_MS = 1_480;

    /** 假 App：在虚拟屏上播着；收到暂停就停；换到手机屏时重建播放页，之前「在播过」就过一会儿自己接着播。 */
    private static final class RebuildingApp {
        boolean playing = true;
        /** 换屏重建时恢复的播放状态（B 站把「在播」记在页面状态里，暂停被重建丢掉）。 */
        boolean wasPlayingWhenCast = true;
        long resumeAt = -1;
        int pausesReceived;
        /** 每次重建都会接着播（极端的 App），否则只在换屏那次。 */
        boolean resumesEveryTime;

        void pause() {
            playing = false;
            resumeAt = -1;
            pausesReceived++;
            if (resumesEveryTime) resumeAt = Long.MIN_VALUE;
        }

        void movedToPhone(long now) {
            if (wasPlayingWhenCast) resumeAt = now + RESUME_AFTER_PARK_MS;
        }

        void advance(long now) {
            if (resumeAt == Long.MIN_VALUE) resumeAt = now + 300;
            if (resumeAt >= 0 && now >= resumeAt) {
                playing = true;
                resumeAt = -1;
            }
        }
    }

    /** 时间线：按 StopPlan 走一遍（SETTLE 各 300 ms），withGuard 时在退到手机后台那一刻开始盯，看 10 秒。返回最后在不在播。 */
    private static boolean runStop(RebuildingApp app, boolean withGuard, boolean[] everPlayedAfterSettle) {
        List<StopPlan.Step> plan = StopPlan.plan(false, true, true, true, false);
        long t = 0;
        ParkedPlaybackGuard guard = null;
        long nextTick = Long.MAX_VALUE;
        for (StopPlan.Step step : plan) {
            switch (step) {
                case PAUSE_MEDIA:
                    app.pause();
                    break;
                case SETTLE:
                    t += StopPlan.SETTLE_MS;
                    break;
                case PARK_ON_PHONE:
                    app.movedToPhone(t);
                    if (withGuard) {
                        guard = new ParkedPlaybackGuard(t);
                        nextTick = t + ParkedPlaybackGuard.POLL_MS;
                    }
                    break;
                default:
                    break;
            }
            app.advance(t);
        }
        for (long now = t; now <= 10_000; now += 10) {
            app.advance(now);
            if (guard != null && now >= nextTick) {
                ParkedPlaybackGuard.Action a = guard.tick(now, app.playing, false);
                if (a == ParkedPlaybackGuard.Action.PAUSE) app.pause();
                if (a == ParkedPlaybackGuard.Action.DONE) guard = null;
                else nextTick = now + ParkedPlaybackGuard.POLL_MS;
            }
            if (app.playing && everPlayedAfterSettle != null) everPlayedAfterSettle[0] = true;
        }
        return app.playing;
    }

    /** 修前：只有停止前那一次暂停，B 站在手机后台接着播（这就是真机日志里的 AudioTrack start）。 */
    @Test
    public void withoutRecheckAppResumesOnPhone() {
        assertTrue(runStop(new RebuildingApp(), false, null));
    }

    /** 修后：退到手机后台后盯着，接着播就再暂停一次，10 秒时没在播。 */
    @Test
    public void recheckAfterParkPausesAgain() {
        RebuildingApp app = new RebuildingApp();
        assertFalse(runStop(app, true, null));
        assertEquals("停止前一次 + 补发一次", 2, app.pausesReceived);
    }

    /** 本来就停着的（B 站停在首页信息流）：不补发暂停。 */
    @Test
    public void appThatStaysQuietIsLeftAlone() {
        RebuildingApp app = new RebuildingApp();
        app.wasPlayingWhenCast = false;
        assertFalse(runStop(app, true, null));
        assertEquals(1, app.pausesReceived);
    }

    /** 每次都自己接着播的 App：最多补发 MAX_PAUSES 次，不死循环。 */
    @Test
    public void boundedForAppThatKeepsResuming() {
        RebuildingApp app = new RebuildingApp();
        app.resumesEveryTime = true;
        runStop(app, true, null);
        assertEquals(1 + ParkedPlaybackGuard.MAX_PAUSES, app.pausesReceived);
    }

    @Test
    public void windowAndQuietPeriod() {
        ParkedPlaybackGuard g = new ParkedPlaybackGuard(1_000);
        assertEquals(ParkedPlaybackGuard.Action.WAIT, g.tick(1_150, false, false));
        // 2.5 秒时接着播：补发暂停
        assertEquals(ParkedPlaybackGuard.Action.PAUSE, g.tick(3_500, true, false));
        // 暂停刚发出去还显示在播：不重复发
        assertEquals(ParkedPlaybackGuard.Action.WAIT, g.tick(3_700, true, false));
        // 过了窗口，但补发后还没静够
        assertEquals(ParkedPlaybackGuard.Action.WAIT, g.tick(4_200, false, false));
        assertEquals(ParkedPlaybackGuard.Action.DONE, g.tick(5_000, false, false));
        assertTrue(g.settled());
        assertEquals(1, g.pauses());
        assertEquals(ParkedPlaybackGuard.Action.DONE, g.tick(5_100, true, false));
    }

    @Test
    public void userOpeningItOnPhoneStopsWatching() {
        ParkedPlaybackGuard g = new ParkedPlaybackGuard(0);
        assertEquals(ParkedPlaybackGuard.Action.DONE, g.tick(800, true, true));
        assertTrue(g.settled());
        assertEquals(0, g.pauses());
    }

    @Test
    public void hardCap() {
        ParkedPlaybackGuard g = new ParkedPlaybackGuard(0);
        assertEquals(ParkedPlaybackGuard.Action.PAUSE, g.tick(2_000, true, false));
        assertEquals(ParkedPlaybackGuard.Action.PAUSE, g.tick(3_400, true, false));
        assertEquals(ParkedPlaybackGuard.Action.DONE, g.tick(ParkedPlaybackGuard.MAX_MS, false, false));
        g = new ParkedPlaybackGuard(0);
        assertEquals(ParkedPlaybackGuard.Action.DONE, g.tick(ParkedPlaybackGuard.MAX_MS + 1, true, false));
        assertFalse(g.settled());
    }

    /** 快到上限才开播、被停住：照样静够 1.5 秒才收，不在上限那一刻就撤。 */
    @Test
    public void pauseJustBeforeMaxStillGetsQuietPeriod() {
        long max = ParkedPlaybackGuard.MAX_MS;
        ParkedPlaybackGuard g = new ParkedPlaybackGuard(0);
        assertEquals(ParkedPlaybackGuard.Action.PAUSE, g.tick(max - 100, true, false));
        assertEquals(ParkedPlaybackGuard.Action.WAIT, g.tick(max + 50, false, false));
        assertEquals(ParkedPlaybackGuard.Action.DONE, g.tick(max - 100 + ParkedPlaybackGuard.QUIET_AFTER_PAUSE_MS, false, false));
        assertTrue(g.settled());
    }

    /** DAY2 检视 Major 1：读不到播放状态不算停稳，窗口过了也接着盯，到最长时限收工且 settled 为假。 */
    @Test
    public void unknownIsNotSettled() {
        ParkedPlaybackGuard.Playback u = ParkedPlaybackGuard.Playback.UNKNOWN;
        ParkedPlaybackGuard g = new ParkedPlaybackGuard(0);
        assertEquals(ParkedPlaybackGuard.Action.WAIT, g.tick(150, u, false));
        assertEquals(ParkedPlaybackGuard.Action.WAIT, g.tick(ParkedPlaybackGuard.WINDOW_MS + 150, u, false));
        assertEquals(ParkedPlaybackGuard.Action.WAIT, g.tick(ParkedPlaybackGuard.MAX_MS - 1, u, false));
        assertEquals(ParkedPlaybackGuard.Action.DONE, g.tick(ParkedPlaybackGuard.MAX_MS, u, false));
        assertFalse(g.settled());
        assertTrue(g.endedUnknown());
        assertEquals(0, g.pauses());
        assertEquals(4, g.unknowns());
    }

    /** 中途读到了、确认没在播：没见它开播过，照样盯到上限，收工时算停稳（settled）。 */
    @Test
    public void unknownThenQuietSettlesAtMax() {
        ParkedPlaybackGuard g = new ParkedPlaybackGuard(0);
        assertEquals(ParkedPlaybackGuard.Action.WAIT, g.tick(ParkedPlaybackGuard.WINDOW_MS, ParkedPlaybackGuard.Playback.UNKNOWN, false));
        assertEquals(ParkedPlaybackGuard.Action.WAIT, g.tick(ParkedPlaybackGuard.WINDOW_MS + 150, ParkedPlaybackGuard.Playback.QUIET, false));
        assertEquals(ParkedPlaybackGuard.Action.DONE, g.tick(ParkedPlaybackGuard.MAX_MS, ParkedPlaybackGuard.Playback.QUIET, false));
        assertTrue(g.settled());
        assertFalse(g.endedUnknown());
    }
}
