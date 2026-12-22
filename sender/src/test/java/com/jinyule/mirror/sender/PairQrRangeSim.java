package com.jinyule.mirror.sender;

import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.google.zxing.qrcode.encoder.ByteMatrix;

import java.util.Locale;

/**
 * DAY2-pairqr-far：电视上「重新配对」的二维码（T52）在远处好不好扫，离线比较改前改后。
 * 配对时扫码的是手机系统设置里的扫码器，镜投改不了它，所以解码器用 {@link ScanRangeSim.Mode#OLD}
 * （普通 ZXing：只 Hybrid、不 TRY_HARDER、不拉近、不放大再解），模拟系统扫码器；电视画面、距离、模糊、曝光、
 * 噪声、透视都沿用 {@link ScanRangeSim}。
 * <p>T52 的码卡：白底黑码、右 96、垂直居中，四边静区 4 格（在卡内）；卡外是不透明的 PAGE_BG（第 31 轮起；原来 92% 暗场）。
 * 亮度按线性 0～255：白 250、黑 14（电视黑位抬起来一点，和页面底一样）。
 * <p>T53（第 33 轮，别的手机在投屏时的右侧卡片）：码在 86% 面板里，面板右 96、内边距 24，卡外按暗底 14 算
 * （真实情况卡外是投屏画面，只会更难）。
 * <p><b>每格像素、卡的位置是照电视端 {@code TvTokens.Space.QR_CARD / QR_CAST_CARD}、{@code QrPairLayout} 手工抄过来的</b>：
 * sender 模块看不到 receiver 的代码，电视端改尺寸时这里要跟着改（检视 m3）。
 */
final class PairQrRangeSim {
    /** 改前：服务名随机 10 位，47 字节。 */
    static final String OLD_QR = "WIFI:T:ADB;S:studio-k3j9x2m7qa;P:Xy7Qp2Lm9Rt4;;";
    /** 改后：服务名随机 5 位，42 字节。 */
    static final String NEW_QR = "WIFI:T:ADB;S:studio-k3j9x;P:Xy7Qp2Lm9Rt4;;";

    /** 一种码：内容、纠错、每格像素。 */
    static final class Variant {
        final String label;
        final String text;
        final ErrorCorrectionLevel ecl;
        final int mod;

        /** 码卡右边离屏幕右边：T52 是 96，T53 是 96 + 面板内边距 24。 */
        final int right;

        Variant(String label, String text, ErrorCorrectionLevel ecl, int mod) {
            this(label, text, ecl, mod, 96);
        }

        Variant(String label, String text, ErrorCorrectionLevel ecl, int mod, int right) {
            this.label = label;
            this.text = text;
            this.ecl = ecl;
            this.mod = mod;
            this.right = right;
        }

        ScanRangeSim sim() {
            ByteMatrix m = ScanRangeSim.encode(text, ecl);
            int side = (m.getWidth() + 2 * ScanRangeSim.QUIET) * mod;
            return new ScanRangeSim(m, 1920 - right - side, (1080 - side) / 2, mod, 14, 250, 14, text);
        }
    }

    static final Variant[] VARIANTS = {
            new Variant("改前 4-M 14px 卡574", OLD_QR, ErrorCorrectionLevel.M, 14),
            new Variant("只缩内容+纠错L起 3-M 15px 卡555", NEW_QR, ErrorCorrectionLevel.M, 15),
            new Variant("老手机+新电视 3-L 23px 卡851", OLD_QR, ErrorCorrectionLevel.L, 23),
            new Variant("改后 3-M 23px 卡851", NEW_QR, ErrorCorrectionLevel.M, 23),
    };

    /**
     * 第 33 轮：投屏中叠码。要配对的就是正在投屏的这台手机 → T52 整页大码（同上「改后」）；别的手机在投 → T53 卡片，
     * 放大前 13 px（码 481）、放大后 17 px（码 629）。
     */
    static final Variant[] CAST_VARIANTS = {
            new Variant("投屏中·别的手机 T53 改前 3-M 13px 码481", NEW_QR, ErrorCorrectionLevel.M, 13, 96 + 24),
            new Variant("投屏中·别的手机 T53 改后 3-M 17px 码629", NEW_QR, ErrorCorrectionLevel.M, 17, 96 + 24),
            new Variant("投屏中·同一台手机 T52 整页 3-M 23px 卡851", NEW_QR, ErrorCorrectionLevel.M, 23),
    };

    private PairQrRangeSim() {
    }

    /**
     * 参数：每格几次扫码（默认 20）、超采样（默认 3）、每次几帧（默认 15）、哪几种（逗号分隔下标，默认全部）、
     * 第 5 个参数写 cast 时跑 {@link #CAST_VARIANTS}。
     */
    public static void main(String[] a) {
        int tries = a.length > 0 ? Integer.parseInt(a[0]) : 20;
        ScanRangeSim.Setup s = new ScanRangeSim.Setup();
        if (a.length > 1) s.ss = Integer.parseInt(a[1]);
        if (a.length > 2) s.frames = Integer.parseInt(a[2]);
        String pick = a.length > 3 && !a[3].isEmpty() ? a[3] : null;
        Variant[] vs = a.length > 4 && a[4].equals("cast") ? CAST_VARIANTS : VARIANTS;
        for (int i = 0; i < vs.length; i++) {
            if (pick != null && !("," + pick + ",").contains("," + i + ",")) continue;
            Variant v = vs[i];
            ScanRangeSim sim = v.sim();
            for (double m : new double[] {2, 3, 4, 5, 6}) {
                double px = ScanRangeSim.pxPerTv(s, m) * v.mod;
                System.out.printf(Locale.ROOT, "%s | 55 寸 %.0f 米 | 每格 %.2f 分析像素 | %s%n", v.label, m, px,
                        sim.run(s, m, ScanRangeSim.Mode.OLD, tries));
                System.out.flush();
            }
        }
    }
}
