package com.jinyule.mirror.sender;

import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.google.zxing.qrcode.encoder.ByteMatrix;
import com.google.zxing.qrcode.encoder.Encoder;

import java.util.Locale;
import java.util.Random;

/**
 * 扫码距离离线模拟（DAY-scan-range）：电视等待页上的发现码（73 字符、版本 4、每格 12 像素）在手机分析帧里
 * 远处是什么样，改前（只 Hybrid、不 TRY_HARDER、不拉近）和改后（{@link QrFrameDecoder} + {@link ScanZoom}）各解出多少。
 * <p>模型（参数见 {@link Setup}）：
 * <ul>
 *   <li>手机竖拿，分析帧 1920×1440（传感器横向），电视码的横向落在帧的 1440 那一边；1440 那边视角默认 59°
 *       （23mm 等效主摄 4:3 短边）。</li>
 *   <li>传感器（合并后 4096×3072）缩到 1920×1440：1 倍时一个分析像素 ≈ 2.13 个传感器像素；数码裁切 z 倍后
 *       一个分析像素 ≈ 2.13/z 个传感器像素（z 超过 2.13 就是插值放大）。</li>
 *   <li>镜头模糊 σ=1 个传感器像素，手抖/跑焦模糊 0.2～0.6 个 1 倍分析像素（拉近后跟着放大），3×3 超采样积分，
 *       曝光增益 0.9～1.8 倍后截断（白底冲掉、黑格变细），噪声 σ=3，旋转 ±6°、梯形 ±4%，码中心偏离 ±80 像素。</li>
 * </ul>
 * 每个「一次扫码」随机一组拿法（偏移、旋转、梯形、曝光），连续 {@link Setup#frames} 帧（每帧噪声和抖动不同），
 * 任一帧解出算这次扫到。
 */
class ScanRangeSim {
    static final String CONTENT = "https://jinyule.github.io/android-tv-mirror/tv/#2:H10.100.10.98:TABCD2345";
    static final int W = 1920, H = 1440;

    static final class Setup {
        double inches = 55;
        double fovShortDeg = 59;
        /** 合并后传感器像素 / 1 倍分析像素。 */
        double nativePerPx = 2.13;
        /** 每次扫码分析几帧、帧间隔（真机约 30 帧每秒，这里按 15 帧每秒算，偏保守）。 */
        int frames = 15;
        long frameMs = 66;
        long seed = 1;
        /** 每个分析像素超采样 ss×ss（积分成传感器像素）；单测用 2 省时间。 */
        int ss = 3;
    }

    /** 电视画面（1920×1080）上码所在的格子：1332,294 起 492×492 的米白底，码 33 格、每格 12、四周空 4 格。 */
    final ByteMatrix qr;
    /** 解出的文字要以这个结尾（换成真机截图时改成截图里的令牌）。 */
    String expectSuffix = CONTENT;
    static final int TILE_X = 1332, TILE_Y = 294, MOD = 12, QUIET = 4;
    /** 这一次模拟的码：格子左上角、每格像素、深 / 浅 / 页面底的亮度（默认是等待页的发现码）。 */
    final int tileX, tileY, mod, darkLum, lightLum, pageLum;

    ScanRangeSim() {
        this(encode(CONTENT, ErrorCorrectionLevel.L), TILE_X, TILE_Y, MOD, 22, 232, 14, CONTENT);
        if (qr.getWidth() != 33) throw new IllegalStateException("不是版本 4: " + qr.getWidth());
    }

    /** 任意一个码（DAY2-pairqr-far：电视上的配对码，改前改后的版本、每格像素、位置不同）。 */
    ScanRangeSim(ByteMatrix qr, int tileX, int tileY, int mod, int darkLum, int lightLum, int pageLum, String expect) {
        this.qr = qr;
        this.tileX = tileX;
        this.tileY = tileY;
        this.mod = mod;
        this.darkLum = darkLum;
        this.lightLum = lightLum;
        this.pageLum = pageLum;
        this.expectSuffix = expect;
    }

