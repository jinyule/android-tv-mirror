package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VdParamsTest {
    @Test
    public void sizeKeeps16by9BoxesAsIs() {
        assertArrayEquals(new int[] {1920, 1080}, VdParams.size(1920, 1080));
        assertArrayEquals(new int[] {1280, 720}, VdParams.size(1280, 720));
    }

    @Test
    public void sizeDefaultsAndSwapsAndAligns() {
        assertArrayEquals(new int[] {1920, 1080}, VdParams.size(0, 0));
        assertArrayEquals(new int[] {1920, 1080}, VdParams.size(1080, 1920));
        // 非 16:9 的框：各自向下取 16 的倍数
        assertArrayEquals(new int[] {1600, 1200}, VdParams.size(1600, 1200));
        assertArrayEquals(new int[] {1904, 1072}, VdParams.size(1910, 1075));
    }

    @Test
    public void dpiScalesByLongSideAndClamps() {
        // 手机 1260x2800@480 → 1920 长边：480*1920/2800 = 329
        assertEquals(329, VdParams.scaleDpi(480, 2800, 1920));
        assertEquals(VdParams.MIN_DPI, VdParams.scaleDpi(160, 2800, 1280));
        assertEquals(VdParams.MAX_DPI, VdParams.scaleDpi(640, 1920, 1920));
        assertEquals(240, VdParams.scaleDpi(0, 2800, 1920));
    }

    @Test
    public void flagsPerSdk() {
        int base = VdParams.flagsFor(30);
        assertTrue((base & VdParams.FLAG_OWN_CONTENT_ONLY) != 0);
        assertTrue((base & VdParams.FLAG_DESTROY_CONTENT_ON_REMOVAL) != 0);
        assertEquals(0, base & VdParams.FLAG_TRUSTED);
        int t = VdParams.flagsFor(33);
        assertTrue((t & VdParams.FLAG_TRUSTED) != 0);
        assertTrue((t & VdParams.FLAG_ALWAYS_UNLOCKED) != 0);
        assertEquals(0, t & VdParams.FLAG_OWN_FOCUS);
        int f = VdParams.flagsFor(36);
        assertTrue((f & VdParams.FLAG_OWN_FOCUS) != 0);
        assertTrue((f & VdParams.FLAG_DEVICE_DISPLAY_GROUP) != 0);
        for (int sdk : new int[] {30, 33, 34, 36}) {
            int x = VdParams.flagsFor(sdk);
            // 设计约定：不随内容旋转（竖屏内容由系统正着补黑边）、不显示系统装饰（避免副屏桌面盖住应用）、不镜像主屏
            assertEquals(0, x & VdParams.FLAG_ROTATES_WITH_CONTENT);
            assertEquals(0, x & VdParams.FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS);
            assertEquals(0, x & VdParams.FLAG_AUTO_MIRROR);
        }
        assertFalse(VdParams.trusted(32));
        assertTrue(VdParams.trusted(33));
    }

    @Test
    public void forTvCombines() {
        VdParams p = VdParams.forTv(1920, 1080, 1260, 2800, 480, 36);
        assertEquals(1920, p.width);
        assertEquals(1080, p.height);
        assertEquals(329, p.dpi);
        assertEquals(VdParams.flagsFor(36), p.flags);
    }

    @Test
    public void flagsText() {
        assertEquals("0", VdParams.flagsText(0));
        assertEquals("PUBLIC|PRESENTATION|TRUSTED", VdParams.flagsText(
                VdParams.FLAG_PUBLIC | VdParams.FLAG_PRESENTATION | VdParams.FLAG_TRUSTED));
    }
}
