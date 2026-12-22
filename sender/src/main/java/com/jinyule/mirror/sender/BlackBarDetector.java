package com.jinyule.mirror.sender;

import java.util.Arrays;
import java.util.Locale;

/**
 * 自动裁黑边（DESIGN 第 6 节）的判断逻辑，纯 Java，便于单元测试。GL 读回由 {@link FramePacer} 完成。
 *
 * <p>输入是完整画面（不是裁剪后的画面）的两条亮度剖面：每一列的最大/最小亮度、每一行的最大/最小亮度（0–255）。
 * 列剖面下标 0 = 最左，行剖面下标 0 = 最下（GL 纹理坐标，v 向上）。输出内容区域 {u0, v0, u1, v1}（0–1）。
 *
 * <p>防误裁：
 * <ul>
 *   <li>黑 = 整列/整行最大亮度 ≤ {@value #BLACK_MAX} 且最大最小差 ≤ {@value #BLACK_SPREAD}（纯黑、均匀）。
 *       暗场景里总有亮点或噪声，整列都这么黑的极少。</li>
 *   <li>整幅画面都很暗（内容区最亮处 &lt; {@value #DARK_FRAME_MAX}）或全黑时不下结论（返回 null），不会因此收紧裁剪。</li>
 *   <li>状态栏、导航条这类贴边的细条（≤6%）如果后面紧跟一大段黑（≥4% 且 ≥ 细条的 2 倍），连同细条一起算作黑边。</li>
 *   <li>按比例：单侧黑边 &lt;3% 当作没有（裁掉也没多少好处，反而要重建编码器）；只有一侧有黑边时，这一侧 ≥10% 才裁；
 *       裁完内容不足 20% 也不裁（竖屏里 16:9 视频约占 25% 高度）。</li>
 * </ul>
 *
 * <p>滞后（{@link #update}）：检测到的内容区比当前裁剪大（被裁掉的地方出现了非黑内容）立即放大；
 * 比当前裁剪小时要连续约 1 秒结果一致、且离上次变化超过冷却时间才收紧。冷却从 3 秒起，
 * 短时间内反复"收紧后又放大"（比如黑边里时有时无的字幕）就加倍，最长 60 秒。
 */
final class BlackBarDetector {
    static final int BLACK_MAX = 20;
    static final int BLACK_SPREAD = 12;
    static final int DARK_FRAME_MAX = 48;
    static final float[] FULL = {0f, 0f, 1f, 1f};

    static final long STABLE_NS = 1_000_000_000L;
    static final long MIN_COOLDOWN_NS = 3_000_000_000L;
    static final long MAX_COOLDOWN_NS = 60_000_000_000L;
    /** 认为"没变"的容差（每条边，占画面比例）。 */
    static final float TOLERANCE = 0.006f;

    private float[] current = FULL;
    private float[] candidate;
    private long candidateSinceNs;
    private long lastChangeNs = Long.MIN_VALUE / 2;
    private long cooldownNs = MIN_COOLDOWN_NS;

    /** 当前应使用的裁剪区域。 */
    float[] current() {
        return current;
    }

    /** 回到完整画面（旋转、关闭开关时）。 */
    void reset() {
        current = FULL;
        candidate = null;
        lastChangeNs = Long.MIN_VALUE / 2;
        cooldownNs = MIN_COOLDOWN_NS;
    }

    /**
     * 喂入一次检测结果（null = 无法判断），返回裁剪区域是否改变（改变后用 {@link #current()} 取新值）。
     */
    boolean update(float[] detected, long nowNs) {
        if (detected == null) {
            candidate = null;
            return false;
        }
        if (outside(detected, current)) {
            // 被裁掉的区域里出现了内容：立即放大到能容下它（另外几条边不在这里收紧）
            float[] next = {
                    Math.min(current[0], detected[0]), Math.min(current[1], detected[1]),
                    Math.max(current[2], detected[2]), Math.max(current[3], detected[3])};
            // 刚收紧不久又要放大：说明这里的黑边不稳定，加长下次收紧的冷却
            cooldownNs = nowNs - lastChangeNs < 30_000_000_000L
                    ? Math.min(MAX_COOLDOWN_NS, cooldownNs * 2) : MIN_COOLDOWN_NS;
            current = next;
            candidate = null;
            lastChangeNs = nowNs;
            return true;
        }
        if (close(detected, current)) {
            candidate = null;
            return false;
        }
        // 比当前裁剪更小：要稳定一段时间
        if (candidate == null || !close(detected, candidate)) {
            candidate = detected;
            candidateSinceNs = nowNs;
            return false;
        }
        if (nowNs - candidateSinceNs >= STABLE_NS && nowNs - lastChangeNs >= cooldownNs) {
            current = detected;
            candidate = null;
            if (nowNs - lastChangeNs >= MAX_COOLDOWN_NS) cooldownNs = MIN_COOLDOWN_NS;
            lastChangeNs = nowNs;
            return true;
        }
        return false;
    }

