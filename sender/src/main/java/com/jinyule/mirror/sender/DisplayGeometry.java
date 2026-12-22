package com.jinyule.mirror.sender;

/**
 * 默认显示的源尺寸判定（纯 Java，便于单测）：由 getRealMetrics 的宽高和当前旋转得出源尺寸。
 * onDisplayChanged 到达时旋转可能已经更新、宽高却还是旧的，这时按旋转对调并要求稍后复查；持续对不上
 * {@link #STALE_GIVE_UP_MS} 就改判自然方向（例如折叠屏换了屏幕）。从 VideoPipeline 原样搬出，行为不变。
 */
final class DisplayGeometry {
    private static final String TAG = "镜投.视频";
    /** 尺寸和旋转对不上时，过一会儿再读一次（系统更新完之后）。 */
    static final long STALE_RECHECK_MS = 300;
    /** 尺寸与旋转对不上持续这么久，就改为相信系统尺寸、重新判定自然方向。 */
    static final long STALE_GIVE_UP_MS = 1500;

    /** 自然方向是否竖屏，第一次读到的尺寸和旋转确定。 */
    private boolean naturalPortrait = true;
    private boolean naturalKnown;
    private long staleSinceMs;
    private volatile int width;
    private volatile int height;
    private volatile int rotationDeg;
    private boolean recheck;

    /**
     * 用一次读数更新；返回源尺寸是否变化。之后 {@link #needsRecheck()} 为 true 表示读数还没更新完，
     * 调用方应在 {@link #STALE_RECHECK_MS} 后再读一次。
     */
    boolean update(int w, int h, int rotDeg, long nowMs) {
        recheck = false;
        if (!naturalKnown) {
            naturalPortrait = (rotDeg % 180 == 0) == (h >= w);
            naturalKnown = true;
        }
        int[] size = sizeForRotation(w, h, rotDeg, naturalPortrait);
        if (size[0] != w) {
            if (staleSinceMs == 0) staleSinceMs = nowMs;
            if (nowMs - staleSinceMs > STALE_GIVE_UP_MS) {
                // 持续对不上就不是"还没更新"，而是自然方向判断错了（例如折叠屏换了屏幕）：相信系统给的尺寸。
                // 已知局限（复检 N8，暂不处理，当前用户不是折叠屏）：内外屏自然方向不同的折叠屏开合后，
                // 会先按对调后的尺寸编码约 1.5 秒才改判；要根治可在 Display.Mode 物理尺寸变化时重新判定自然方向
                naturalPortrait = !naturalPortrait;
                staleSinceMs = 0;
                size = new int[] {w, h};
                Log.w(TAG, "显示尺寸与旋转持续不一致，重新判定自然方向为" + (naturalPortrait ? "竖屏" : "横屏"));
            } else {
                Log.i(TAG, "显示尺寸还没更新（" + w + "x" + h + "，旋转 " + rotDeg + "°），按旋转推算为 "
                        + size[0] + "x" + size[1] + "，稍后复查");
                recheck = true;
            }
        } else {
            staleSinceMs = 0;
        }
        boolean changed = size[0] != width || size[1] != height;
        width = size[0];
        height = size[1];
        rotationDeg = rotDeg;
        return changed;
    }

    boolean needsRecheck() {
        return recheck;
    }

    int width() {
        return width;
    }

    int height() {
        return height;
    }

    int rotationDeg() {
        return rotationDeg;
    }

    boolean naturalPortrait() {
        return naturalPortrait;
    }

    /**
     * 由宽高和旋转得出源尺寸（纯函数）。
     *
     * @param naturalPortrait 自然方向（0°）是否竖屏：手机是，多数平板不是
     */
    static int[] sizeForRotation(int w, int h, int rotationDeg, boolean naturalPortrait) {
        if (w == h) return new int[] {w, h};
        // 0°/180° 时是自然方向，90°/270° 时和自然方向相反；宽高和旋转对不上说明尺寸还是旧的（系统还没更新），按旋转对调
        boolean expectPortrait = (rotationDeg % 180 == 0) == naturalPortrait;
        if ((h > w) != expectPortrait) return new int[] {h, w};
        return new int[] {w, h};
    }
}
