package com.local.mirror.receiver;

import static org.junit.Assert.*;

import org.junit.Test;

/** DESIGN-qr-pairing §4.2 的尺寸计算（§12.5：JVM 可测的布局计算）。 */
public class QrPairLayoutTest {
    @Test
    public void version4() {
        // 版本 4：33 模块 + 8 静区 = 41
        assertEquals(41, QrPairLayout.withQuiet(33));
        assertEquals(14, QrPairLayout.idleModule(33));
        assertEquals(574, QrPairLayout.cardSide(33, 14));
        assertEquals(12, QrPairLayout.castModule(33));
        assertEquals(492, QrPairLayout.cardSide(33, 12));
        assertEquals("左栏约 1058 px", 1058, QrPairLayout.idleLeftColumn(574));
    }

    @Test
    public void clampedToIntegerModuleRange() {
        // 版本 1（21 模块）：574 / 29 = 19 → 钳到 16；投屏中 492 / 29 = 16 → 14
        assertEquals(16, QrPairLayout.idleModule(21));
        assertEquals(14, QrPairLayout.castModule(21));
        // 版本 10（57 模块）：574 / 65 = 8 → 钳到 10（卡 650，比 574 大，但模块不小于 10 px）
        assertEquals(10, QrPairLayout.idleModule(57));
        assertEquals(650, QrPairLayout.cardSide(57, 10));
        assertEquals(10, QrPairLayout.castModule(57));
        for (int v = 1; v <= QrPairPolicy.MAX_QR_VERSION; v++) {
            int n = 4 * v + 17;
            int m = QrPairLayout.idleModule(n);
            assertTrue(m >= TvTokens.Space.QR_MODULE_MIN && m <= TvTokens.Space.QR_MODULE_MAX);
            assertTrue("卡放得进舞台高（安全区内）", QrPairLayout.cardSide(n, m) <= TvTokens.STAGE_H - 2 * TvTokens.Space.SAFE_Y);
        }
    }
}
