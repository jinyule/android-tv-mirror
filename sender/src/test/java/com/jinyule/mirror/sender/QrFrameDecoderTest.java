package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Random;

/**
 * DAY-scan-range：远处扫码的解码（纯 Java）。用 {@link ScanRangeSim} 把电视上的发现码按距离缩小、模糊、加噪声、
 * 轻微转动和透视，比改前（只 Hybrid、不 TRY_HARDER、不拉近）和改后各解出多少。完整对比表跑 ScanRangeSim.main。
 */
public class QrFrameDecoderTest {
    private static ScanRangeSim.Setup fast() {
        ScanRangeSim.Setup s = new ScanRangeSim.Setup();
        s.ss = 2;
        s.frames = 6;
        s.frameMs = 100;
        return s;
    }

    /** 55 寸、4 米（每格约 2.4 分析像素）：改前多数扫不到，改后（不拉近）全扫到。 */
    @Test public void fourMetersOldMostlyFailsNewDecodes() {
        ScanRangeSim sim = new ScanRangeSim();
        ScanRangeSim.Setup s = fast();
        ScanRangeSim.Stat old = sim.run(s, 4, ScanRangeSim.Mode.OLD, 6);
        ScanRangeSim.Stat now = sim.run(s, 4, ScanRangeSim.Mode.DECODE, 6);
        assertTrue("改前 " + old, old.hits <= 3);
        assertEquals("改后 " + now, 6, now.hits);
    }

    /** 55 寸、5 米（每格约 1.9）：改前扫不到；改后加自动拉近基本都扫到。 */
    @Test public void fiveMetersNeedsCenterUpscaleAndZoom() {
        ScanRangeSim sim = new ScanRangeSim();
        ScanRangeSim.Setup s = fast();
        ScanRangeSim.Stat old = sim.run(s, 5, ScanRangeSim.Mode.OLD, 6);
        // 拉近要连续看到码 0.5 秒还解不出才动：给 1.5 秒；这条用 3×3 超采样（和完整对比表一样）
        s.frames = 15;
        s.ss = 3;
        ScanRangeSim.Stat now = sim.run(s, 5, ScanRangeSim.Mode.ZOOM, 6);
        assertEquals("改前 " + old, 0, old.hits);
        assertTrue("改后 " + now, now.hits >= 5);

    }

    /**
     * 3 米（每格约 3.2）不能比改前差（12-20 第一版实测的用户反馈：3 米变差）：改后第一帧就解出，且不触发自动拉近。
     */
    @Test public void threeMetersFirstFrameNoZoom() {
        ScanRangeSim sim = new ScanRangeSim();
        ScanRangeSim.Setup s = fast();
        ScanRangeSim.Stat now = sim.run(s, 3, ScanRangeSim.Mode.ZOOM, 6);
        assertEquals("改后 " + now, 6, now.hits);
        assertEquals("改后 " + now, 6, now.frameSum);
        assertEquals("改后 " + now, 0, now.zoomed);
    }

    /** 解不出时也报告码在哪、每格几像素（自动拉近靠它）：6 米这种只能看到定位点的情况。 */
    @Test public void reportsFinderPositionAndModuleSize() {
        ScanRangeSim sim = new ScanRangeSim();
        ScanRangeSim.Setup s = fast();
        Random r = new Random(3);
        ScanRangeSim.Hold h = ScanRangeSim.Hold.random(r);
        h.rot = 0;
        h.keyX = h.keyY = 0;
        h.gain = 1;
        double ppt = ScanRangeSim.pxPerTv(s, 6);
        byte[] y = sim.frame(s, h, ppt, 1, 0, 0, r);
        QrFrameDecoder d = new QrFrameDecoder();
        QrFrameDecoder.Outcome a = d.decode(y, ScanRangeSim.W, ScanRangeSim.W, ScanRangeSim.H);
        QrFrameDecoder.Outcome b = d.decode(y, ScanRangeSim.W, ScanRangeSim.W, ScanRangeSim.H);
        QrFrameDecoder.Outcome o = b.found() ? b : a;
        assertTrue(a + " / " + b, o.found());
        double want = ppt * ScanRangeSim.MOD;
        assertTrue(o + " 应约 " + want, Math.abs(o.modulePx - want) / want < 0.2);
        // 码中心在帧中心；只看到两个定位点时中心偏向那两个，放宽到 12 格
        assertTrue(o.toString(), Math.abs(o.cx - ScanRangeSim.W / 2.0) < 12 * want);
        assertTrue(o.toString(), Math.abs(o.cy - ScanRangeSim.H / 2.0) < 12 * want);
    }

    @Test public void blankFrameFindsNothing() {
        byte[] y = new byte[640 * 480];
        QrFrameDecoder d = new QrFrameDecoder();
        for (int i = 0; i < 2; i++) {
            QrFrameDecoder.Outcome o = d.decode(y, 640, 640, 480);
            assertNull(o.text);
            assertTrue(!o.found());
        }
    }