    static ByteMatrix encode(String text, ErrorCorrectionLevel ecl) {
        try {
            return Encoder.encode(text, ecl).getMatrix();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 含静区的格子边长（电视像素）。 */
    int tileSide() {
        return (QUIET * 2 + qr.getWidth()) * mod;
    }

    /** 电视上 (x, y) 处的亮度（0～255，线性）。 */
    int tv(double x, double y) {
        double tx = x - tileX, ty = y - tileY;
        int n = qr.getWidth();
        int tile = tileSide();
        if (tx < 0 || ty < 0 || tx >= tile || ty >= tile) return pageLum;
        int mx = (int) (tx / mod) - QUIET, my = (int) (ty / mod) - QUIET;
        if (mx >= 0 && my >= 0 && mx < n && my < n && qr.get(mx, my) == 1) return darkLum;
        return lightLum;
    }

    /** 一次扫码的拿法。 */
    static final class Hold {
        double ox, oy, rot, keyX, keyY, gain;

        static Hold random(Random r) {
            Hold h = new Hold();
            h.ox = (r.nextDouble() * 2 - 1) * 80;
            h.oy = (r.nextDouble() * 2 - 1) * 80;
            h.rot = Math.toRadians((r.nextDouble() * 2 - 1) * 6);
            h.keyX = (r.nextDouble() * 2 - 1) * 0.04;
            h.keyY = (r.nextDouble() * 2 - 1) * 0.04;
            h.gain = 0.9 + r.nextDouble() * 0.9;
            return h;
        }
    }

    /**
     * 渲染一帧亮度（W×H，只画中间 H×H 那块，解码也只看那块）。
     * @param pxPerTv 1 倍时一个电视像素占几个分析像素
     * @param zoom 数码变焦倍数；centerOffX/Y 拉近后码中心相对帧中心的偏移（分析像素，已乘过倍数）
     */
    byte[] frame(Setup s, Hold h, double pxPerTv, double zoom, double offX, double offY, Random r) {
        double scale = pxPerTv * zoom;
        double fcx = W / 2.0 + offX, fcy = H / 2.0 + offY;
        double tcx = tileX + tileSide() / 2.0, tcy = tileY + tileSide() / 2.0;
        double cos = Math.cos(h.rot), sin = Math.sin(h.rot);
        int x0 = (W - H) / 2;
        double opt = zoom / s.nativePerPx;
        double shake = (0.2 + r.nextDouble() * 0.4) * zoom;
        double sigma = Math.sqrt(opt * opt + shake * shake);
        // 若采样落在码卡内，d=max(|u|,|v|) ≤ R·|k| ≤ R·(1+a·d)。
        // 解出保守包围盒，再留卷积半径与一个整像素。透视太强就退回全幅。
        double radius = tileSide() * scale * (Math.abs(cos) + Math.abs(sin)) / 2;
        double a = (Math.abs(h.keyX) + Math.abs(h.keyY)) * 4 / H;
        double pad = a * radius < 1 ? radius / (1 - a * radius) + Math.ceil(3 * sigma) + 1
                : Double.POSITIVE_INFINITY;
        int left = Math.max(0, (int) Math.floor(fcx - x0 - pad));
        int right = Math.min(H, (int) Math.ceil(fcx - x0 + pad));
        int top = Math.max(0, (int) Math.floor(fcy - pad));
        int bottom = Math.min(H, (int) Math.ceil(fcy + pad));
        int width = Math.max(0, right - left);
        int height = Math.max(0, bottom - top);
        float[] img = new float[width * height];
        final int ss = s.ss;
        for (int y = top; y < bottom; y++) {
            for (int x = left; x < right; x++) {
                double acc = 0;
                for (int sy = 0; sy < ss; sy++) {
                    for (int sx = 0; sx < ss; sx++) {
                        double u = x0 + x + (sx + 0.5) / ss - fcx;
                        double v = y + (sy + 0.5) / ss - fcy;
                        double k = 1 + h.keyX * v / H * 4 + h.keyY * u / H * 4;
                        u /= k;
                        v /= k;
                        double ru = cos * u + sin * v, rv = -sin * u + cos * v;
                        acc += tv(tcx + ru / scale, tcy + rv / scale);
                    }
                }
                img[(y - top) * width + x - left] = (float) (acc / (ss * ss));
            }
        }
        float background = blur(img, width, height, sigma);
        byte[] out = new byte[W * H];
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < H; x++) {
                // 随机流和全图版逐像素一致，不能跳过背景的高斯噪声。
                float sample = y >= top && y < bottom && x >= left && x < right
                        ? img[(y - top) * width + x - left] : background;
                double vv = sample * h.gain + 6 + r.nextGaussian() * 3;
                out[y * W + x0 + x] = (byte) Math.max(0, Math.min(255, (int) Math.round(vv)));
            }
        }
        return out;
    }

