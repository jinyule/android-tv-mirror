package com.local.mirror.receiver;

/**
 * 二维码卡的尺寸计算（DESIGN-qr-pairing §4.2，纯函数，JVM 可测）：
 * 模块边长 {@code m = clamp(floor(box / (n + 8)), min, max)} 整像素，卡边长 = {@code m × (n + 8)}（四边静区 4 模块包含在卡内）。
 */
final class QrPairLayout {
    private QrPairLayout() {}

    /** 含静区的模块数。 */
    static int withQuiet(int n) {
        return n + 2 * TvTokens.Space.QR_QUIET;
    }

    static int moduleSize(int n, int box, int min, int max) {
        int m = box / Math.max(1, withQuiet(n));
        return Math.max(min, Math.min(max, m));
    }

    /** T52（不在投屏）：卡最大 574，模块 10–16 px。 */
    static int idleModule(int n) {
        return moduleSize(n, TvTokens.Space.QR_CARD, TvTokens.Space.QR_MODULE_MIN, TvTokens.Space.QR_MODULE_MAX);
    }

    /** T53（投屏中）：卡最大 492，模块 10–14 px。 */
    static int castModule(int n) {
        return moduleSize(n, TvTokens.Space.QR_CAST_CARD, TvTokens.Space.QR_MODULE_MIN, TvTokens.Space.QR_CAST_MODULE_MAX);
    }

    static int cardSide(int n, int module) {
        return module * withQuiet(n);
    }

    /** T52 左栏宽：舞台宽 − 左右安全区 − 卡 − 卡和左栏之间的 96。 */
    static int idleLeftColumn(int cardSide) {
        return TvTokens.STAGE_W - 3 * TvTokens.Space.SAFE_X - cardSide;
    }
}