    /** a 有没有超出 b（超出容差）。 */
    private static boolean outside(float[] a, float[] b) {
        return a[0] < b[0] - TOLERANCE || a[1] < b[1] - TOLERANCE
                || a[2] > b[2] + TOLERANCE || a[3] > b[3] + TOLERANCE;
    }

    static boolean close(float[] a, float[] b) {
        for (int i = 0; i < 4; i++) {
            if (Math.abs(a[i] - b[i]) > TOLERANCE) return false;
        }
        return true;
    }

    static boolean isFull(float[] c) {
        return close(c, FULL);
    }

    // ---------------- 单帧分析 ----------------

    /**
     * 分析一帧的亮度剖面，返回内容区域 {u0, v0, u1, v1}；全黑或整幅太暗时返回 null。
     */
    static float[] analyze(int[] colMax, int[] colMin, int w, int[] rowMax, int[] rowMin, int h) {
        boolean[] colBlack = new boolean[w];
        boolean[] rowBlack = new boolean[h];
        int blackCols = 0;
        for (int i = 0; i < w; i++) {
            colBlack[i] = isBlack(colMax[i], colMin[i]);
            if (colBlack[i]) blackCols++;
        }
        for (int i = 0; i < h; i++) rowBlack[i] = isBlack(rowMax[i], rowMin[i]);
        if (blackCols == w) return null; // 全黑（黑场、转场）：不下结论

        int[] x = axis(colBlack, w);
        int[] y = axis(rowBlack, h);
        // 内容区里最亮的地方都很暗：暗场景，黑/非黑分不可靠，不下结论
        int brightest = 0;
        for (int i = x[0]; i < w - x[1]; i++) brightest = Math.max(brightest, colMax[i]);
        if (brightest < DARK_FRAME_MAX) return null;
        return new float[] {
                (float) x[0] / w, (float) y[0] / h, (float) (w - x[1]) / w, (float) (h - y[1]) / h};
    }

    /** 判「整块纯黑」的亮度上限：系统不让录的画面投出来是 0；暗场电影总有比这亮的点。 */
    static final int PURE_BLACK_MAX = 4;
    /** 判整块纯黑时每边不看的比例：手机的状态栏、导航条照常投出来，不能因为它们就说不黑。 */
    static final double PURE_BLACK_SKIP = 0.07;

    /** 去掉四边（状态栏、导航条）以后，中间是不是整块纯黑（BEHAVIOR-SPEC 第 53 节）。 */
    static boolean pureBlack(int[] colMax, int w, int[] rowMax, int h) {
        return pureBlack(colMax, w) && pureBlack(rowMax, h);
    }

    private static boolean pureBlack(int[] max, int n) {
        int skip = (int) Math.ceil(n * PURE_BLACK_SKIP);
        for (int i = skip; i < n - skip; i++) {
            if (max[i] > PURE_BLACK_MAX) return false;
        }
        return n > 0;
    }

    static boolean isBlack(int max, int min) {
        return max <= BLACK_MAX && max - min <= BLACK_SPREAD;
    }

    /** 一条轴两端的黑边长度 {起点侧, 终点侧}（已按比例规则取舍）。 */
    static int[] axis(boolean[] black, int n) {
        int a = edgeBar(black, n, true);
        int b = edgeBar(black, n, false);
        if (a < n * 0.03) a = 0;
        if (b < n * 0.03) b = 0;
        // 只有一侧：比例够大才裁
        if ((a == 0) != (b == 0) && Math.max(a, b) < n * 0.10) return new int[] {0, 0};
        if (n - a - b < n * 0.20) return new int[] {0, 0};
        return new int[] {a, b};
    }

    /** 从一端数黑边长度：允许贴边一条细的非黑条（状态栏/导航条），但它后面必须紧跟一大段黑。 */
    static int edgeBar(boolean[] black, int n, boolean fromStart) {
        int i = 0;
        while (i < n && !black[idx(i, n, fromStart)]) i++;
        int strip = i;
        if (strip == n) return 0;
        if (strip > n * 0.06) return 0; // 内容从边上就开始
        int j = strip;
        while (j < n && black[idx(j, n, fromStart)]) j++;
        int run = j - strip;
        if (strip > 0 && run < Math.max(n * 0.04, strip * 2.0)) return 0;
        return strip + run;
    }

    private static int idx(int i, int n, boolean fromStart) {
        return fromStart ? i : n - 1 - i;
    }

    static String text(float[] c) {
        return c == null ? "null" : String.format(Locale.ROOT, "[%.3f,%.3f - %.3f,%.3f]", c[0], c[1], c[2], c[3]);
    }

    @Override
    public String toString() {
        return text(current) + " candidate=" + Arrays.toString(candidate);
    }
}
