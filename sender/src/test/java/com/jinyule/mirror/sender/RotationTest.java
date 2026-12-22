package com.jinyule.mirror.sender;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 转屏检测：getRealMetrics 还是旧尺寸（和旋转对不上）时按旋转推算；每秒兜底检查。 */
public class RotationTest {
    @Test
    public void consistentMetricsUnchanged() {
        // 自然方向竖屏的手机
        assertArrayEquals(new int[] {1260, 2800}, VideoPipeline.sizeForRotation(1260, 2800, 0, true));
        assertArrayEquals(new int[] {2800, 1260}, VideoPipeline.sizeForRotation(2800, 1260, 90, true));
        assertArrayEquals(new int[] {2800, 1260}, VideoPipeline.sizeForRotation(2800, 1260, 270, true));
        assertArrayEquals(new int[] {1260, 2800}, VideoPipeline.sizeForRotation(1260, 2800, 180, true));
        // 自然方向横屏的平板
        assertArrayEquals(new int[] {2560, 1600}, VideoPipeline.sizeForRotation(2560, 1600, 0, false));
        assertArrayEquals(new int[] {1600, 2560}, VideoPipeline.sizeForRotation(1600, 2560, 90, false));
        // 正方形屏不判断
        assertArrayEquals(new int[] {1800, 1800}, VideoPipeline.sizeForRotation(1800, 1800, 90, true));
    }

    @Test
    public void staleMetricsAreSwappedByRotation() {
        // onDisplayChanged 到达时旋转已是 90°，但 getRealMetrics 还是竖屏尺寸：按旋转对调，而不是判成"没变化"
        assertArrayEquals(new int[] {2800, 1260}, VideoPipeline.sizeForRotation(1260, 2800, 90, true));
        // 转回竖屏时同理
        assertArrayEquals(new int[] {1260, 2800}, VideoPipeline.sizeForRotation(2800, 1260, 0, true));
        assertArrayEquals(new int[] {1600, 2560}, VideoPipeline.sizeForRotation(2560, 1600, 270, false));
    }

    @Test
    public void fallbackDetectsMismatch() {
        // 正在按竖屏编码，屏幕已是横屏，也没有待处理的重建：兜底触发
        assertTrue(VideoPipeline.fallbackNeedsRebuild(1260, 2800, 2800, 1260, false));
        // 已经有重建在路上：不重复触发
        assertFalse(VideoPipeline.fallbackNeedsRebuild(1260, 2800, 2800, 1260, true));
        // 一致：不触发
        assertFalse(VideoPipeline.fallbackNeedsRebuild(2800, 1260, 2800, 1260, false));
        // 编码器还没建起来（0x0）：不触发
        assertFalse(VideoPipeline.fallbackNeedsRebuild(0, 0, 2800, 1260, false));
    }
}
