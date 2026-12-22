package com.jinyule.mirror.sender;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 视频来源抽象后，源尺寸判定（原 VideoPipeline 里的逻辑）搬进 DisplayGeometry，行为不变。 */
public class DisplayGeometryTest {
    @Test
    public void firstReadingDecidesNaturalOrientation() {
        DisplayGeometry g = new DisplayGeometry();
        assertTrue(g.update(1080, 2400, 0, 0));
        assertTrue(g.naturalPortrait());
        assertEquals(1080, g.width());
        assertEquals(2400, g.height());
        assertFalse(g.needsRecheck());

        DisplayGeometry tablet = new DisplayGeometry();
        tablet.update(2560, 1600, 0, 0);
        assertFalse(tablet.naturalPortrait());
    }

    @Test
    public void rotationUpdatedBeforeSizeSwapsAndAsksRecheck() {
        DisplayGeometry g = new DisplayGeometry();
        g.update(1080, 2400, 0, 0);
        // 旋转已经变成 90°，宽高还是旧的：按旋转对调，稍后复查
        assertTrue(g.update(1080, 2400, 90, 100));
        assertEquals(2400, g.width());
        assertEquals(1080, g.height());
        assertEquals(90, g.rotationDeg());
        assertTrue(g.needsRecheck());
        // 复查时尺寸已更新：不再变化、不用再查
        assertFalse(g.update(2400, 1080, 90, 400));
        assertFalse(g.needsRecheck());
    }

    @Test
    public void persistentMismatchFlipsNaturalOrientation() {
        DisplayGeometry g = new DisplayGeometry();
        g.update(1080, 2400, 0, 0);
        g.update(2400, 1080, 0, 1000);
        assertTrue(g.needsRecheck());
        assertEquals(1080, g.width());
        // 超过 STALE_GIVE_UP_MS 仍对不上：改判自然方向，相信系统尺寸
        assertTrue(g.update(2400, 1080, 0, 1000 + DisplayGeometry.STALE_GIVE_UP_MS + 1));
        assertFalse(g.naturalPortrait());
        assertFalse(g.needsRecheck());
        assertEquals(2400, g.width());
        assertEquals(1080, g.height());
    }

    @Test
    public void videoPipelineStillDelegates() {
        assertArrayEquals(DisplayGeometry.sizeForRotation(1080, 2400, 90, true),
                VideoPipeline.sizeForRotation(1080, 2400, 90, true));
        assertArrayEquals(new int[] {1000, 1000}, DisplayGeometry.sizeForRotation(1000, 1000, 90, true));
    }
}
