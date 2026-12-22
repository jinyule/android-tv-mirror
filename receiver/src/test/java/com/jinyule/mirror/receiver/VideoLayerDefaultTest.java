package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 管线选择：4.4（API 19/20）检测到海思视频层能力时缺省走视频层，否则走 MediaCodec；
 * 5.0+ 缺省走视频层；
 * debug.mirror.vo=0 / 1 在任何版本上都能强制。
 */
public class VideoLayerDefaultTest {

    @Test
    public void kitkatDefaultsToMediaCodec() {
        assertFalse(Session.useVideoLayer(19, ""));
        assertFalse(Session.useVideoLayer(20, ""));
        assertFalse(Session.useVideoLayer(19, null));
        assertFalse(Session.useVideoLayer(19, "  "));
    }

    @Test
    public void kitkatUsesVideoLayerWhenHiSiliconIsAvailable() {
        assertTrue(Session.useVideoLayer(19, "", true));
        assertTrue(Session.useVideoLayer(20, "  ", true));
    }

    @Test
    public void kitkatStaysMediaCodecWhenVideoLayerIsUnavailable() {
        assertFalse(Session.useVideoLayer(19, "", false));
        assertFalse(Session.useVideoLayer(20, null, false));
    }

    @Test
    public void lollipopAndUpDefaultToVideoLayer() {
        assertTrue(Session.useVideoLayer(21, ""));
        assertTrue(Session.useVideoLayer(22, null));
        assertTrue(Session.useVideoLayer(28, " "));
    }

    @Test
    public void propZeroForcesMediaCodecEverywhere() {
        assertFalse(Session.useVideoLayer(19, "0"));
        assertFalse(Session.useVideoLayer(21, "0"));
        assertFalse(Session.useVideoLayer(21, " 0\n"));
    }

    @Test
    public void propOneForcesVideoLayerEverywhere() {
        assertTrue(Session.useVideoLayer(19, "1"));
        assertTrue(Session.useVideoLayer(20, " 1 "));
        assertTrue(Session.useVideoLayer(21, "1"));
    }

    @Test
    public void otherValuesFollowSdkDefault() {
        // 以前「不是 0 就走视频层」：4.4 上 setprop 成别的值不再强制视频层，只有 1 才强制
        assertFalse(Session.useVideoLayer(19, "yes"));
        assertTrue(Session.useVideoLayer(21, "yes"));
    }
}
