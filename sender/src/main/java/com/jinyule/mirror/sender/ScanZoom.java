package com.jinyule.mirror.sender;

/**
 * 扫码页的变焦（DAY-scan-range；纯 Java，单测直接用）：手动「拉近」按钮 + 像微信那样的自动拉近。
 * <p>自动拉近要「自然」（12-20 第一版实测的用户反馈：拉近后有时反而更差），规则：
 * <ul>
 *   <li>看到码（定位点）但解不出、每格不到 {@link #TRIGGER_BELOW_PX} 像素，并且这样连续 {@link #DWELL_MS}
 *       还没解出来才拉——近处下一两帧就能解出的不拉；偶尔一帧误认的定位点也不拉。</li>
 *   <li>一次拉到位（让每格约 {@link #TARGET_PX} 像素），最多 {@link #MAX_AUTO} 倍：传感器 4096 宽、分析帧 1920 宽，
 *       超过约 2 倍只是插值，不多细节，反而把手抖放大。拉近后不再二次拉。</li>
 *   <li>不主动居中：画面中心不动，只有码会跑出拉近后画面中间 {@link #KEEP_INSIDE} 范围时才挪到刚好够。</li>
 *   <li>变焦用 {@link #ANIM_MS} 平滑过渡（{@link #cropAt}），过渡完再等 {@link #SETTLE_MS} 才看新帧。</li>
 *   <li>拉近后丢码 {@link #HOLD_MS} 才平滑退回手动档；退回后 {@link #REARM_MS} 内不再拉，免得来回抽。</li>
 *   <li>手动按钮：没放大 → 手动 2 倍；已放大（手动或自动）→ 回 1 倍，{@link #MANUAL_QUIET_MS} 内不自动拉。</li>
 * </ul>
 * 位置用相机整幅画面（传感器有效区）的比例表示：中心 (0.5, 0.5)，变焦 z 时裁切宽高是整幅的 1/z。
 */
final class ScanZoom {
    static final float MANUAL = 2f;
    static final float MAX_AUTO = 2f;
    static final float TRIGGER_BELOW_PX = 4f;
    static final float TARGET_PX = 5.5f;
    /** 拉近倍数不到当前的这么多倍就不值得动。 */
    static final float MIN_STEP = 1.25f;
    static final long DWELL_MS = 500;
    /** 看到码的「连续」：两次看到之间断开不超过这么久。 */
    static final long GAP_MS = 300;
    static final long ANIM_MS = 300;
    static final long SETTLE_MS = 200;
    static final long HOLD_MS = 5_000;
    static final long REARM_MS = 1_500;
    static final long MANUAL_QUIET_MS = 4_000;
    /** 码中心要留在拉近后画面中间这个比例（半宽的比例）以内。 */
    static final float KEEP_INSIDE = 0.6f;

    private final float maxZoom;
    private float base = 1f;
    /** 目标（过渡结束后）的变焦和中心。 */
    private float zoom = 1f;
    private float cx = 0.5f;
    private float cy = 0.5f;
    /** 过渡起点。 */
    private float fromZoom = 1f;
    private float fromCx = 0.5f;
    private float fromCy = 0.5f;
    private boolean auto;
    private long changedAt = Long.MIN_VALUE / 2;
    private long lastSeen = Long.MIN_VALUE / 2;
    /** 这一段「看到小码」从什么时候开始、最近一次在什么时候。 */
    private long seenSince = Long.MIN_VALUE / 2;
    private long lastSmall = Long.MIN_VALUE / 2;
    private long quietUntil = Long.MIN_VALUE / 2;

    /** @param maxDigital 相机最大数码变焦（SCALER_AVAILABLE_MAX_DIGITAL_ZOOM；拿不到传 1） */
    ScanZoom(float maxDigital) {
        this.maxZoom = Math.max(1f, maxDigital);
    }

    /** 换一个相机（重开相机）：保留手动档，自动拉近清零，不过渡。 */
    ScanZoom withMax(float maxDigital) {
        ScanZoom z = new ScanZoom(maxDigital);
        z.base = Math.min(base, z.maxZoom);
        z.zoom = z.fromZoom = z.base;
        return z;
    }

    /** 目标倍数（过渡中也是终点的值）。 */
    float zoom() { return zoom; }
    float centerX() { return cx; }
    float centerY() { return cy; }
    /** 现在是否放大着（按钮显示「还原」）。 */
    boolean zoomedIn() { return zoom > 1.01f; }
    /** 当前是自动拉近（不是手动档）。 */
    boolean auto() { return auto; }
    /** 还在过渡中（要继续刷相机请求）。 */
    boolean animating(long now) { return now - changedAt < ANIM_MS; }

