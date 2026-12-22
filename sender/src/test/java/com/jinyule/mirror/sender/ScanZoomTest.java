package com.jinyule.mirror.sender;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** DAY-scan-range：扫码页变焦（手动按钮 + 自动拉近；第二版按用户反馈改得更自然）。 */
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

    /** 连续喂 [from, to] 每 33ms 一帧同样的结果，返回第一次变焦的时刻（没变焦 -1）。 */
    private static long feed(ScanZoom z, QrFrameDecoder.Outcome o, long from, long to) {
        for (long t = from; t <= to; t += 33) {
            if (z.onFrame(o, W, H, z.crop(), t)) return t;
        }
        return -1;
    }

    @Test public void onlyAfterDwellAndOnlyOnce() {
        ScanZoom z = new ScanZoom(10f);
        QrFrameDecoder.Outcome small = seen(2.4f, W / 2f, H / 2f);
        long at = feed(z, small, 1000, 3000);
        assertTrue("连续看到 DWELL_MS 才拉: " + at, at >= 1000 + ScanZoom.DWELL_MS && at < 1000 + ScanZoom.DWELL_MS + 40);
        // 一次到位、封顶 2 倍（超过 2 倍只是插值）
        assertEquals(ScanZoom.MAX_AUTO, z.zoom(), 0.001f);
        assertTrue(z.auto());
        // 拉近后码还小也不二次拉
        assertEquals(-1, feed(z, seen(2.5f, W / 2f, H / 2f), at + 1, at + 3000));
        assertEquals(ScanZoom.MAX_AUTO, z.zoom(), 0.001f);
    }

    @Test public void zoomTargetsModuleSize() {
        ScanZoom z = new ScanZoom(10f);
        feed(z, seen(3.5f, W / 2f, H / 2f), 0, 2000);
        assertEquals(ScanZoom.TARGET_PX / 3.5f, z.zoom(), 0.01f);
        ScanZoom cam = new ScanZoom(1.5f);
        feed(cam, seen(2f, W / 2f, H / 2f), 0, 2000);
        assertEquals("不超过相机最大数码变焦", 1.5f, cam.zoom(), 0.001f);
        ScanZoom none = new ScanZoom(1f);
        assertEquals("相机不能变焦", -1, feed(none, seen(2f, W / 2f, H / 2f), 0, 2000));
    }

    @Test public void nearCodeOrFlickerDoesNotZoom() {
        ScanZoom z = new ScanZoom(10f);
        // 每格够大（近处，下一帧就能解出）不拉
        assertEquals(-1, feed(z, seen(4.2f, W / 2f, H / 2f), 0, 3000));
        // 偶尔一帧（中间断开超过 GAP_MS）的疑似定位点不拉
        for (long t = 0; t < 5000; t += ScanZoom.GAP_MS + 50) {
            assertFalse(z.onFrame(seen(2f, W / 2f, H / 2f), W, H, FULL, t));
        }
        QrFrameDecoder.Outcome ok = seen(2f, W / 2f, H / 2f);
        ok.text = "x";
        assertEquals("每帧都解出来了不用拉", -1, feed(new ScanZoom(10f), ok, 0, 3000));
        assertEquals(1f, z.zoom(), 0f);
    }

    /** 远处「整块」那帧找不到、「中间放大」那帧找得到，交替也算连续。 */
    @Test public void alternatingPassesCountAsContinuous() {
        ScanZoom z = new ScanZoom(10f);
        long at = -1;
        for (long t = 0, i = 0; t < 2000 && at < 0; t += 33, i++) {
            if (z.onFrame(i % 2 == 0 ? none() : seen(2f, W / 2f, H / 2f), W, H, FULL, t)) at = t;
        }
        assertTrue("" + at, at > 0 && at < ScanZoom.DWELL_MS + 100);
    }

    @Test public void staysCenteredUnlessCodeWouldLeave() {
        ScanZoom z = new ScanZoom(10f);
        // 码在中心偏右下一点：拉近后还在中间 60% 里，中心不动
        feed(z, seen(2f, W * 0.6f, H * 0.58f), 0, 2000);
        assertEquals(0.5f, z.centerX(), 1e-5f);
        assertEquals(0.5f, z.centerY(), 1e-5f);
        // 码偏得远：只挪到刚好在 60% 以内
        ScanZoom far = new ScanZoom(10f);
        feed(far, seen(2f, W * 0.9f, H / 2f), 0, 2000);
        float keep = ScanZoom.KEEP_INSIDE * 0.5f / far.zoom();
        assertEquals(0.9f - keep, far.centerX(), 1e-4f);
        assertEquals(0.5f, far.centerY(), 1e-5f);
    }

    @Test public void smoothTransition() {
        ScanZoom z = new ScanZoom(10f);
        long at = feed(z, seen(2f, W / 2f, H / 2f), 0, 2000);
        assertTrue(z.animating(at));
        float[] start = z.cropAt(at);
        assertEquals("刚开始还是 1 倍", 1f, start[2] - start[0], 1e-4f);
        float[] mid = z.cropAt(at + ScanZoom.ANIM_MS / 2);
        float wMid = mid[2] - mid[0];
        assertTrue("中途在 1 和 1/2 之间: " + wMid, wMid < 1f && wMid > 0.5f);
        assertArrayEquals(z.crop(), z.cropAt(at + ScanZoom.ANIM_MS), 1e-6f);
        assertFalse(z.animating(at + ScanZoom.ANIM_MS));
        // 过渡和稳定期间的帧不做决定
        assertFalse(z.onFrame(none(), W, H, z.crop(), at + ScanZoom.ANIM_MS + ScanZoom.SETTLE_MS - 1));
    }

    @Test public void holdThenBackThenRearm() {
        ScanZoom z = new ScanZoom(10f);
        long at = feed(z, seen(2f, W / 2f, H / 2f), 0, 2000);
        // 一直看到码就不退
        assertEquals(-1, feed(z, seen(4f, W / 2f, H / 2f), at + 1, at + 8000));
        long last = at + 8000;
        // 丢码 HOLD_MS 内不退
        long back = feed(z, none(), last + 33, last + 20_000);
        assertTrue("" + (back - last), back - last > ScanZoom.HOLD_MS && back - last <= ScanZoom.HOLD_MS + 40);
        assertEquals(1f, z.zoom(), 0f);
        assertFalse(z.auto());
        // 退回后 REARM_MS 内（加过渡）不再拉，过了再看到才拉
        long again = feed(z, seen(2f, W / 2f, H / 2f), back + 1, back + 10_000);
        assertTrue("" + (again - back), again - back >= ScanZoom.ANIM_MS + ScanZoom.REARM_MS);
    }

    @Test public void manualButtonAndAutoDoNotFight() {
        ScanZoom z = new ScanZoom(10f);
        z.toggle(0);
        assertEquals(ScanZoom.MANUAL, z.zoom(), 0f);
        assertFalse(z.auto());
        // 手动 2 倍时码还小：自动不再往上拉（2 倍已是上限）
        assertEquals(-1, feed(z, seen(2f, W / 2f, H / 2f), 1000, 4000));
        // 自动拉近着按按钮：回 1 倍，一段时间内不再自动拉
        ScanZoom a = new ScanZoom(10f);
        long at = feed(a, seen(2f, W / 2f, H / 2f), 0, 2000);
        a.toggle(at + 1000);
        assertEquals(1f, a.zoom(), 0f);
        long again = feed(a, seen(2f, W / 2f, H / 2f), at + 1001, at + 20_000);
        assertTrue("" + (again - at - 1000), again - (at + 1000) >= ScanZoom.MANUAL_QUIET_MS);
    }

    @Test public void cropStaysInsideSensor() {
        ScanZoom z = new ScanZoom(10f);
        feed(z, seen(2f, W - 1, 0), 0, 2000);
        float[] c = z.crop();
        assertTrue(c[2] <= 1f + 1e-5f && c[1] >= -1e-5f);
        assertEquals(1f / z.zoom(), c[2] - c[0], 1e-5f);
    }

    @Test public void reopenKeepsManualOnly() {
        ScanZoom z = new ScanZoom(10f);
        feed(z, seen(2f, W / 2f, H / 2f), 0, 2000);
        assertEquals(1f, z.withMax(10f).zoom(), 0f);
        z.toggle(5000); // 放大着按 → 1 倍
        z.toggle(6000); // 再按 → 手动 2 倍
        assertEquals(ScanZoom.MANUAL, z.withMax(10f).zoom(), 0f);
        assertFalse(z.withMax(10f).animating(7000));
        assertEquals(1.5f, z.withMax(1.5f).zoom(), 0f);
    }

    /** 分析流和传感器宽高比不同：相机在裁切区域里再按输出比例居中裁。 */
    @Test public void visibleAreaForOtherAspect() {
        assertArrayEquals(new float[] {0, 0.125f, 1, 0.875f}, ScanZoom.visible(FULL, 4000, 3000, 1920, 1080), 1e-4f);
        assertArrayEquals(FULL, ScanZoom.visible(FULL, 4000, 3000, 1920, 1440), 1e-4f);
        float[] v = ScanZoom.visible(new float[] {0.25f, 0.25f, 0.75f, 0.75f}, 1600, 900, 1200, 900);
        assertEquals(0.5f, (v[0] + v[2]) / 2, 1e-4f);
        assertEquals(0.5f * 0.75f, v[2] - v[0], 1e-4f);
        assertEquals(0.5f, v[3] - v[1], 1e-4f);
    }
}
