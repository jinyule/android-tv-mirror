package com.local.mirror.sender;

/**
 * 扫码页的变焦（DAY-scan-range；纯 Java，单测直接用）：手动「放大」按钮 + 像微信那样的自动拉近。
 * <ul>
 *   <li>自动拉近：画面里看到了定位点、每格不到 {@link #TRIGGER_BELOW_PX} 像素 → 拉到让每格约 {@link #TARGET_PX}
 *       像素的倍数（不超过 {@link #MAX_AUTO}，也不超过相机能给的），并把码移到中间。</li>
 *   <li>刚变过焦的 {@link #SETTLE_MS} 内的帧可能还是旧裁切，不拿来再变焦。</li>
 *   <li>自动拉近后 {@link #HOLD_MS} 没再看到码，退回手动档（1 倍或 2 倍）。</li>
 *   <li>手动按钮：当前没放大 → 手动 2 倍；当前已放大（不管手动还是自动）→ 回 1 倍，并且
 *       {@link #MANUAL_QUIET_MS} 内不自动拉近，免得刚缩小又被拉回去。</li>
 * </ul>
 * 位置用相机整幅画面（传感器有效区）的比例表示：中心 (0.5, 0.5)，变焦 z 时裁切宽高是整幅的 1/z。
 */
final class ScanZoom {
    static final float MANUAL = 2f;
    static final float MAX_AUTO = 3f;
    static final float TRIGGER_BELOW_PX = 4.5f;
    static final float TARGET_PX = 6f;
    static final long SETTLE_MS = 400;
    static final long HOLD_MS = 3_000;
    static final long MANUAL_QUIET_MS = 4_000;

    private final float maxZoom;
    private float base = 1f;
    private float zoom = 1f;
    private float cx = 0.5f;
    private float cy = 0.5f;
    private long changedAt = Long.MIN_VALUE / 2;
    private long lastSeen = Long.MIN_VALUE / 2;
    private long quietUntil = Long.MIN_VALUE / 2;

    /** @param maxDigital 相机最大数码变焦（SCALER_AVAILABLE_MAX_DIGITAL_ZOOM；拿不到传 1） */
    ScanZoom(float maxDigital) {
        this.maxZoom = Math.max(1f, maxDigital);
    }

    /** 换一个相机（重开相机）：保留手动档，自动拉近清零。 */
    ScanZoom withMax(float maxDigital) {
        ScanZoom z = new ScanZoom(maxDigital);
        z.base = Math.min(base, z.maxZoom);
        z.zoom = z.base;
        return z;
    }

    float zoom() { return zoom; }
    float centerX() { return cx; }
    float centerY() { return cy; }
    /** 现在是否放大着（按钮显示「缩小」）。 */
    boolean zoomedIn() { return zoom > 1.01f; }

    /**
     * 一帧的解码结果。frameW/H 是分析帧尺寸；visible 是分析帧在整幅里对应的范围（见 {@link #visible}）。
     * @return 变焦或中心变了（要重发相机请求）
     */
    boolean onFrame(QrFrameDecoder.Outcome o, int frameW, int frameH, float[] visible, long now) {
        if (o.found()) lastSeen = now;
        if (now - changedAt < SETTLE_MS) return false;
        if (o.found() && o.text == null && o.modulePx < TRIGGER_BELOW_PX && now >= quietUntil) {
            float want = Math.min(Math.min(MAX_AUTO, maxZoom), zoom * TARGET_PX / o.modulePx);
            if (want > zoom * 1.15f) {
                // 码的位置（分析帧比例）→ 整幅比例
                float nx = visible[0] + o.cx / frameW * (visible[2] - visible[0]);
                float ny = visible[1] + o.cy / frameH * (visible[3] - visible[1]);
                set(want, nx, ny, now);
                return true;
            }
        }
        if (zoom > base && now - lastSeen > HOLD_MS) {
            set(base, 0.5f, 0.5f, now);
            return true;
        }
        return false;
    }

    /** 手动按钮。 */
    void toggle(long now) {
        if (zoomedIn()) {
            base = 1f;
            quietUntil = now + MANUAL_QUIET_MS;
        } else {
            base = Math.min(MANUAL, maxZoom);
        }
        set(base, 0.5f, 0.5f, now);
    }

    private void set(float z, float x, float y, long now) {
        zoom = z;
        float half = 0.5f / z;
        cx = clamp(x, half, 1 - half);
        cy = clamp(y, half, 1 - half);
        changedAt = now;
        lastSeen = now;
    }

    /** 裁切区域（整幅比例）：{左, 上, 右, 下}。 */
    float[] crop() {
        float half = 0.5f / zoom;
        return new float[] {cx - half, cy - half, cx + half, cy + half};
    }

    /**
     * 分析帧实际看到的范围（整幅比例）：相机把裁切区域按输出流的宽高比再居中裁一次。
     * @param arrayW / arrayH 传感器有效区像素宽高；streamW / streamH 分析流宽高
     */
    static float[] visible(float[] crop, int arrayW, int arrayH, int streamW, int streamH) {
        float cw = (crop[2] - crop[0]) * arrayW;
        float ch = (crop[3] - crop[1]) * arrayH;
        float vw = cw, vh = ch;
        if (cw * streamH > ch * streamW) vw = ch * streamW / streamH; // 输出更「窄」：左右裁
        else vh = cw * streamH / streamW;                             // 输出更「扁」：上下裁
        float mx = (crop[0] + crop[2]) / 2f, my = (crop[1] + crop[3]) / 2f;
        float hw = vw / arrayW / 2f, hh = vh / arrayH / 2f;
        return new float[] {mx - hw, my - hh, mx + hw, my + hh};
    }

    @Override
    public String toString() {
        return String.format(java.util.Locale.ROOT, "%.2f 倍（手动档 %.0f，中心 %.2f,%.2f）", zoom, base, cx, cy);
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
