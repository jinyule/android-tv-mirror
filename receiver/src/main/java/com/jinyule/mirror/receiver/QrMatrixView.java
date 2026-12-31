package com.jinyule.mirror.receiver;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.View;

/** 配对码专用。n × n 位图禁用过滤，整数倍放大到白卡的四模块静区内，圆角不碰矩阵。 */
final class QrMatrixView extends QrTile {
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

    /** 没有矩阵时按版本 4 占位。 */
    @Override int modulesPerSide() { return matrix == null ? 33 : matrix.size; }

    @Override int moduleSize() {
        int n = modulesPerSide();
        return cast ? QrPairLayout.castModule(n) : QrPairLayout.idleModule(n);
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

    @Override void drawTile(Canvas canvas, int module, int quiet, int s) {
        Bitmap b = bitmap;
        if (b == null) return;
        dst.set(quiet, quiet, s - quiet, s - quiet);
        canvas.drawBitmap(b, null, dst, paint);
    }

    /** 撤码时丢掉位图（它编码了配对密码）。 */
    void clear() { setMatrix(null, cast); }
}

/** 只共享整数像素几何。发现码和配对码各自持有、清除内容，底色和绘制方式独立。 */
abstract class QrTile extends View {
    QrTile(Context c) { super(c); }

    abstract int modulesPerSide();
    abstract int moduleSize();
    abstract void drawTile(Canvas canvas, int module, int quiet, int side);

    final int side() { return QrPairLayout.cardSide(modulesPerSide(), moduleSize()); }

    @Override protected final void onMeasure(int wSpec, int hSpec) {
        int size = side();
        setMeasuredDimension(size, size);
    }

    @Override protected final void onDraw(Canvas canvas) {
        int module = moduleSize();
        if (module > 0) drawTile(canvas, module, TvTokens.Space.QR_QUIET * module,
                QrPairLayout.cardSide(modulesPerSide(), module));
    }
}
