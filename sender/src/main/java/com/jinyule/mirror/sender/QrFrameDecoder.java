package com.jinyule.mirror.sender;

import com.google.zxing.Binarizer;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.ResultPoint;
import com.google.zxing.ResultPointCallback;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.DecoderResult;
import com.google.zxing.common.DetectorResult;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.decoder.Decoder;
import com.google.zxing.qrcode.detector.Detector;
import com.google.zxing.qrcode.detector.FinderPattern;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 扫码页一帧亮度的二维码解码（DAY-scan-range；纯 Java，单测和离线模拟直接用）。
 * <ul>
 *   <li>只看中间的正方形（取景框那块）；TRY_HARDER（逐行找定位点，远处码小时不跳行）。</li>
 *   <li>按帧交替两种看法：整块；中间一半放大 2 倍（双线性）。每格只有两三个像素时，ZXing 找定位点要的
 *       1:1:3:1:1 整数像素比例会被量化坏掉，放大后就找得到、解得出（离线模拟 5 米从几乎为 0 提到一半以上）。
 *       试过 GlobalHistogram 二值化：电视等待页大片暗底时它直接放弃，没用。</li>
 *   <li>解不出来时也报告「看到了定位点」：位置和每格几像素，给自动拉近用（{@link ScanZoom}）。</li>
 *   <li>找到了三个定位点、但每格太小解不出：把码那一块放大 2 倍再解一次（只放大那一小块，开销小）。</li>
 * </ul>
 * 不是线程安全的：一个解码线程一个实例。
 */
final class QrFrameDecoder {
    /** 每格少于这么多像素时，解不出就把码那块放大再试。 */
    static final float UPSCALE_BELOW_PX = 4f;

    /** 一帧的结果；坐标是整帧（不是中间正方形）里的像素。 */
    static final class Outcome {
        /** 解出的文字；没解出 null。 */
        String text;
        /** 看到的定位点个数（0～3；3 表示三个定位点都找到了）。 */
        int finders;
        /** 定位点估计的每格像素（没看到定位点时 0）。 */
        float modulePx;
        /** 疑似码的中心（整帧坐标；没看到时 -1）。 */
        float cx = -1;
        float cy = -1;
        /** 哪一步解出来的：whole（整块）/ center2（中间放大）/ up2（定位点那块放大）。 */
        String pass;
        /** 本帧解码用时（毫秒）。 */
        long ms;

        boolean found() { return finders > 0 && modulePx > 0; }

        @Override
        public String toString() {
            return pass + (text != null ? " 解出" : " 没解出") + " 定位点=" + finders
                    + String.format(java.util.Locale.ROOT, " 每格=%.1f 中心=(%.0f,%.0f) %dms", modulePx, cx, cy, ms);
        }
    }

    private final Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
    private final Decoder decoder = new Decoder();
    private final List<FinderPattern> seen = new ArrayList<>();
    /** 为 false 时退回改之前的做法（只 Hybrid、不 TRY_HARDER、不放大）：离线对比用。 */
    private final boolean improved;
    private int frameNo;
    private final Upscaler upscaler = new Upscaler();
    private byte[] square;

    /** 每次打开相机创建一个。相机线程占用后，直到投递失败或解码结束才归还。 */
    static final class CameraFrame {
        private final AtomicBoolean busy = new AtomicBoolean();
        private final QrFrameDecoder decoder = new QrFrameDecoder();
        private byte[] pixels;
        private int side;

        boolean copy(ByteBuffer plane, int stride, int width, int height) {
            if (!busy.compareAndSet(false, true)) return false;
            try {
                side = Math.min(width, height);
                if (pixels == null || pixels.length != side * side) pixels = new byte[side * side];
                // 放大帧只需中心 1/4。取整顺序与整块截取后再居中相同，含奇数尺寸。
                int n = decoder.centerPass() ? side / 2 : side;
                int x = (width - side) / 2 + (side - n) / 2;
                int y = (height - side) / 2 + (side - n) / 2;
                ByteBuffer src = plane.duplicate();
                int offset = src.position() + y * stride + x;
                if (stride == n) {
                    src.position(offset);
                    src.get(pixels, 0, n * n);
                } else {
                    for (int row = 0; row < n; row++) {
                        src.position(offset + row * stride);
                        src.get(pixels, row * n, n);
                    }
                }
                return true;
            } catch (RuntimeException e) {
                discard();
                throw e;
            }
        }

