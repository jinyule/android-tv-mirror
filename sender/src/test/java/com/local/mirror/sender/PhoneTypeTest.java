package com.local.mirror.sender;

import static org.junit.Assert.*;

import org.junit.Test;

/** dev-verify-4 G1：行高 = 字号 × 倍数（CSS line-height），每行高度固定。 */
public class PhoneTypeTest {
    @Test
    public void lineHeightIsFontSizeTimesMultiplier() {
        // 引导段 14 sp × 1.7，在 3.5 倍密度（iQOO 12，560 dpi）上：14 × 3.5 = 49 px，行高 83.3 → 83 px = 23.7 dp
        assertEquals(83, PhoneType.lineHeightPx(49f, 1.7f));
        // 结果卡正文 13 sp × 1.6 → 45.5 px × 1.6 = 72.8 → 73 px（20.8 dp）
        assertEquals(73, PhoneType.lineHeightPx(45.5f, 1.6f));
        // 没设行高的样式不改
        assertEquals(0, PhoneType.lineHeightPx(49f, 0f));
    }

    @Test
    public void fitLineKeepsBaselineRatioAndExactHeight() {
        // 字体自带 ascent -40、descent 10（高 50），要 80：按比例放大，上下各分一部分
        int[] fit = PhoneType.fitLine(-40, 10, 80);
        assertEquals(80, fit[1] - fit[0]);
        assertEquals(16, fit[1]);
        assertEquals(-64, fit[0]);
        // 字体自带行高比目标还大时（中文回退字体）也压到正好目标高度
        fit = PhoneType.fitLine(-58, 15, 60);
        assertEquals(60, fit[1] - fit[0]);
        // 非法输入原样返回
        assertArrayEquals(new int[] {0, 0}, PhoneType.fitLine(0, 0, 60));
    }

    @Test
    public void vdStylesFollowPrototype() {
        assertEquals(14f, PhoneType.VD_LEAD.sp, 0);
        assertEquals(1.7f, PhoneType.VD_LEAD.lineMult, 0);
        assertEquals(1.65f, PhoneType.VD_STEP_BODY.lineMult, 0);
        assertEquals(1.45f, PhoneType.VD_STEP_TITLE.lineMult, 0);
        assertEquals(1.6f, PhoneType.NOTICE_BODY.lineMult, 0);
        // §2.3.1：银幕卡副文行高 1.5（WP-V-verify 修改轮第 4 条补上）
        assertEquals(1.5f, PhoneType.SCREEN_SUB.lineMult, 0);
        // G2：预览计时数字 13 sp
        assertEquals(13f, PhoneType.VD_TIMER_NUM.sp, 0);
        assertSame(PhoneType.NUM, PhoneType.VD_TIMER_NUM.face);
    }
}
