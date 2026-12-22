package com.jinyule.mirror.sender.vd;

/**
 * 把画面上的点（虚拟屏 Surface 坐标，即编码前的完整画面）换算成虚拟屏的逻辑坐标，用于注入触控。纯逻辑。
 *
 * <p>虚拟屏不带 ROTATES_WITH_CONTENT：逻辑屏被 App 转成竖屏（逻辑尺寸 1080×1920）时，系统把它等比放进
 * 1920×1080 的 Surface 中间、左右留黑边，算法与 AOSP LogicalDisplay.configureDisplayLocked 相同（整数运算）。
 * 落在黑边里的点返回 null。
 */
public final class TouchMapper {
    public final int surfaceW, surfaceH, logicalW, logicalH;
    /** 逻辑屏在 Surface 里的位置。 */
    public final int left, top, rectW, rectH;

    public TouchMapper(int surfaceW, int surfaceH, int logicalW, int logicalH) {
        this.surfaceW = surfaceW;
        this.surfaceH = surfaceH;
        this.logicalW = Math.max(1, logicalW);
        this.logicalH = Math.max(1, logicalH);
        int w, h;
        if ((long) surfaceW * this.logicalH < (long) surfaceH * this.logicalW) {
            // 上下留边
            w = surfaceW;
            h = (int) ((long) this.logicalH * surfaceW / this.logicalW);
        } else {
            // 左右留边
            w = (int) ((long) this.logicalW * surfaceH / this.logicalH);
            h = surfaceH;
        }
        rectW = Math.max(1, w);
        rectH = Math.max(1, h);
        left = (surfaceW - rectW) / 2;
        top = (surfaceH - rectH) / 2;
    }

    /** Surface 坐标 → 逻辑坐标；落在黑边里返回 null。 */
    public float[] map(float x, float y) {
        if (x < left || y < top || x > left + rectW || y > top + rectH) return null;
        float lx = (x - left) * logicalW / rectW;
        float ly = (y - top) * logicalH / rectH;
        return new float[] {clamp(lx, logicalW), clamp(ly, logicalH)};
    }

    /** 归一化坐标（0..1，相对整个 Surface，例如手机预览视图或电视画面上的位置）→ 逻辑坐标。 */
    public float[] mapNormalized(float u, float v) {
        return map(u * surfaceW, v * surfaceH);
    }

    /** 逻辑屏内容在 Surface 里的区域（归一化 {u0, v0, u1, v1}），可给预览画框或裁黑边参考。 */
    public float[] contentRect() {
        return new float[] {(float) left / surfaceW, (float) top / surfaceH,
                (float) (left + rectW) / surfaceW, (float) (top + rectH) / surfaceH};
    }

    private static float clamp(float v, int size) {
        if (v < 0) return 0;
        float max = size - 1;
        return v > max ? max : v;
    }
}
