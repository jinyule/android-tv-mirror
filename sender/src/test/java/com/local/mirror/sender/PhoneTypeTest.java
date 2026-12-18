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

    private static String join(String s) {
        StringBuilder b = new StringBuilder(s);
        java.util.List<Integer> points = PhoneType.gluePoints(s);
        for (int i = points.size() - 1; i >= 0; i--) b.insert((int) points.get(i), '|');
        return b.toString();
    }

    /** 段尾最后 3 个字（不算标点）连在一起，末行不会只剩一两个字（dev-verify-4 §5.3 P13 / P47 / P32）。 */
    @Test
    public void tailIsGlued() {
        assertEquals("请检查电视是否开着，然后再试|一|次。", join("请检查电视是否开着，然后再试一次。"));
        // 结尾空白不算；太短的段落不处理
        assertEquals("铺满，但画面变形|看|看 ", join("铺满，但画面变形看看 "));
        assertEquals("开始投屏", join("开始投屏"));
        // 多段各自处理
        assertEquals("第一段文字比较长的一|段|落。\n第二段文字也比较长的|一|段。",
                join("第一段文字比较长的一段落。\n第二段文字也比较长的一段。"));
        // 空格两边不粘（英文单词照常在空格处换行）
        assertEquals("电视发来 BYE reason=receiver_ex|i|t", join("电视发来 BYE reason=receiver_exit"));
    }

    /** 「」里的短内容不拆开（dev-verify-3 P4 一类）；太长的不处理。 */
    @Test
    public void shortQuotesAreGlued() {
        assertEquals("「哔|哩|哔|哩」的声音转不到电视，这次从手机|外|放", join("「哔哩哔哩」的声音转不到电视，这次从手机外放"));
        assertEquals("「一二三四五六七|八|九」", join("「一二三四五六七八九」"));
    }

    /** 标点两边不插（不打断全角标点挤压）。 */
    @Test
    public void punctuationIsNotJoined() {
        assertEquals("在 Shizuku 里点「通|过|无|线|调|试|启|动」→「配|对」。", join("在 Shizuku 里点「通过无线调试启动」→「配对」。"));
    }

    /** 文案里有零宽空格时只在它那里断（dev-verify-4 §5.3 P25）。 */
    @Test
    public void phraseBreakKeepsWordsTogether() {
        assertEquals("电|视|正|在|处|理\u200B另|一|台|手|机|的|请|求", join(Copy.P_SCREEN_BUSY_TITLE));
    }
}