    private float blur(float[] a, int w, int hgt, double sigma) {
        if (sigma < 0.05) return pageLum;
        int rad = (int) Math.ceil(sigma * 3);
        float[] k = new float[rad * 2 + 1];
        float sum = 0;
        for (int i = -rad; i <= rad; i++) sum += k[i + rad] = (float) Math.exp(-i * i / (2 * sigma * sigma));
        for (int i = 0; i < k.length; i++) k[i] /= sum;
        float[] t = new float[a.length];
        for (int y = 0; y < hgt; y++)
            for (int x = 0; x < w; x++) {
                float v = 0;
                for (int i = -rad; i <= rad; i++) v += a[y * w + Math.max(0, Math.min(w - 1, x + i))] * k[i + rad];
                t[y * w + x] = v;
            }
        for (int y = 0; y < hgt; y++)
            for (int x = 0; x < w; x++) {
                float v = 0;
                for (int i = -rad; i <= rad; i++) v += t[Math.max(0, Math.min(hgt - 1, y + i)) * w + x] * k[i + rad];
                a[y * w + x] = v;
            }
        // 常量背景也要按原浮点顺序做两次卷积，否则叠加曝光噪声后偶尔差一个灰阶。
        float horizontal = 0, background = 0;
        for (float weight : k) horizontal += pageLum * weight;
        for (float weight : k) background += horizontal * weight;
        return background;
    }

    /** 1 倍时一个电视像素占几个分析像素：电视宽 / 1920 × 分析帧短边每米像素。 */
    static double pxPerTv(Setup s, double meters) {
        double tvW = s.inches * 0.0254 * 16 / Math.hypot(16, 9);
        double pxPerM = H / (2 * meters * Math.tan(Math.toRadians(s.fovShortDeg / 2)));
        return tvW / 1920 * pxPerM;
    }

    enum Mode { OLD, DECODE, ZOOM }

    static final class Stat {
        int tries, hits, frameSum, zoomed;
        long msSum;
        int frames;

        @Override
        public String toString() {
            return String.format(Locale.ROOT, "%2d/%2d 扫到，平均第 %.1f 帧，平均解码 %.0fms%s", hits, tries,
                    hits == 0 ? 0 : frameSum / (double) hits, frames == 0 ? 0 : msSum / (double) frames,
                    zoomed > 0 ? "，拉近 " + zoomed + " 次" : "");
        }
    }

    /** tries 次扫码，每次 s.frames 帧。 */
    Stat run(Setup s, double meters, Mode mode, int tries) {
        Random r = new Random(s.seed * 1000 + Math.round(meters * 10));
        double ppt = pxPerTv(s, meters);
        Stat st = new Stat();
        for (int t = 0; t < tries; t++) {
            Hold h = Hold.random(r);
            QrFrameDecoder dec = new QrFrameDecoder(mode != Mode.OLD);
            ScanZoom zoom = new ScanZoom(10f);
            float[] vis = {0, 0, 1, 1};
            double offX = h.ox, offY = h.oy;
            long now = 0;
            st.tries++;
            boolean zoomedThisTry = false;
            for (int f = 0; f < s.frames; f++, now += s.frameMs) {
                byte[] y = frame(s, h, ppt, zoom.zoom(), offX, offY, r);
                QrFrameDecoder.Outcome o = dec.decode(y, W, W, H);
                st.msSum += o.ms;
                st.frames++;
                if (o.text != null) {
                    if (!o.text.endsWith(expectSuffix)) throw new IllegalStateException("解错了: " + o.text);
                    st.hits++;
                    st.frameSum += f + 1;
                    break;
                }
                if (mode == Mode.ZOOM) {
                    float oldZ = zoom.zoom(), oldCx = zoom.centerX(), oldCy = zoom.centerY();
                    if (zoom.onFrame(o, W, H, vis, now)) {
                        // 整幅坐标里码中心不变：新偏移 = (码中心 - 新裁切中心) × 新倍数
                        double codeNx = oldCx + offX / W / oldZ, codeNy = oldCy + offY / H / oldZ;
                        offX = (codeNx - zoom.centerX()) * W * zoom.zoom();
                        offY = (codeNy - zoom.centerY()) * H * zoom.zoom();
                        vis = zoom.crop();
                        zoomedThisTry = true;
                        now += ScanZoom.ANIM_MS + ScanZoom.SETTLE_MS; // 过渡中的帧（裁切还在变）跳过，直接看过渡完的帧
                    }
                }
            }
            if (zoomedThisTry) st.zoomed++;
        }
        return st;
    }

    public static void main(String[] a) {
        ScanRangeSim sim = new ScanRangeSim();
        int tries = a.length > 0 ? Integer.parseInt(a[0]) : 20;
        double[] inches = {55, 65};
        for (double in : inches) {
            Setup s = new Setup();
            s.inches = in;
            for (double m : new double[] {2.5, 3, 3.5, 4, 5, 6}) {
                double mod = pxPerTv(s, m) * MOD;
                for (Mode mode : Mode.values()) {
                    System.out.printf(Locale.ROOT, "%.0f 寸 %.1f 米 每格 %.2f 像素 %-6s %s%n", in, m, mod, mode,
                            sim.run(s, m, mode, tries));
                }
            }
        }
    }
}