    /**
     * 一帧的解码结果。frameW/H 是分析帧尺寸；visible 是这帧在整幅里对应的范围（见 {@link #visible}）。
     * @return 开始了一次变焦（要按 {@link #cropAt} 刷相机请求直到过渡结束）
     */
    boolean onFrame(QrFrameDecoder.Outcome o, int frameW, int frameH, float[] visible, long now) {
        if (now - changedAt < ANIM_MS + SETTLE_MS) {
            // 过渡中的帧裁切不准：只记「看到了」，不做决定
            if (o.found()) lastSeen = now;
            return false;
        }
        boolean small = o.found() && o.text == null && o.modulePx < TRIGGER_BELOW_PX;
        // 远处时「整块」那帧常常找不到、「中间放大」那帧找得到：没看到的帧不清零，断开超过 GAP_MS 才重新计时
        if (small) {
            if (now - lastSmall > GAP_MS) seenSince = now;
            lastSmall = now;
        }
        if (o.found()) lastSeen = now;
        if (small && !auto && now >= quietUntil && now - seenSince >= DWELL_MS) {
            float want = Math.min(Math.min(MAX_AUTO, maxZoom), zoom * TARGET_PX / o.modulePx);
            if (want >= zoom * MIN_STEP) {
                float nx = visible[0] + o.cx / frameW * (visible[2] - visible[0]);
                float ny = visible[1] + o.cy / frameH * (visible[3] - visible[1]);
                float keep = KEEP_INSIDE * 0.5f / want;
                auto = true;
                set(want, follow(cx, nx, keep), follow(cy, ny, keep), now);
                return true;
            }
        }
        if (auto && now - lastSeen > HOLD_MS) {
            auto = false;
            quietUntil = now + ANIM_MS + REARM_MS;
            set(base, 0.5f, 0.5f, now);
            return true;
        }
        return false;
    }

    /** 中心尽量不动：码离中心超过 keep 时只挪到刚好在 keep 以内。 */
    private static float follow(float c, float code, float keep) {
        if (code > c + keep) return code - keep;
        if (code < c - keep) return code + keep;
        return c;
    }

    /** 手动按钮。 */
    void toggle(long now) {
        if (zoomedIn()) {
            base = 1f;
            quietUntil = now + MANUAL_QUIET_MS;
        } else {
            base = Math.min(MANUAL, maxZoom);
        }
        auto = false;
        set(base, 0.5f, 0.5f, now);
    }

    private void set(float z, float x, float y, long now) {
        float[] cur = cropAt(now);
        fromZoom = 1f / (cur[2] - cur[0]);
        fromCx = (cur[0] + cur[2]) / 2f;
        fromCy = (cur[1] + cur[3]) / 2f;
        zoom = z;
        float half = 0.5f / z;
        cx = clamp(x, half, 1 - half);
        cy = clamp(y, half, 1 - half);
        changedAt = now;
        lastSeen = now;
        lastSmall = Long.MIN_VALUE / 2;
    }

    /** 过渡结束后的裁切区域（整幅比例）：{左, 上, 右, 下}。 */
    float[] crop() {
        return rect(zoom, cx, cy);
    }

    /** now 时刻的裁切区域：从起点按缓出曲线过渡到目标。 */
    float[] cropAt(long now) {
        float t = ANIM_MS <= 0 ? 1f : clamp((now - changedAt) / (float) ANIM_MS, 0f, 1f);
        if (t >= 1f) return crop();
        float e = 1f - (1f - t) * (1f - t);
        // 视野宽度（1/z）线性插值，看起来是匀速缩放
        float w = 1f / fromZoom + (1f / zoom - 1f / fromZoom) * e;
        float x = fromCx + (cx - fromCx) * e;
        float y = fromCy + (cy - fromCy) * e;
        float z = 1f / w;
        float half = 0.5f / z;
        return rect(z, clamp(x, half, 1 - half), clamp(y, half, 1 - half));
    }

    private static float[] rect(float z, float x, float y) {
        float half = 0.5f / z;
        return new float[] {x - half, y - half, x + half, y + half};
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
        return String.format(java.util.Locale.ROOT, "%.2f 倍（%s，手动档 %.0f，中心 %.2f,%.2f）", zoom,
                auto ? "自动" : "手动", base, cx, cy);
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
