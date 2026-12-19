package com.local.mirror.receiver;

import io.nayuki.qrcodegen.DataTooLongException;
import io.nayuki.qrcodegen.QrCode;

/**
 * 编码好的二维码模块矩阵（不含静区），只读。DESIGN-qr-pairing §9：编码器是原样照搬的 Nayuki v1.8.0，
 * 只在这里调用一处，纠错等级 MEDIUM（库会在不加版本的前提下自动升档）。
 *
 * <p>矩阵编码了配对密码：不进日志（{@link #toString} 只有尺寸），撤码时调用方丢掉引用。
 */
final class QrMatrix {
    /** 边长（模块数）= 版本 × 4 + 17。 */
    final int size;
    final int version;
    private final boolean[] dark;

    private QrMatrix(int size, int version, boolean[] dark) {
        this.size = size;
        this.version = version;
        this.dark = dark;
    }

    /** (x, y) 是不是深色模块；越界（包括静区）都是浅色。 */
    boolean isDark(int x, int y) {
        return x >= 0 && y >= 0 && x < size && y < size && dark[y * size + x];
    }

    /**
     * 编码 text（字节模式 / 字母数字模式由库自己选）。版本超过 maxVersion、内容放不下、text 为 null 返回 null，
     * 调用方回 refused bad。
     */
    static QrMatrix encode(String text, int maxVersion) {
        if (text == null) return null;
        QrCode qr;
        try {
            qr = QrCode.encodeText(text, QrCode.Ecc.MEDIUM);
        } catch (DataTooLongException e) {
            return null;
        }
        if (qr.version > maxVersion) return null;
        int n = qr.size;
        boolean[] d = new boolean[n * n];
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) d[y * n + x] = qr.getModule(x, y);
        }
        return new QrMatrix(n, qr.version, d);
    }

    @Override
    public String toString() {
        return "QrMatrix{" + size + "×" + size + ", v" + version + "}";
    }
}
