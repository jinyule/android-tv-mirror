package com.jinyule.mirror.sender;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

/** 第 2 轮检视修改轮：界面几何 / 排版里能在 JVM 上验证的纯函数。 */
public class UiGeometryTest {
    /** 检视 M3：键盘弹起时，86% 上限不再重复扣输入法高度，只取父容器给的空间。 */
    @Test
    public void sheetCapIgnoresImeAlreadyDeductedByParent() {
        int screen = 2400; // 800 dp × 3
        int chrome = (28 + 34) * 3;
        int nav = 48 * 3;
        int top = 24 * 3;
        int ime = 330 * 3;
        // 父容器给的 room 已扣掉状态栏、拖把、34 dp 留底和输入法
        int roomWithIme = screen - top - 28 * 3 - (34 * 3 + ime);
        int max = Overlays.sheetContentMax(screen, roomWithIme, chrome, nav);
        assertEquals("键盘弹起时可用满父容器给的空间", roomWithIme, max);
        // 旧算法：0.86H − 28dp − (34dp + IME)，比 room 少约 14% 屏高
        int old = Math.round(screen * 0.86f) - 28 * 3 - (34 * 3 + ime);
        assertTrue(old < roomWithIme - 200);
        // 没有键盘：86% 屏高（扣拖把、留底、手势条）封顶
        int roomNoIme = screen - top - 28 * 3 - (34 * 3 + nav);
        assertEquals(Math.round(screen * 0.86f) - chrome - nav, Overlays.sheetContentMax(screen, roomNoIme, chrome, nav));
        assertEquals(0, Overlays.sheetContentMax(screen, -5, chrome, nav));
    }

    /** 检视 M2：遥控器夹在上下两行之间，垂直居中但不越界；最小卡高放得下整只遥控器。 */
    @Test
    public void remoteStaysBetweenRows() {
        float density = 2.625f; // 420 dpi：取整会变成 3（放大 14%）
        float remoteH = ScreenCardView.REMOTE_H_DP * density;
        assertEquals(273f, remoteH, 0.01f);
        int gap = Math.round(ScreenCardView.REMOTE_GAP_DP * density);
        // 卡片够高：居中
        assertEquals((600 - remoteH) / 2f, ScreenCardView.remoteTop(600, remoteH, 90, 520, gap), 0.01f);
        // 上行很高（大字号）：不压上行
        assertEquals(200f + gap, ScreenCardView.remoteTop(600, remoteH, 200, 560, gap), 0.01f);
        // 下行很高：抬上去，但不越过上行
        assertEquals(400f - gap - remoteH, ScreenCardView.remoteTop(600, remoteH, 60, 400, gap), 0.01f);
        int minH = ScreenCardView.remoteMinHeight(42, 50, 60, 42, remoteH, gap);
        assertTrue(minH >= 42 + 50 + gap + remoteH + gap + 60 + 42);
    }

    /** 检视 m10：混排数字段。 */
    @Test
    public void numberRanges() {
        assertRanges("已等 0:14 · 最多 2:00", new int[] {3, 7}, new int[] {13, 17});
        assertRanges("1920×1080 · 60 fps", new int[] {0, 9}, new int[] {12, 14});
        assertRanges("12.3 Mbps", new int[] {0, 4});
        assertRanges("已投 1:02:03", new int[] {3, 10});
        assertRanges("低延迟");
        assertRanges(null);
    }

    private static void assertRanges(String s, int[]... expected) {
        List<int[]> got = PhoneUi.numberRanges(s);
        assertEquals(expected.length, got.size());
        for (int i = 0; i < expected.length; i++) assertArrayEquals(expected[i], got.get(i));
    }

    /** 检视 m5：轻提示在主按钮上方至少 30 dp，dockPre 折行时让到它上方。 */
    @Test
    public void snackClearsWrappedDockPre() {
        int d = 3;
        int base = 26 * d + 56 * d;
        assertEquals(base + 30 * d, MainActivity.snackBottomMargin(26 * d, 56 * d, -1, 8 * d, 4 * d, 30 * d));
        assertEquals("一行 18 dp：和原来一样", base + 30 * d,
                MainActivity.snackBottomMargin(26 * d, 56 * d, 18 * d, 8 * d, 4 * d, 30 * d));
        assertEquals("折成两行", base + (8 + 40 + 4) * d,
                MainActivity.snackBottomMargin(26 * d, 56 * d, 40 * d, 8 * d, 4 * d, 30 * d));
    }

    /** 检视 m1：编码器重建时输入面和几何都没变就不重绑。 */
    @Test
    public void sourceBindingOnlyOnChange() {
        VideoPipeline.SourceBinding b = new VideoPipeline.SourceBinding();
        Object surface = new Object();
        assertTrue(b.changed(surface, 1920, 1080, 480));
        b.set(surface, 1920, 1080, 480);
        assertFalse(b.changed(surface, 1920, 1080, 480));
        assertTrue(b.changed(surface, 2400, 1080, 480));
        assertTrue(b.changed(new Object(), 1920, 1080, 480));
        assertTrue(b.changed(surface, 1920, 1080, 440));
    }

    /** 检视 m4：只有卡片自己画的东西变了才重绘。 */
    @Test
    public void screenCardRedrawOnlyOnDrawnChanges() {
        SessionUi.Screen a = new SessionUi.Screen();
        SessionUi.Screen b = new SessionUi.Screen();
        assertTrue(ScreenCardView.needsRedraw(null, a));
        assertFalse(ScreenCardView.needsRedraw(a, b));
        b.meta = "已等 0:15";
        assertFalse("文字由子 View 刷新", ScreenCardView.needsRedraw(a, b));
        b.glow = SessionUi.Glow.CAST;
        assertTrue(ScreenCardView.needsRedraw(a, b));
        SessionUi.Screen p1 = new SessionUi.Screen();
        p1.progress = SessionUi.Progress.DETERMINATE;
        p1.progressValue = 0.1f;
        SessionUi.Screen p2 = new SessionUi.Screen();
        p2.progress = SessionUi.Progress.DETERMINATE;
        p2.progressValue = 0.2f;
        assertTrue(ScreenCardView.needsRedraw(p1, p2));
        SessionUi.Screen r = new SessionUi.Screen();
        r.remote = SessionUi.Remote.BUSY;
        assertTrue(ScreenCardView.needsRedraw(a, r));
    }
}
