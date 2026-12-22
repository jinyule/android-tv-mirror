package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.media.AudioAttributes;
import android.media.AudioManager;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.util.List;
import java.util.Set;

/** 用各版本系统自己的播放配置对象核对：只数会被采集的用途，同一个播放器两次读到的相等（第 57 节）。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {29, 30, 33, 36})
public class PlayingTrackerFrameworkTest {
    private static AudioAttributes usage(int u) {
        return new AudioAttributes.Builder().setUsage(u).build();
    }

    @Test
    public void countsCapturableUsagesAndIsStable() {
        AudioManager am = RuntimeEnvironment.getApplication().getSystemService(AudioManager.class);
        assertTrue(PlayingTracker.active(am).isEmpty());
        Shadows.shadowOf(am).setActivePlaybackConfigurationsFor(List.of(usage(AudioAttributes.USAGE_MEDIA)));
        Set<Object> first = PlayingTracker.active(am);
        assertEquals(1, first.size());
        assertEquals(first, PlayingTracker.active(am));
        Shadows.shadowOf(am).setActivePlaybackConfigurationsFor(List.of(usage(AudioAttributes.USAGE_ALARM),
                usage(AudioAttributes.USAGE_NOTIFICATION)));
        assertTrue("闹钟、通知音不算", PlayingTracker.active(am).isEmpty());
    }
}
