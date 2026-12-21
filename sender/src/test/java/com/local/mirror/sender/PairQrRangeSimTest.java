package com.local.mirror.sender;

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
    }
}
