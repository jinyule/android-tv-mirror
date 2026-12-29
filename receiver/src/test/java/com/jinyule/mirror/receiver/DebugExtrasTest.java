package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Intent;
import android.content.pm.ApplicationInfo;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import java.io.File;
import java.nio.file.Files;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemProperties;
import org.robolectric.util.ReflectionHelpers;

/** 调试入口：首次引导、故障注入与音频对照。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class DebugExtrasTest {
    private static Intent withExtra(boolean v) {
        return new Intent().putExtra(DebugExtras.EXTRA_FIRST_GUIDE, v);
    }

    @Test
    public void debugBuildHonorsExtra() {
        assertTrue(DebugExtras.forceFirstGuide(ApplicationInfo.FLAG_DEBUGGABLE, withExtra(true)));
        assertFalse(DebugExtras.forceFirstGuide(ApplicationInfo.FLAG_DEBUGGABLE, withExtra(false)));
        assertFalse(DebugExtras.forceFirstGuide(ApplicationInfo.FLAG_DEBUGGABLE, new Intent()));
        assertFalse(DebugExtras.forceFirstGuide(ApplicationInfo.FLAG_DEBUGGABLE, null));
    }

    @Test
    public void releaseBuildIgnoresExtra() {
        assertFalse(DebugExtras.forceFirstGuide(0, withExtra(true)));
        // 其它 flag 不算 debug
        assertFalse(DebugExtras.forceFirstGuide(ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_HAS_CODE,
                withExtra(true)));
    }

    /** release 构建先判 debug：Intent 里的 extra 一个都不读（外部塞的 Parcelable 不会被反序列化）。 */
    @Test
    public void releaseBuildDoesNotTouchIntent() {
        Intent spy = new Intent() {
            @Override
            public boolean getBooleanExtra(String name, boolean defaultValue) {
                throw new AssertionError("release 不应读 extra");
            }
        };
        assertFalse(DebugExtras.forceFirstGuide(0, spy));
    }

    /** 假装读不到解码器清单：只在 debug 包里算数。 */
    @Test
    public void mediaDelayOnlyInDebugBuilds() {
        int debug = ApplicationInfo.FLAG_DEBUGGABLE;
        assertEquals(-1, DebugExtras.mediaDelayMs(debug, " stuck\n"));
        assertEquals(12_000, DebugExtras.mediaDelayMs(debug, "12"));
        for (String p : new String[] {null, "", "0", "-5", "abc"}) assertEquals(0, DebugExtras.mediaDelayMs(debug, p));
        assertEquals(0, DebugExtras.mediaDelayMs(0, "stuck"));
        assertEquals(0, DebugExtras.mediaDelayMs(ApplicationInfo.FLAG_SYSTEM, "12"));
    }

    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    /** 仅用合成样本和临时目录。检查 Debug 的对照开关与实际写入的 PCM。 */
    @Test
    @Config(sdk = {19, 21})
    public void debugAudioControlsAndDump() throws Exception {
        assertTrue(BuildConfig.DEBUG);
        ShadowSystemProperties.override("debug.mirror.audio_dump_s", "1");
        ShadowSystemProperties.override("debug.mirror.audio_legacy", "1");
        ShadowSystemProperties.override("debug.mirror.audio_target_ms", "275");
        AudioTimeline time = new AudioTimeline();
        AudioPipeline.Host host = new AudioPipeline.Host() {
            @Override public boolean isQualityMode() { return false; }
            @Override public boolean audioIsMasterClock() { return false; }
            @Override public void onAudioPlaying() {}
        };
        AudioPipeline p = new AudioPipeline(host, new Stats(), new PlayoutClock(), tmp.getRoot(),
                (rate, channels) -> new AudioRealClockTest.HalSink(time), time);
        byte[] pcm = new byte[480 * 4];
        for (int i = 0; i < pcm.length; i++) pcm[i] = (byte) i;
        time.start(p);
        try {
            assertEquals(275000, p.targetUs());
            assertEquals(Boolean.TRUE, ReflectionHelpers.getField(p, "legacy"));
            p.enqueue(new Message(Protocol.AUDIO_DATA, 0, time.nowUs(), pcm.clone()));
            time.sleep(1);
        } finally {
            time.stop(p);
        }
        assertArrayEquals(pcm, Files.readAllBytes(new File(tmp.getRoot(), "audio_dump.pcm").toPath()));
    }

    @Test
    @Config(sdk = {19, 21})
    public void debugVideoLayerControls() {
        ShadowSystemProperties.override("debug.mirror.vo_fail", "proc");
        ShadowSystemProperties.override("debug.mirror.vo_pace_ms", "85");
        HiVoVideoPipeline video = new HiVoVideoPipeline(null, new Stats(), new PlayoutClock(), true, 60000);
        assertEquals("proc", ReflectionHelpers.getField(video, "debugFail"));
        assertEquals(85000, video.follow().paceUs());
    }
}
