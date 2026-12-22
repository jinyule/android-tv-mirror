package com.jinyule.mirror.receiver;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.View;

/**
 * 白底圆角卡上的二维码（DESIGN-qr-pairing §4.2）：卡（白色圆角底）本身就是四边 4 模块的静区；矩阵先画成一张
 * {@code n × n} 的黑白 Bitmap，再关掉过滤按整数倍放大画进静区以内（圆角只落在静区上，不用裁剪）。只用 API 1 就有的东西
 * （{@code GradientDrawable} 圆角、{@code Paint.setFilterBitmap(false)}），不用 setClipToOutline、矢量图。
 * 卡边长 = 模块边长 × (n + 8)，由 {@link QrPairLayout} 算，View 自己按这个尺寸量。
 */
final class QrMatrixView extends View {
    private final Paint paint = new Paint();
    private final Rect dst = new Rect();
    private QrMatrix matrix;
    private Bitmap bitmap;
    private boolean cast;

    QrMatrixView(Context c) {
        super(c);
        paint.setFilterBitmap(false);
        paint.setAntiAlias(false);
        paint.setDither(false);
        setBackground(TvViews.round(TvTokens.Colors.QR_BG, TvTokens.Space.QR_CARD_RADIUS, 0, 0));
        setFocusable(false);
    }

    /** 换矩阵（null = 清掉）。cast = 投屏中卡片的尺寸（T53）。 */
    void setMatrix(QrMatrix m, boolean cast) {
        if (m == matrix && cast == this.cast) return;
        this.cast = cast;
        if (m != matrix) {
            matrix = m;
            if (bitmap != null) bitmap.recycle();
            bitmap = m == null ? null : render(m);
        }
        requestLayout();
        invalidate();
    }

    /** 当前模块边长（没有矩阵时按版本 4 算）。 */
    int moduleSize() {
        int n = matrix == null ? 33 : matrix.size;
        return cast ? QrPairLayout.castModule(n) : QrPairLayout.idleModule(n);
    }

    int side() {
        int n = matrix == null ? 33 : matrix.size;
        return QrPairLayout.cardSide(n, moduleSize());
    }

    /** n × n 的黑白位图（不含静区，静区由白色卡底提供）。 */
    static Bitmap render(QrMatrix m) {
        int n = m.size;
        int[] px = new int[n * n];
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) px[y * n + x] = m.isDark(x, y) ? TvTokens.Colors.QR_INK : TvTokens.Colors.QR_BG;
        }
        return Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888);
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int s = side();
        setMeasuredDimension(s, s);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        Bitmap b = bitmap;
        if (b == null) return;
        int quiet = TvTokens.Space.QR_QUIET * moduleSize();
        int s = side();
        dst.set(quiet, quiet, s - quiet, s - quiet);
        canvas.drawBitmap(b, null, dst, paint);
    }

    /** 撤码时丢掉位图（它编码了配对密码）。 */
    void clear() {
        setMatrix(null, cast);
    }
}
