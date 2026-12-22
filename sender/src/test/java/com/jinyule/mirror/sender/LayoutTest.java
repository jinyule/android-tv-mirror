package com.jinyule.mirror.sender;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import com.jinyule.mirror.proto.Protocol;

import org.junit.Test;

public class LayoutTest {
    private static final float[] FULL = BlackBarDetector.FULL;
    /** 20:9 横屏（2800x1260）里居中 16:9 视频：左右各 280 像素黑边。 */
    private static final float[] VIDEO_16_9 = {0.1f, 0f, 0.9f, 1f};

    private static int[] enc(VideoPipeline.Layout l) {
        return new int[] {l.encW, l.encH};
    }

    @Test
    public void croppedLandscapeVideoFillsBox() {
        assertArrayEquals(new int[] {1920, 1080},
                enc(VideoPipeline.layout(2800, 1260, VIDEO_16_9, Protocol.FIT_CONTAIN, 1920, 1080)));
        assertArrayEquals(new int[] {1280, 720},
                enc(VideoPipeline.layout(2800, 1260, VIDEO_16_9, Protocol.FIT_CONTAIN, 1280, 720)));
        // VirtualDisplay 要够大：裁出来的 2240x1260 区域缩到 1920x1080，VD 为 2400x1080
        VideoPipeline.Layout l = VideoPipeline.layout(2800, 1260, VIDEO_16_9, Protocol.FIT_CONTAIN, 1920, 1080);
        assertEquals(2400, l.vdW);
        assertEquals(1080, l.vdH);
    }

    @Test
    public void portraitAppWithLandscapeVideoCropsToVideo() {
        // 竖屏 1260x2800，中间 1260x709 是视频
        float[] c = {0f, 1045f / 2800, 1f, 1754f / 2800};
        assertArrayEquals(new int[] {1248, 704},
                enc(VideoPipeline.layout(1260, 2800, c, Protocol.FIT_CONTAIN, 1920, 1080)));
    }

    @Test
    public void fitModesOnFullWidthLandscapeApp() {
        // 铺满 20:9 屏的横屏 App（没有黑边）
        assertArrayEquals(new int[] {1920, 864},
                enc(VideoPipeline.layout(2800, 1260, FULL, Protocol.FIT_CONTAIN, 1920, 1080)));
        VideoPipeline.Layout cover = VideoPipeline.layout(2800, 1260, FULL, Protocol.FIT_COVER, 1920, 1080);
        assertArrayEquals(new int[] {1920, 1080}, enc(cover));
        assertArrayEquals(new float[] {0.1f, 0f, 0.9f, 1f}, cover.texCrop, 0.001f); // 居中保留 16:9
        VideoPipeline.Layout stretch = VideoPipeline.layout(2800, 1260, FULL, Protocol.FIT_STRETCH, 1920, 1080);
        assertArrayEquals(new int[] {1920, 1080}, enc(stretch));
        assertArrayEquals(FULL, stretch.texCrop, 0f); // 不裁，非等比缩放
        assertArrayEquals(new int[] {1280, 720},
                enc(VideoPipeline.layout(2800, 1260, FULL, Protocol.FIT_COVER, 1280, 720)));
    }

    @Test
    public void portraitContentIgnoresFit() {
        for (String fit : new String[] {Protocol.FIT_CONTAIN, Protocol.FIT_COVER, Protocol.FIT_STRETCH}) {
            VideoPipeline.Layout l = VideoPipeline.layout(1260, 2800, FULL, fit, 1920, 1080);
            assertArrayEquals(new int[] {480, 1072}, enc(l));
            assertArrayEquals(FULL, l.texCrop, 0f);
        }
    }
}
