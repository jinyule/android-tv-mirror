package com.local.mirror.receiver;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

import io.nayuki.qrcodegen.QrCode;

import static com.local.mirror.receiver.TvTokens.Colors;
import static com.local.mirror.receiver.TvTokens.Space;

/**
 * 等待页的发现二维码（扫码添加电视）：浅色圆角底 + 深色模块，四周留 {@link Space#QR_QUIET_MODULES} 个模块的空白。
 * 模块按整数像素画（不缩放、不插值），码本身边长不小于 {@link Space#QR_MIN}、模块不小于
 * {@link Space#QR_MIN_MODULE_PX}，坐在约 3 米外的沙发上也能扫到。
 * 只用 API 1 就有的绘图方法，4.4 和 5.0+ 画法相同。
 */
final class DiscoveryQrView extends View {
    private final Paint dark = new Paint();
    private final Paint light = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF tile = new RectF();
    private String content;
    private boolean[][] modules;
    private int moduleSize;

    DiscoveryQrView(Context c) {
        super(c);
        dark.setColor(Colors.QR_DARK);
        dark.setStyle(Paint.Style.FILL);
        light.setColor(Colors.QR_LIGHT);
        light.setStyle(Paint.Style.FILL);
    }

    /** 换内容；和上次相同时什么都不做。null 清空（调用方负责隐藏）。 */
    void setContent(String text) {
        if (text == null ? content == null : text.equals(content)) return;
        content = text;
        modules = text == null ? null : matrix(text);
        moduleSize = modules == null ? 0 : moduleSize(modules.length);
        requestLayout();
        invalidate();
    }

    String content() {
        return content;
    }

    /** 码的模块数（边长）；没有码时 0。 */
    int modulesPerSide() {
        return modules == null ? 0 : modules.length;
    }

    /** 低纠错（同样内容版本最小、模块最大），能放下更高纠错时 Nayuki 会自动提高。 */
    static boolean[][] matrix(String text) {
        QrCode qr = QrCode.encodeText(text, QrCode.Ecc.LOW);
        boolean[][] m = new boolean[qr.size][qr.size];
        for (int y = 0; y < qr.size; y++) {
            for (int x = 0; x < qr.size; x++) m[y][x] = qr.getModule(x, y);
        }
        return m;
    }

    /** 每个模块的像素数：让码边长不小于 QR_MIN 的最小整数，且不小于 {@link Space#QR_MIN_MODULE_PX}。 */
    static int moduleSize(int modulesPerSide) {
        int fit = (Space.QR_MIN + modulesPerSide - 1) / Math.max(1, modulesPerSide);
        return Math.max(Space.QR_MIN_MODULE_PX, fit);
    }

    /** 整块（含空白边）的边长。 */
    static int tileSize(int modulesPerSide) {
        return (modulesPerSide + 2 * Space.QR_QUIET_MODULES) * moduleSize(modulesPerSide);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int s = modules == null ? 0 : tileSize(modules.length);
        setMeasuredDimension(s, s);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (modules == null) return;
        int n = modules.length;
        int m = moduleSize;
        tile.set(0, 0, getWidth(), getHeight());
        canvas.drawRoundRect(tile, Space.QR_RADIUS, Space.QR_RADIUS, light);
        int origin = Space.QR_QUIET_MODULES * m;
        for (int y = 0; y < n; y++) {
            int top = origin + y * m;
            int x = 0;
            while (x < n) {
                if (!modules[y][x]) {
                    x++;
                    continue;
                }
                int start = x;
                while (x < n && modules[y][x]) x++;
                canvas.drawRect(origin + start * m, top, origin + x * m, top + m, dark);
            }
        }
    }
}
