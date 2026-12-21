package com.local.mirror.receiver;

import static org.junit.Assert.*;

import org.junit.Test;

/** DESIGN-qr-pairing §4.2 的尺寸计算（§12.5：JVM 可测的布局计算）。 */
public class QrPairLayoutTest {
    /** 第 30 轮：镜投的 42 字节内容是版本 3（29 模块），码占页面主体。 */
    @Test
    public void version3() {
        assertEquals(37, QrPairLayout.withQuiet(29));
        assertEquals(23, QrPairLayout.idleModule(29));
        assertEquals(851, QrPairLayout.cardSide(29, 23));
        assertEquals(13, QrPairLayout.castModule(29));
        assertEquals(481, QrPairLayout.cardSide(29, 13));
        assertEquals("左栏 780 px", 780, QrPairLayout.idleLeftColumn(852));
    }

    @Test
    public void version4() {
        // 版本 4（老手机、testsender 长内容）：33 模块 + 8 静区 = 41；T52 改前 14 px / 574，第 30 轮 20 px / 820
        assertEquals(41, QrPairLayout.withQuiet(33));
        assertEquals(20, QrPairLayout.idleModule(33));
        assertEquals(820, QrPairLayout.cardSide(33, 20));
        assertEquals(12, QrPairLayout.castModule(33));
        assertEquals(492, QrPairLayout.cardSide(33, 12));
    }

    @Test
    public void clampedToIntegerModuleRange() {
        // 版本 1（21 模块）：852 / 29 = 29 → 钳到 24；投屏中 492 / 29 = 16 → 14
        assertEquals(24, QrPairLayout.idleModule(21));
        assertEquals(14, QrPairLayout.castModule(21));
        // 版本 10（57 模块）：852 / 65 = 13；投屏中 492 / 65 = 7 → 钳到 10（卡 650，比 492 大，但模块不小于 10 px）
        assertEquals(13, QrPairLayout.idleModule(57));
        assertEquals(845, QrPairLayout.cardSide(57, 13));
        assertEquals(10, QrPairLayout.castModule(57));
        assertEquals(650, QrPairLayout.cardSide(57, 10));
        for (int v = 1; v <= QrPairPolicy.MAX_QR_VERSION; v++) {
            int n = 4 * v + 17;
            int m = QrPairLayout.idleModule(n);
            assertTrue(m >= TvTokens.Space.QR_MODULE_MIN && m <= TvTokens.Space.QR_MODULE_MAX);
            assertTrue("卡放得进舞台高（安全区内）", QrPairLayout.cardSide(n, m) <= TvTokens.STAGE_H - 2 * TvTokens.Space.SAFE_Y);
        }
    }
}
