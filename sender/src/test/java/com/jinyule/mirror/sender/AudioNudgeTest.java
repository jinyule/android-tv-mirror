package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.os.Looper;
import android.view.KeyEvent;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAudioManager;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowToast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * A34 自动暂停 / 播放的接线（第 57 节）：从 {@link ProjectionCaptureSources} 走到系统的媒体键和提示。
 * 决策本身在 {@link MediaNudgeTest}。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class AudioNudgeTest {
    private static final int PAUSE = KeyEvent.KEYCODE_MEDIA_PAUSE;
    private static final int PLAY = KeyEvent.KEYCODE_MEDIA_PLAY;

    private Application app;
    private ShadowAudioManager audio;
    private ProjectionCaptureSources sources;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        audio = Shadows.shadowOf(app.getSystemService(AudioManager.class));
        sources = new ProjectionCaptureSources(app, null);
    }

    /** 列表里换成这些用途的播放器；媒体音频流有没有声由 active 定。 */
    private void playing(boolean active, int... usages) {
        List<AudioAttributes> l = new ArrayList<>();
        for (int u : usages) l.add(new AudioAttributes.Builder().setUsage(u).build());
        audio.setActivePlaybackConfigurationsFor(l);
        audio.setIsMusicActive(active);
    }

    /** 发出去的媒体键（只数按下）。 */
    private List<Integer> keys() {
        List<Integer> out = new ArrayList<>();
        for (KeyEvent e : audio.getDispatchedMediaKeyEvents()) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) out.add(e.getKeyCode());
        }
        return out;
    }

    private static void pass(long ms) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS);
    }

    private void silent() {
        sources.nudge.onSilentWhilePlaying();
        ShadowLooper.idleMainLooper();
    }

    // ---------------- 有没有采不到的媒体声音 ----------------

    @Test
    public void mediaPlayerInListCountsAsPlaying() {
        playing(true, AudioAttributes.USAGE_MEDIA);
        assertTrue(sources.nudge.othersPlaying());
        audio.setIsMusicActive(false);
        assertFalse(sources.nudge.othersPlaying());
    }

    /** Android 14 起：媒体流在出声、列表里数不到，是 App 自己静了音（列表页预览），不算（检视 M5）。 */
    @Test
    @Config(sdk = {34, 36})
    public void emptyListMeansSelfMutedFromAndroid14() {
        playing(true);
        assertFalse(sources.nudge.othersPlaying());
        silent();
        pass(5_000);
        assertEquals(List.of(), keys());
        assertEquals(0, ShadowToast.shownToastCount());
    }

    /** 13 及以下静音的也在列表里，整张列表是空的只能是读不到：只提示一次，不发键。 */
    @Test
    @Config(sdk = {29, 30, 33})
    public void unreadableListOnOldAndroidHintsOnceWithoutKeys() {
        playing(true);
        assertTrue(sources.nudge.othersPlaying());
        silent();
        pass(5_000);
        silent();
        pass(5_000);
        assertEquals(List.of(), keys());
        assertEquals(1, ShadowToast.shownToastCount());
        assertEquals(Copy.P_AUDIO_SILENT_PAUSE_PLAY, ShadowToast.getTextOfLatestToast());

        // 没占用自动暂停的次数：之后读到了照常按
        playing(true, AudioAttributes.USAGE_MEDIA);
        silent();
        assertEquals(List.of(PAUSE), keys());
    }

    /** 列表里有别的用途（导航播报）说明读得到，只是没有媒体在播。 */
    @Test
    @Config(sdk = 33)
    public void otherUsageOnOldAndroidIsNotUnreadable() {
        playing(true, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE);
        assertFalse(sources.nudge.othersPlaying());
    }

    @Test
    @Config(sdk = 33)
    public void unreadableAfterCastEndedSaysNothing() {
        playing(true);
        sources.release();
        silent();
        assertEquals(0, ShadowToast.shownToastCount());
    }

    // ---------------- 发键与投屏结束 ----------------

    @Test
    public void pausesThenPlays() {
        playing(true, AudioAttributes.USAGE_MEDIA);
        silent();
        assertEquals(List.of(PAUSE), keys());
        playing(false);
        pass(MediaNudge.POLL_MS + MediaNudge.PLAY_DELAY_MS + 50);
        assertEquals(List.of(PAUSE, PLAY), keys());
    }

    /** 暂停和播放之间投屏结束了：不能再叫 App 在后台放起来，之后也不再开始（检视 M6）。 */
    @Test
    public void releaseBeforePlaySendsNoPlay() {
        playing(true, AudioAttributes.USAGE_MEDIA);
        silent();
        playing(false);
        sources.release();
        pass(10_000);
        assertEquals(List.of(PAUSE), keys());

        playing(true, AudioAttributes.USAGE_MEDIA);
        silent();
        pass(10_000);
        assertEquals("投屏结束后不再开始", List.of(PAUSE), keys());
    }

    /** 发了播放以后投屏结束：谁也没起来时仍要补发暂停，不能被收尾截断（检视 M8）。 */
    @Test
    public void releaseAfterPlayStillSendsFinalPause() {
        playing(true, AudioAttributes.USAGE_MEDIA);
        silent();
        playing(false);
        pass(MediaNudge.POLL_MS + MediaNudge.PLAY_DELAY_MS + 50);
        assertEquals(List.of(PAUSE, PLAY), keys());
        sources.release();
        pass(MediaNudge.PLAY_WAIT_MS + 5_000);
        assertEquals(PAUSE, (int) keys().get(2));
    }

    // ---------------- 从采集走过来 ----------------

    /** 采集一直是全零、有媒体在播：从音频管线一直走到发暂停；debug 包开始时记一行，不说是哪个 App。 */
    @Test
    public void silentCaptureReachesMediaKeyAndLogsStart() throws Exception {
        playing(true, AudioAttributes.USAGE_MEDIA);
        long blocks = (AudioPipeline.SILENT_FRAMES + AudioPipeline.POLL_FRAMES) / AudioPipeline.BLOCK_FRAMES + 10;
        AudioPipeline p = sources.createAudio(new Zeros(blocks * AudioPipeline.BLOCK_BYTES));
        p.start();
        for (int i = 0; i < 500 && keys().isEmpty(); i++) {
            Thread.sleep(10);
            ShadowLooper.idleMainLooper();
        }
        p.stop();
        assertEquals(List.of(PAUSE), keys());
        List<String> starts = new ArrayList<>();
        for (ShadowLog.LogItem l : ShadowLog.getLogs()) {
            if (l.msg.contains("开始采集声音")) starts.add(l.msg);
        }
        assertEquals(1, starts.size());
        assertTrue(starts.get(0), starts.get(0).endsWith("在播 1 个，媒体声有"));
    }

    private static final class Zeros implements PcmSource {
        private long left;

        Zeros(long bytes) {
            left = bytes;
        }

        @Override
        public void start() {
        }

        @Override
        public int read(byte[] buf, int off, int len) {
            if (left <= 0) return -1;
            int n = (int) Math.min(len, left);
            java.util.Arrays.fill(buf, off, off + n, (byte) 0);
            left -= n;
            return n;
        }

        @Override
        public boolean timestamp(long[] out) {
            return false;
        }

        @Override
        public void release() {
        }
    }
}
