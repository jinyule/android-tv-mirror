package com.local.mirror.sender;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** DAY-scan-range：扫码页变焦（手动按钮 + 自动拉近）。 */
public class ScanZoomTest {
    private static final float[] FULL = {0, 0, 1, 1};
    private static final int W = 1920, H = 1440;

    private static QrFrameDecoder.Outcome seen(float px, float x, float y) {
        QrFrameDecoder.Outcome o = new QrFrameDecoder.Outcome();
        o.finders = 3;
        o.modulePx = px;
        o.cx = x;
        o.cy = y;
        return o;
    }

    private static QrFrameDecoder.Outcome none() {
        return new QrFrameDecoder.Outcome();
    }

    @Test public void smallCodeZoomsToTargetAndCenters() {
        ScanZoom z = new ScanZoom(8f);
        // 每格 2.4 像素，码在帧中心右下 (1200, 900)
        assertTrue(z.onFrame(seen(2.4f, 1200, 900), W, H, FULL, 1000));
        assertEquals(ScanZoom.TARGET_PX / 2.4f, z.zoom(), 0.01f);
        assertEquals(1200f / W, z.centerX(), 0.001f);
        assertEquals(900f / H, z.centerY(), 0.001f);
        assertTrue(z.zoomedIn());
    }

    @Test public void capsAtMaxAutoAndCameraMax() {
        ScanZoom z = new ScanZoom(8f);
        z.onFrame(seen(1.2f, W / 2f, H / 2f), W, H, FULL, 1000);
        assertEquals(ScanZoom.MAX_AUTO, z.zoom(), 0.001f);
        ScanZoom small = new ScanZoom(1.5f);
        small.onFrame(seen(1.2f, W / 2f, H / 2f), W, H, FULL, 1000);
        assertEquals(1.5f, small.zoom(), 0.001f);
        ScanZoom none = new ScanZoom(1f);
        assertFalse("相机不能数码变焦", none.onFrame(seen(1.2f, W / 2f, H / 2f), W, H, FULL, 1000));
    }

    @Test public void bigEnoughOrDecodedDoesNotZoom() {
        ScanZoom z = new ScanZoom(8f);
        assertFalse(z.onFrame(seen(5f, W / 2f, H / 2f), W, H, FULL, 1000));
        QrFrameDecoder.Outcome ok = seen(2f, W / 2f, H / 2f);
        ok.text = "x";
        assertFalse("解出来了就不用拉", z.onFrame(ok, W, H, FULL, 1000));
        assertFalse(z.onFrame(none(), W, H, FULL, 1000));
        assertEquals(1f, z.zoom(), 0f);
    }

    @Test public void settleThenHoldThenBack() {
        ScanZoom z = new ScanZoom(8f);
        z.onFrame(seen(3f, W / 2f, H / 2f), W, H, FULL, 1000);
        assertEquals(2f, z.zoom(), 0.01f);
        // 变焦后 SETTLE_MS 内的帧（可能还是旧裁切）不再拉
        assertFalse(z.onFrame(seen(1.5f, W / 2f, H / 2f), W, H, z.crop(), 1000 + ScanZoom.SETTLE_MS - 1));
        // 过了还小：接着拉（拉近后的帧里每格 3 → 再拉到 6/3 × 2 = 4，封顶 3）
        assertTrue(z.onFrame(seen(3f, W / 2f, H / 2f), W, H, z.crop(), 1000 + ScanZoom.SETTLE_MS));
        assertEquals(ScanZoom.MAX_AUTO, z.zoom(), 0.01f);
        long t = 1000 + ScanZoom.SETTLE_MS;
        // 一直看到码就不退
        assertFalse(z.onFrame(seen(6f, W / 2f, H / 2f), W, H, z.crop(), t + ScanZoom.HOLD_MS));
        long last = t + ScanZoom.HOLD_MS;
        assertFalse(z.onFrame(none(), W, H, z.crop(), last + ScanZoom.HOLD_MS));
        assertTrue("没码 HOLD_MS 后退回 1 倍", z.onFrame(none(), W, H, z.crop(), last + ScanZoom.HOLD_MS + 1));
        assertEquals(1f, z.zoom(), 0f);
        assertEquals(0.5f, z.centerX(), 0f);
    }