    @Test public void upscale2Bilinear() {
        // 4×2 里取右边 2×2：[10 20; 30 40]
        byte[] src = {0, 0, 10, 20, 0, 0, 30, 40};
        byte[] up = QrFrameDecoder.upscale2(src, 4, 2, 0, 2, 2);
        assertEquals(16, up.length);
        assertEquals(10, up[0]);
        assertEquals(40, up[15]);
        // 中间是插值：第 2 行第 2 列 = (10,20,30,40) 按 0.25/0.75 混合
        int mid = up[1 * 4 + 1] & 0xFF;
        assertTrue("" + mid, mid > 10 && mid < 40);
    }

    /** 76d8dff7 全图采样和卷积的固定输出，独立于是否识别成功。 */
    @Test public void originalFramePixelsAndNoiseStream() {
        int[] frames = {-113579004, -244002703, 418504531, 173604501, -1311501854, 830462996};
        long[] next = {-7586431534835527532L, 6825809474864388171L, 1985211868463564625L,
                7134736597658806498L, 8513082496405343312L, -4607626811648472145L};
        ScanRangeSim sim = new ScanRangeSim();
        ScanRangeSim.Setup s = new ScanRangeSim.Setup();
        for (int i = 0; i < frames.length; i++) {
            Random noise = new Random(i + 11);
            ScanRangeSim.Hold hold = ScanRangeSim.Hold.random(noise);
            s.ss = 2 + i % 2;
            double offset = i < 2 ? 0 : 720.5;
            byte[] frame = sim.frame(s, hold, ScanRangeSim.pxPerTv(s, 4), 1 + i % 2,
                    i % 2 == 0 ? offset : -offset, i < 4 ? offset : -offset, noise);
            assertEquals("frame " + i, frames[i], java.util.Arrays.hashCode(frame));
            assertEquals(next[i], noise.nextLong());
        }
    }

    @Test public void bilinearProperty() {
        com.jinyule.mirror.proto.testing.Prop.forAll("bilinear", 100, r -> {
            int w = r.nextInt(1, 75), h = r.nextInt(1, 60), stride = w + 7;
            byte[] src = r.bytes(stride * (h + 2));
            byte[] actual = QrFrameDecoder.upscale2(src, stride, 3, 2, w, h);
            for (int y = 0; y < h * 2; y++) {
                for (int x = 0; x < w * 2; x++) {
                    int i = (y / 2 + 2) * stride + x / 2 + 3;
                    int dx = x == 0 || x == w * 2 - 1 ? 0 : (x % 2 == 0 ? -1 : 1);
                    int dy = y == 0 || y == h * 2 - 1 ? 0 : (y % 2 == 0 ? -stride : stride);
                    int weighted = 9 * (src[i] & 255) + 3 * (src[i + dx] & 255) + 3 * (src[i + dy] & 255)
                            + (src[i + dx + dy] & 255);
                    assertEquals((weighted + 8) / 16, actual[y * 2 * w + x] & 255);
                }
            }
        });
    }

    @Test public void cameraBuffersAreExclusiveAcrossRestarts() {
        QrFrameDecoder.CameraFrame old = new QrFrameDecoder.CameraFrame();
        QrFrameDecoder.CameraFrame current = new QrFrameDecoder.CameraFrame();
        QrFrameDecoder reference = new QrFrameDecoder();
        int side = 1440, stride = 1936;
        ScanRangeSim sim = new ScanRangeSim();
        ScanRangeSim.Setup s = new ScanRangeSim.Setup();
        Random r = new Random(42);
        ScanRangeSim.Hold h = ScanRangeSim.Hold.random(r);
        byte[] y = sim.frame(s, h, ScanRangeSim.pxPerTv(s, 4), 1, h.ox, h.oy, r);
        byte[] square = new byte[side * side];
        java.nio.ByteBuffer plane = java.nio.ByteBuffer.allocateDirect(stride * side + 5);
        for (int i = 0; i < side; ++i) {
            plane.position(5 + i * stride);
            plane.put(y, i * 1920, 1920);
            System.arraycopy(y, i * 1920 + 240, square, i * side, side);
        }
        plane.position(5);
        assertTrue(old.copy(plane, stride, 1920, side));
        assertTrue(current.copy(plane, stride, 1920, side));
        old.decode();
        assertTrue(!current.copy(plane, stride, 1920, side));
        for (int i = 0; i < 4; ++i) {
            if (i != 0) assertTrue(current.copy(plane, stride, 1920, side));
            assertEquals(5, plane.position());
            QrFrameDecoder.Outcome want = reference.decode(square, side, side, side);
            QrFrameDecoder.Outcome got = current.decode();
            assertEquals(want.pass, got.pass);
            assertEquals(want.text, got.text);
            assertEquals(want.finders, got.finders);
            assertEquals(want.cx, got.cx, 0);
            assertEquals(want.cy, got.cy, 0);
            assertEquals(want.modulePx, got.modulePx, 0);
        }
        assertTrue(current.copy(plane, stride, 1920, side));
        current.discard();
        assertTrue(current.copy(plane, stride, 1920, side));
    }
}