        Outcome decode() {
            try {
                return decoder.decode(pixels, side, side, side, true);
            } finally {
                discard();
            }
        }

        void discard() { busy.set(false); }
    }

    private boolean centerPass() {
        return improved && (frameNo & 1) != 0;
    }

    QrFrameDecoder() {
        this(true);
    }

    QrFrameDecoder(boolean improved) {
        this.improved = improved;
        if (improved) hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.NEED_RESULT_POINT_CALLBACK, (ResultPointCallback) p -> {
            if (p instanceof FinderPattern) seen.add((FinderPattern) p);
        });
    }

    /** 一帧亮度（每行 stride 字节，w×h）中间正方形里的二维码。 */
    Outcome decode(byte[] data, int stride, int w, int h) {
        return decode(data, stride, w, h, false);
    }

    private Outcome decode(byte[] data, int stride, int w, int h, boolean packedCenter) {
        long t0 = System.nanoTime();
        Outcome o = new Outcome();
        int side = Math.min(w, h);
        int left = (w - side) / 2;
        int top = (h - side) / 2;
        boolean center = centerPass();
        frameNo++;
        if (center) {
            // 中间一半（side/2 见方）放大 2 倍：坐标和每格大小折回整帧
            int half = side / 2;
            int cl = left + (side - half) / 2, ct = top + (side - half) / 2;
            byte[] up = packedCenter ? upscaler.scale(data, half, 0, 0, half, half)
                    : upscaler.scale(data, stride, cl, ct, half, half);
            PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(up, half * 2, half * 2, 0, 0, half * 2, half * 2, false);
            o.pass = "center2";
            attempt(src, o);
            if (o.cx >= 0) {
                o.cx = cl + o.cx / 2f;
                o.cy = ct + o.cy / 2f;
                o.modulePx /= 2f;
            }
        } else {
            // ZXing 对带行间距的图每次 getMatrix 都会再分配整块。只整理一次，局部重试也复用。
            if (stride != side || h != side) {
                if (square == null || square.length != side * side) square = new byte[side * side];
                for (int row = 0; row < side; row++) {
                    System.arraycopy(data, (top + row) * stride + left, square, row * side, side);
                }
                data = square;
            }
            PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(data, side, side, 0, 0, side, side, false);
            o.pass = "whole";
            DetectorResult det = attempt(src, o);
            if (o.text == null && improved && det != null && o.modulePx > 0 && o.modulePx < UPSCALE_BELOW_PX) {
                upscaled(src, det, o);
            }
            if (o.cx >= 0) {
                o.cx += left;
                o.cy += top;
            }
        }
        o.ms = (System.nanoTime() - t0) / 1_000_000;
        return o;
    }

    /** 二值化 → 找定位点 → 解码；三个定位点都找到时返回探测结果（解没解出都返回）。 */
    private DetectorResult attempt(LuminanceSource src, Outcome o) {
        seen.clear();
        Binarizer b = new HybridBinarizer(src);
        DetectorResult det = null;
        try {
            BitMatrix m = b.getBlackMatrix();
            det = new Detector(m).detect(hints);
            ResultPoint[] p = det.getPoints();
            int dim = det.getBits().getWidth();
            if (p.length >= 3 && dim > 7) {
                // 左下、左上、右上三个定位点中心相距 (dim - 7) 格
                float d = (ResultPoint.distance(p[0], p[1]) + ResultPoint.distance(p[1], p[2])) / 2f;
                o.modulePx = d / (dim - 7);
                o.finders = 3;
                o.cx = (p[0].getX() + p[2].getX()) / 2f;
                o.cy = (p[0].getY() + p[2].getY()) / 2f;
            }
            DecoderResult r = decoder.decode(det.getBits(), hints);
            o.text = r.getText();
        } catch (ReaderException | RuntimeException e) {
            if (o.finders == 0) fromSeen(o);
        }
        return det;
    }

    /** 没凑齐三个定位点：用找到的疑似定位点（每格大小相近的两个以上，或一个很确定的）估位置和大小。 */
    private void fromSeen(Outcome o) {
        if (seen.isEmpty()) return;
        FinderPattern best = null;
        int bestN = 0;
        for (FinderPattern a : seen) {
            int n = 0;
            for (FinderPattern b : seen) {
                float r = a.getEstimatedModuleSize() / b.getEstimatedModuleSize();
                // 同一个码的定位点：大小差不多，相距不超过 60 格
                if (r > 0.7f && r < 1.43f && ResultPoint.distance(a, b) < 60 * a.getEstimatedModuleSize()) n++;
            }
            if (n > bestN) {
                bestN = n;
                best = a;
            }
        }
        if (best == null || bestN < 2) return;
        float sx = 0, sy = 0, sm = 0;
        int n = 0;
        for (FinderPattern b : seen) {
            float r = best.getEstimatedModuleSize() / b.getEstimatedModuleSize();
            if (r > 0.7f && r < 1.43f && ResultPoint.distance(best, b) < 60 * best.getEstimatedModuleSize()) {
                sx += b.getX();
                sy += b.getY();
                sm += b.getEstimatedModuleSize();
                n++;
            }
        }
        o.finders = Math.min(2, n);
        o.cx = sx / n;
        o.cy = sy / n;
        o.modulePx = sm / n;
    }

    /** 码那一块（定位点外再留 6 格）放大 2 倍（双线性）再解一次。 */
    private void upscaled(PlanarYUVLuminanceSource src, DetectorResult det, Outcome o) {
        ResultPoint[] p = det.getPoints();
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, maxX = -1, maxY = -1;
        for (ResultPoint q : p) {
            minX = Math.min(minX, q.getX());
            minY = Math.min(minY, q.getY());
            maxX = Math.max(maxX, q.getX());
            maxY = Math.max(maxY, q.getY());
        }
        float pad = 10 * o.modulePx;
        int sw = src.getWidth(), sh = src.getHeight();
        int x0 = Math.max(0, (int) (minX - pad)), y0 = Math.max(0, (int) (minY - pad));
        int x1 = Math.min(sw, (int) Math.ceil(maxX + pad)), y1 = Math.min(sh, (int) Math.ceil(maxY + pad));
        int cw = x1 - x0, ch = y1 - y0;
        if (cw < 8 || ch < 8 || cw > 600 || ch > 600) return;
        byte[] lum = src.getMatrix();
        byte[] up = upscaler.scale(lum, sw, x0, y0, cw, ch);
        PlanarYUVLuminanceSource big = new PlanarYUVLuminanceSource(up, cw * 2, ch * 2, 0, 0, cw * 2, ch * 2, false);
        Outcome u = new Outcome();
        attempt(big, u);
        if (u.text != null) {
            o.text = u.text;
            o.pass = "up2";
        }
    }

    /**
     * 亮度图（每行 stride）里 (x0,y0,w,h) 那块放大 2 倍，双线性。2 倍时每个输出像素落在两个源像素的 1/4 或 3/4 处，
     * 权重固定为 (1,3)/4，用整数算（真机上浮点版放大 720 见方要 60 多毫秒）。
     */
    static byte[] upscale2(byte[] lum, int stride, int x0, int y0, int w, int h) {
        return new Upscaler().scale(lum, stride, x0, y0, w, h);
    }

    /** 两行水平插值足够产出相邻的两行。中间值保留四倍精度，最后一次性舍入。 */
    private static final class Upscaler {
        private int[] rowA, rowB;
        private byte[] out;

        byte[] scale(byte[] lum, int stride, int x0, int y0, int w, int h) {
            int ow = w * 2;
            if (out == null || out.length < ow * h * 2) out = new byte[ow * h * 2];
            if (rowA == null || rowA.length < ow) {
                rowA = new int[ow];
                rowB = new int[ow];
            }
            int[] previous = rowA, current = rowB;
            for (int y = 0; y < h; y++) {
                int offset = (y0 + y) * stride + x0;
                for (int i = 0; i < w; i++) {
                    int base = (lum[offset + i] & 255) * 3;
                    current[2 * i] = base + (lum[offset + Math.max(i - 1, 0)] & 255);
                    current[2 * i + 1] = base + (lum[offset + Math.min(i + 1, w - 1)] & 255);
                }
                int dest = 2 * y * ow;
                if (y == 0) {
                    for (int x = 0; x < ow; x++) out[x] = (byte) ((current[x] + 2) >> 2);
                } else {
                    for (int x = 0; x < ow; x++) {
                        int a = previous[x], b = current[x];
                        out[dest - ow + x] = (byte) ((3 * a + b + 8) >> 4);
                        out[dest + x] = (byte) ((a + 3 * b + 8) >> 4);
                    }
                }
                int[] swap = previous;
                previous = current;
                current = swap;
            }
            int last = (2 * h - 1) * ow;
            for (int x = 0; x < ow; x++) out[last + x] = (byte) ((previous[x] + 2) >> 2);
            return out;
        }
    }
}