    @Test public void manualButtonAndAutoDoNotFight() {
        ScanZoom z = new ScanZoom(8f);
        z.toggle(0);
        assertEquals(ScanZoom.MANUAL, z.zoom(), 0f);
        // 手动 2 倍时码还小：自动可以再往上拉；没码后退回手动的 2 倍，不是 1 倍
        assertTrue(z.onFrame(seen(2f, W / 2f, H / 2f), W, H, z.crop(), 1000));
        assertEquals(ScanZoom.MAX_AUTO, z.zoom(), 0.01f);
        assertTrue(z.onFrame(none(), W, H, z.crop(), 1000 + ScanZoom.HOLD_MS + 1));
        assertEquals(ScanZoom.MANUAL, z.zoom(), 0f);
        // 自动拉近着按按钮：回 1 倍，且一段时间内不再自动拉
        z.onFrame(seen(2f, W / 2f, H / 2f), W, H, z.crop(), 10_000);
        assertTrue(z.zoomedIn());
        z.toggle(11_000);
        assertEquals(1f, z.zoom(), 0f);
        assertFalse(z.onFrame(seen(2f, W / 2f, H / 2f), W, H, FULL, 11_000 + ScanZoom.MANUAL_QUIET_MS - 1));
        assertTrue(z.onFrame(seen(2f, W / 2f, H / 2f), W, H, FULL, 11_000 + ScanZoom.MANUAL_QUIET_MS));
    }

    @Test public void cropStaysInsideSensor() {
        ScanZoom z = new ScanZoom(8f);
        z.onFrame(seen(2f, W - 1, 0), W, H, FULL, 1000);
        float[] c = z.crop();
        assertEquals(1f, c[2], 1e-5f);
        assertEquals(0f, c[1], 1e-5f);
        assertEquals(1f / z.zoom(), c[2] - c[0], 1e-5f);
    }

    @Test public void reopenKeepsManualOnly() {
        ScanZoom z = new ScanZoom(8f);
        z.onFrame(seen(2f, W / 2f, H / 2f), W, H, FULL, 1000);
        assertEquals(1f, z.withMax(8f).zoom(), 0f);
        z.toggle(2000); // 放大着按 → 1 倍
        z.toggle(3000); // 再按 → 手动 2 倍
        assertEquals(ScanZoom.MANUAL, z.withMax(8f).zoom(), 0f);
        assertEquals(1.5f, z.withMax(1.5f).zoom(), 0f);
    }

    /** 分析流和传感器宽高比不同：相机在裁切区域里再按输出比例居中裁。 */
    @Test public void visibleAreaForOtherAspect() {
        // 4:3 传感器、16:9 分析流：上下各裁掉 1/8
        assertArrayEquals(new float[] {0, 0.125f, 1, 0.875f}, ScanZoom.visible(FULL, 4000, 3000, 1920, 1080), 1e-4f);
        // 同比例：不裁
        assertArrayEquals(FULL, ScanZoom.visible(FULL, 4000, 3000, 1920, 1440), 1e-4f);
        // 16:9 传感器、4:3 流：左右裁
        float[] v = ScanZoom.visible(new float[] {0.25f, 0.25f, 0.75f, 0.75f}, 1600, 900, 1200, 900);
        assertEquals(0.5f, (v[0] + v[2]) / 2, 1e-4f);
        assertEquals(0.5f * 0.75f, v[2] - v[0], 1e-4f);
        assertEquals(0.5f, v[3] - v[1], 1e-4f);
    }
}
