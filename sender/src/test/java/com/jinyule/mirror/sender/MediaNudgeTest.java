package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.view.KeyEvent;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;

/** A34 自动暂停 / 播放（BEHAVIOR-SPEC A34、第 57 节）：确认停下的是自己按停的才发播放，叫错了马上再暂停。 */
public class MediaNudgeTest {
    private static final int PAUSE = KeyEvent.KEYCODE_MEDIA_PAUSE;
    private static final int PLAY = KeyEvent.KEYCODE_MEDIA_PLAY;
    /** 正在放、采不到声音的那个播放器；后台停着、会被媒体键叫醒的另一个 App。 */
    private static final Object VIDEO = 879;
    private static final Object OTHER = 5095;

    /** 假系统：虚拟时钟；媒体键发给 target，隔一会儿才起作用。 */
    private static final class FakeEnv implements MediaNudge.Env {
        long now;
        boolean casting = true;
        final Set<Object> playing = new HashSet<>();
        /** 媒体键的收件人；null 表示没人收。 */
        Object target = VIDEO;
        /** target 收到播放后换成这个播放器（同一个 App 重建了播放器）。 */
        Object restartsAs;
        long pauseMs = 45;
        long playMs = 40;
        /** 前几次暂停没反应（刚被叫醒，还没准备好）。 */
        int ignoredPauses;
        final List<Integer> keys = new ArrayList<>();
        final List<Long> keyTimes = new ArrayList<>();
        final List<String> hints = new ArrayList<>();
        private long seq;
        private final PriorityQueue<long[]> queue =
                new PriorityQueue<>((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        private final List<Runnable> tasks = new ArrayList<>();

        FakeEnv(Object... started) {
            playing.addAll(List.of(started));
        }

        @Override
        public long nowMs() {
            return now;
        }

        @Override
        public Set<Object> playing() {
            return new HashSet<>(playing);
        }

        @Override
        public boolean casting() {
            return casting;
        }

        @Override
        public void sendKey(int keyCode) {
            keys.add(keyCode);
            keyTimes.add(now);
            if (target == null) return;
            if (keyCode == PAUSE) {
                if (playing.contains(target) && ignoredPauses-- > 0) return;
                at(pauseMs, () -> playing.remove(target));
            } else if (playMs >= 0) {
                at(playMs, () -> {
                    if (restartsAs != null) target = restartsAs;
                    playing.add(target);
                });
            }
        }

        void at(long delay, Runnable r) {
            postDelayed(r, delay);
        }

        @Override
        public void postDelayed(Runnable r, long delayMs) {
            tasks.add(r);
            queue.add(new long[] {now + delayMs, seq++, tasks.size() - 1});
        }

        @Override
        public void hint(String text) {
            hints.add(text);
        }

        void runAll() {
            while (!queue.isEmpty()) {
                long[] t = queue.poll();
                now = t[0];
                tasks.get((int) t[2]).run();
            }
        }
    }

    private static MediaNudge run(FakeEnv env) {
        MediaNudge n = new MediaNudge(env);
        assertEquals(MediaNudge.Result.STARTED, n.trigger());
        env.runAll();
        return n;
    }

    // ---------------- 该帮的照样帮 ----------------

    @Test
    public void promptPauseThenPlayRecovers() {
        FakeEnv env = new FakeEnv(VIDEO);
        MediaNudge n = run(env);
        assertEquals(List.of(PAUSE, PLAY), env.keys);
        assertEquals(1, n.recovered());
        assertEquals(Set.of(VIDEO), env.playing);
        assertEquals(List.of(), env.hints);
    }

    /** 两个在播，暂停只停了其中一个：停下的那个要接着放。 */
    @Test
    public void oneOfTwoPlayersIsPausedAndResumed() {
        FakeEnv env = new FakeEnv(VIDEO, 871);
        MediaNudge n = run(env);
        assertEquals(List.of(PAUSE, PLAY), env.keys);
        assertEquals(1, n.recovered());
        assertEquals(Set.of(VIDEO, 871), env.playing);
    }

    // ---------------- 分不清的不发播放 ----------------

    /** 12-22 真机：发暂停后 1141ms 声音自己放完，媒体键的收件人是后台停着的另一个 App。 */
    @Test
    public void soundEndingByItselfMustNotSendPlay() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.target = OTHER;
        env.at(1141, () -> env.playing.remove(VIDEO));
        MediaNudge n = run(env);
        assertEquals(List.of(PAUSE), env.keys);
        assertEquals(0, n.playsSent());
        assertEquals(Set.of(), env.playing);
        assertEquals(List.of(Copy.P_AUDIO_SILENT_TAP_PLAY), env.hints);
    }

