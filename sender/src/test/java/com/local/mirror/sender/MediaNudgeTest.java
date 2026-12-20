package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import android.view.KeyEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import org.junit.Test;

/** A34 自动暂停 / 播放：暂停生效才发播放、暂停没效果不发播放、播放没恢复请用户点播放、每会话次数上限。 */
public class MediaNudgeTest {
    /** 假系统：按虚拟时钟执行延时任务；媒体键按脚本改变在播个数。 */
    private static final class FakeEnv implements MediaNudge.Env {
        long now;
        int playing;
        /** 收到暂停后多少毫秒在播个数减 1；<0 表示暂停没效果。 */
        long pauseEffectMs = 200;
        /** 收到播放后多少毫秒在播个数恢复；<0 表示播放没效果。 */
        long playEffectMs = 200;
        final List<Integer> keys = new ArrayList<>();
        final List<String> hints = new ArrayList<>();
        private long seq;
        private final PriorityQueue<long[]> queue = new PriorityQueue<>((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        private final List<Runnable> tasks = new ArrayList<>();

        @Override
        public int playingCount() {
            return playing;
        }

        @Override
        public void sendKey(int keyCode) {
            keys.add(keyCode);
            if (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE && pauseEffectMs >= 0) {
                postDelayed(() -> playing--, pauseEffectMs);
            } else if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY && playEffectMs >= 0) {
                postDelayed(() -> playing++, playEffectMs);
            }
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

    @Test
    public void pauseTakesEffectThenPlayIsSentAndRecovers() {
        FakeEnv env = new FakeEnv();
        env.playing = 1;
        MediaNudge n = new MediaNudge(env);
        assertEquals(MediaNudge.Result.STARTED, n.trigger());
        env.runAll();
        assertEquals(List.of(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY), env.keys);
        assertEquals(1, n.recovered());
        assertEquals(1, env.playing);
        assertEquals(List.of(), env.hints);
    }

    @Test
    public void pauseWithoutEffectNeverSendsPlayAndAsksUser() {
        FakeEnv env = new FakeEnv();
        env.playing = 1;
        env.pauseEffectMs = -1; // 暂停落到了一个本来就暂停着的 App
        MediaNudge n = new MediaNudge(env);
        n.trigger();
        env.runAll();
        assertEquals(List.of(KeyEvent.KEYCODE_MEDIA_PAUSE), env.keys);
        assertFalse(env.keys.contains(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
        assertEquals(0, n.playsSent());
        assertEquals(List.of(Copy.P_AUDIO_SILENT_PAUSE_PLAY), env.hints);
    }

    @Test
    public void pauseTooLateCountsAsNoEffect() {
        FakeEnv env = new FakeEnv();
        env.playing = 1;
        env.pauseEffectMs = MediaNudge.PAUSE_WAIT_MS + 500;
        MediaNudge n = new MediaNudge(env);
        n.trigger();
        env.runAll();
        assertEquals(0, n.playsSent());
        assertEquals(List.of(Copy.P_AUDIO_SILENT_PAUSE_PLAY), env.hints);
    }

    @Test
    public void playWithoutRecoveryAsksUserToTapPlay() {
        FakeEnv env = new FakeEnv();
        env.playing = 1;
        env.playEffectMs = -1;
        MediaNudge n = new MediaNudge(env);
        n.trigger();
        env.runAll();
        assertEquals(List.of(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY), env.keys);
        assertEquals(0, n.recovered());
        assertEquals(List.of(Copy.P_AUDIO_SILENT_TAP_PLAY), env.hints);
    }

    @Test
    public void nothingPlayingSendsNoKey() {
        FakeEnv env = new FakeEnv();
        env.playing = 0;
        MediaNudge n = new MediaNudge(env);
        assertEquals(MediaNudge.Result.NOTHING_PLAYING, n.trigger());
        env.runAll();
        assertEquals(List.of(), env.keys);
        assertEquals(0, n.used());
    }

    @Test
    public void busyWhileInProgress() {
        FakeEnv env = new FakeEnv();
        env.playing = 1;
        MediaNudge n = new MediaNudge(env);
        n.trigger();
        assertEquals(MediaNudge.Result.BUSY, n.trigger());
        env.runAll();
        assertEquals(1, n.used());
    }

    @Test
    public void perSessionLimitThenOneHintThenQuiet() {
        FakeEnv env = new FakeEnv();
        env.playing = 1;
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
}
