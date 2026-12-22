package com.jinyule.mirror.receiver;

import io.nayuki.qrcodegen.DataTooLongException;
import io.nayuki.qrcodegen.QrCode;

/**
 * 编码好的二维码模块矩阵（不含静区），只读。DESIGN-qr-pairing §9：编码器是原样照搬的 Nayuki v1.8.0，
 * 只在这里调用一处。纠错从 LOW 起（第 30 轮，远处好扫）：先取能放下的最小版本（模块最大），再由库在不加版本的前提下
 * 自动升档——镜投现在的 42 字节内容是 3-M（29 模块），老手机的 47 字节是 3-L（原来按 MEDIUM 起是 4-M、33 模块）。
 * 屏幕上的码不会污损，远处扫不到是每个模块占的像素不够，版本小一档比纠错高一档有用。
 *
 * <p>矩阵编码了配对密码：不进日志（{@link #toString} 只有尺寸），撤码时调用方丢掉引用。
 */
final class QrMatrix {
    /** 边长（模块数）= 版本 × 4 + 17。 */
    final int size;
    final int version;
    /** 实际纠错等级（库自动升档后的）。 */
    final QrCode.Ecc ecc;
    private final boolean[] dark;

    private QrMatrix(int size, int version, QrCode.Ecc ecc, boolean[] dark) {
        this.size = size;
        this.version = version;
        this.ecc = ecc;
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
            qr = QrCode.encodeText(text, QrCode.Ecc.LOW);
        } catch (DataTooLongException e) {
            return null;
        }
        if (qr.version > maxVersion) return null;
        int n = qr.size;
        boolean[] d = new boolean[n * n];
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) d[y * n + x] = qr.getModule(x, y);
        }
        return new QrMatrix(n, qr.version, qr.errorCorrectionLevel, d);
    }

    @Override
    public String toString() {
        return "QrMatrix{" + size + "×" + size + ", v" + version + "-" + ecc.name().charAt(0) + "}";
    }
}