    /** 停得慢多半是被我们按停的：只要用户点一下播放，不用再「暂停一下」。 */
    @Test
    public void stoppingAfterPromptWindowIsNotTrusted() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.pauseMs = MediaNudge.PROMPT_MS + 10;
        MediaNudge n = run(env);
        assertEquals(0, n.playsSent());
        assertEquals(List.of(Copy.P_AUDIO_SILENT_TAP_PLAY), env.hints);
    }

    @Test
    public void pauseWithoutEffectNeverSendsPlayAndAsksUser() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.target = OTHER; // 键落到了一个本来就停着的 App
        MediaNudge n = run(env);
        assertEquals(List.of(PAUSE), env.keys);
        assertFalse(env.keys.contains(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
        assertEquals(0, n.playsSent());
        assertEquals(List.of(Copy.P_AUDIO_SILENT_PAUSE_PLAY), env.hints);
    }

    /** 停下后冒出了别的播放器（下一段、一声音效）：不发播放，但被按停的还停着，要告诉用户点一下播放。 */
    @Test
    public void otherSoundAfterPauseSendsNoPlayButTellsUser() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.at(200, () -> env.playing.add(OTHER));
        MediaNudge n = run(env);
        assertEquals(List.of(PAUSE), env.keys);
        assertEquals(0, n.playsSent());
        assertEquals(List.of(Copy.P_AUDIO_SILENT_TAP_PLAY), env.hints);
    }

