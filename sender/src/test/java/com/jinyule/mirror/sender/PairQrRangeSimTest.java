package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * DAY2-pairqr-far：电视上的配对二维码改前改后，用普通 ZXing（模拟系统扫码器：不拉近、不放大再解）在 55 寸 4 米外扫。
 * 完整对比表跑 {@link PairQrRangeSim#main}。
 */
public class PairQrRangeSimTest {
    private static ScanRangeSim.Setup fast() {
        ScanRangeSim.Setup s = new ScanRangeSim.Setup();
        s.ss = 2;
        s.frames = 3;
        return s;
    }

    @Test(timeout = 120000)
    public void biggerVersion3CodeScansAtFourMetersWithPlainDecoder() {
        ScanRangeSim.Setup s = fast();
        ScanRangeSim.Stat before = PairQrRangeSim.VARIANTS[0].sim().run(s, 4, ScanRangeSim.Mode.OLD, 10);
        ScanRangeSim.Stat after = PairQrRangeSim.VARIANTS[3].sim().run(s, 4, ScanRangeSim.Mode.OLD, 10);
        assertEquals("改后 " + after, 10, after.hits);
        assertTrue("改前 " + before, before.hits < after.hits);
    }

    /** 第 33 轮：别的手机在投屏时 T53 放大到 17 px，4 米外比放大前（13 px）好扫。 */
    @Test(timeout = 120000)
    public void biggerCastCardScansBetterAtFourMeters() {
        ScanRangeSim.Setup s = fast();
        ScanRangeSim.Stat before = PairQrRangeSim.CAST_VARIANTS[0].sim().run(s, 4, ScanRangeSim.Mode.OLD, 10);
        ScanRangeSim.Stat after = PairQrRangeSim.CAST_VARIANTS[1].sim().run(s, 4, ScanRangeSim.Mode.OLD, 10);
        assertTrue("改前 " + before + " 改后 " + after, before.hits < after.hits);
    }

    /**
     * 模型里抄的尺寸自洽（模块数、卡边长）。注意：这只比模型自己的常量，sender 看不到电视端的 TvTokens / QrPairLayout，
     * 电视端改尺寸时这里不会自动失败，要手工跟着改（检视 m3；电视端的尺寸由 receiver 的 QrPairLayoutTest 钉住）。
     */
    @Test
    public void variantsAreWhatTheTvDraws() {
        assertEquals(33, ScanRangeSim.encode(PairQrRangeSim.OLD_QR,
                com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M).getWidth());
        assertEquals(29, ScanRangeSim.encode(PairQrRangeSim.NEW_QR,
                com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M).getWidth());
        assertEquals(29, ScanRangeSim.encode(PairQrRangeSim.OLD_QR,
                com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.L).getWidth());
        assertEquals(574, PairQrRangeSim.VARIANTS[0].sim().tileSide());
        assertEquals(851, PairQrRangeSim.VARIANTS[3].sim().tileSide());
        assertEquals(481, PairQrRangeSim.CAST_VARIANTS[0].sim().tileSide());
        assertEquals(629, PairQrRangeSim.CAST_VARIANTS[1].sim().tileSide());
        assertEquals(851, PairQrRangeSim.CAST_VARIANTS[2].sim().tileSide());
    }
}
