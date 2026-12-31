package com.jinyule.mirror.receiver;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;

import io.nayuki.qrcodegen.QrCode;
import io.nayuki.qrcodegen.QrSegment;

import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.List;

import static com.jinyule.mirror.receiver.TvTokens.Colors;
import static com.jinyule.mirror.receiver.TvTokens.Space;

/** 等待页发现码。浅色圆角底，深色模块按行合并为整数像素矩形。 */
final class DiscoveryQrView extends QrTile {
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

    String content() { return content; }

    /** 码的模块数（边长）；没有码时 0。 */
    @Override int modulesPerSide() { return modules == null ? 0 : modules.length; }

    /** 低纠错（同样内容版本最小、模块最大），能放下更高纠错时 Nayuki 会自动提高。 */
    static boolean[][] matrix(String text) {
        QrCode qr = QrCode.encodeSegments(segments(text), QrCode.Ecc.LOW);
        boolean[][] m = new boolean[qr.size][qr.size];
        for (int y = 0; y < qr.size; y++) {
            for (int x = 0; x < qr.size; x++) m[y][x] = qr.getModule(x, y);
        }
        return m;
    }

    /**
     * 分段：发现码 # 后面是紧凑格式（全是字母数字模式的字符）时，前缀用字节模式、# 后面用字母数字模式
     * （每字符 5.5 位，码小一个版本）；其他内容按 Nayuki 默认（整串一种模式）。
     */
    static List<QrSegment> segments(String text) {
        int hash = text.indexOf('#');
        if (hash >= 0 && hash + 1 < text.length()) {
            String rest = text.substring(hash + 1);
            if (QrSegment.isAlphanumeric(rest)) {
                return Arrays.asList(QrSegment.makeBytes(text.substring(0, hash + 1).getBytes(UTF8)),
                        QrSegment.makeAlphanumeric(rest));
            }
        }
        return QrSegment.makeSegments(text);
    }

    private static final Charset UTF8 = Charset.forName("UTF-8");

    static int moduleSize(int n) {
        return QrPairLayout.moduleSize(n, Space.QR_TILE_MAX, Space.QR_MIN_MODULE_PX, Space.QR_MODULE_PX);
    }

    static int tileSize(int n) { return QrPairLayout.cardSide(n, moduleSize(n)); }
    @Override int moduleSize() { return moduleSize; }

    @Override void drawTile(Canvas canvas, int m, int origin, int side) {
        int n = modules.length;
        tile.set(0, 0, getWidth(), getHeight());
        canvas.drawRoundRect(tile, Space.QR_RADIUS, Space.QR_RADIUS, light);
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