    /** 停下的自己马上又播了（用户手快点了播放）：什么都不用做，也不用说。 */
    @Test
    public void pausedPlayerResumingItselfNeedsNothing() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.at(200, () -> env.playing.add(VIDEO));
        MediaNudge n = run(env);
        assertEquals(List.of(PAUSE), env.keys);
        assertEquals(0, n.playsSent());
        assertEquals(List.of(), env.hints);
    }

    /** 停止投屏（或锁屏）和自动暂停撞在一起：App 可能是因为切到镜投才停的，不能再叫它在后台放。 */
    @Test
    public void castEndingBeforePlaySendsNoPlay() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.at(200, () -> env.casting = false);
        MediaNudge n = run(env);
        assertEquals(List.of(PAUSE), env.keys);
        assertEquals(0, n.playsSent());
        assertEquals(List.of(Copy.P_AUDIO_SILENT_TAP_PLAY), env.hints);
        assertEquals(MediaNudge.Result.DONE, n.trigger());
        assertEquals("投屏结束后不再开始", 1, env.keys.size());
    }

    // ---------------- 发了播放以后的兜底 ----------------

    /** 声音恰好在发暂停后 100ms 自己放完，分不出来；播放键叫醒了另一个 App（真机从发键到出声约 0.84 秒）。 */
    @Test
    public void wrongAppIsPausedAgainRightAway() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.target = OTHER;
        env.playMs = 840;
        env.at(100, () -> env.playing.remove(VIDEO));
        MediaNudge n = run(env);
        assertEquals(List.of(PAUSE, PLAY, PAUSE), env.keys);
        long heard = env.keyTimes.get(2) + env.pauseMs - (env.keyTimes.get(1) + env.playMs);
        assertTrue("外放了 " + heard + "ms", heard <= 100);
        assertEquals(1, n.misfires());
        assertEquals(0, n.recovered());
        assertEquals(Set.of(), env.playing);
        assertEquals(List.of(Copy.P_AUDIO_SILENT_PAUSE_PLAY), env.hints);
    }

    @Test
    public void wrongAppIgnoringFirstPausesIsPausedUntilQuiet() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.target = OTHER;
        env.ignoredPauses = 2;
        env.at(100, () -> env.playing.remove(VIDEO));
        run(env);
        assertEquals(List.of(PAUSE, PLAY, PAUSE, PAUSE, PAUSE), env.keys);
        assertEquals(Set.of(), env.playing);
    }

    /** 停一下又接着放（刚起来还在缓冲）：静够 1 秒才算完。 */
    @Test
    public void wrongAppStartingAgainIsPausedAgain() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.target = OTHER;
        env.at(100, () -> env.playing.remove(VIDEO));
        env.at(1200, () -> env.playing.add(OTHER));
        run(env);
        assertEquals(List.of(PAUSE, PLAY, PAUSE, PAUSE), env.keys);
        assertEquals(Set.of(), env.playing);
    }

    @Test
    public void repauseGivesUpAfterLimit() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.target = OTHER;
        env.ignoredPauses = 100;
        env.at(100, () -> env.playing.remove(VIDEO));
        run(env);
        assertEquals(2 + MediaNudge.MAX_REPAUSE, env.keys.size());
        assertEquals(1, env.hints.size());
    }

    /** 播放键发出去以后投屏结束了，叫错的 App 也要停住。 */
    @Test
    public void wrongAppIsPausedEvenAfterCastEnds() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.target = OTHER;
        env.playMs = 840;
        env.at(100, () -> env.playing.remove(VIDEO));
        env.at(700, () -> env.casting = false);
        run(env);
        assertEquals(List.of(PAUSE, PLAY, PAUSE), env.keys);
        assertEquals(Set.of(), env.playing);
        assertEquals("投屏已经结束，不再提示", List.of(), env.hints);
    }

    /** 同一个 App 重建了播放器：认不出，按叫错处理，停住并请用户自己播（宁可少帮一次）。 */
    @Test
    public void rebuiltPlayerIsTreatedAsStranger() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.restartsAs = 1443;
        MediaNudge n = run(env);
        assertEquals(List.of(PAUSE, PLAY, PAUSE), env.keys);
        assertEquals(1, n.misfires());
        assertEquals(1, env.hints.size());
    }

    /** 播放键没见效果：补一次暂停撤回它，免得哪个 App 几秒后才被叫醒。 */
    @Test
    public void playWithoutRecoveryIsTakenBackAndAsksUserToTapPlay() {
        FakeEnv env = new FakeEnv(VIDEO);
        env.playMs = -1;
        MediaNudge n = run(env);
        assertEquals(List.of(PAUSE, PLAY, PAUSE), env.keys);
        assertEquals(0, n.recovered());
        assertEquals(List.of(Copy.P_AUDIO_SILENT_TAP_PLAY), env.hints);
    }

    // ---------------- 次数 ----------------

    @Test
    public void nothingPlayingSendsNoKey() {
        FakeEnv env = new FakeEnv();
        MediaNudge n = new MediaNudge(env);
        assertEquals(MediaNudge.Result.NOTHING_PLAYING, n.trigger());
        env.runAll();
        assertEquals(List.of(), env.keys);
        assertEquals(0, n.used());
    }

    @Test
    public void busyWhileInProgress() {
        FakeEnv env = new FakeEnv(VIDEO);
        MediaNudge n = new MediaNudge(env);
        n.trigger();
        assertEquals(MediaNudge.Result.BUSY, n.trigger());
        env.runAll();
        assertEquals(1, n.used());
    }

    @Test
    public void perSessionLimitThenOneHintThenQuiet() {
        FakeEnv env = new FakeEnv(VIDEO);
        MediaNudge n = new MediaNudge(env);
        for (int i = 0; i < MediaNudge.MAX_PER_SESSION; i++) {
            assertEquals(MediaNudge.Result.STARTED, n.trigger());
            env.runAll();
        }
        int keys = env.keys.size();
        assertEquals(MediaNudge.Result.HANDED_TO_USER, n.trigger());
        assertEquals(MediaNudge.Result.DONE, n.trigger());
        env.runAll();
        assertEquals("用完后不再发键", keys, env.keys.size());
        assertEquals(MediaNudge.MAX_PER_SESSION, n.used());
        assertEquals(List.of(Copy.P_AUDIO_SILENT_PAUSE_PLAY), env.hints);
    }

    /** ee726126：自然结束不能当作自己暂停成功，尤其媒体键收件人已经变了。 */
    @Test public void lateStopProperty() {
        com.jinyule.mirror.proto.testing.Prop.forAll("media nudge", 200, r -> {
            FakeEnv env = new FakeEnv(VIDEO);
            env.target = OTHER;
            env.at(r.nextInt(301, 2000), () -> env.playing.remove(VIDEO));
            MediaNudge nudge = run(env);
            assertEquals(List.of(PAUSE), env.keys);
            assertEquals(0, nudge.playsSent());
            assertFalse(env.playing.contains(OTHER));
        });
    }
}
