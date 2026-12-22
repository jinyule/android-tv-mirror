package com.jinyule.mirror.sender;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Random;

public class BlackBarDetectorTest {
    /** 合成一帧：w×h 的亮度图，返回 {colMax, colMin, rowMax, rowMin}。 */
    private static int[][] profiles(int[][] img) {
        int h = img.length, w = img[0].length;
        int[] colMax = new int[w], colMin = new int[w], rowMax = new int[h], rowMin = new int[h];
        java.util.Arrays.fill(colMin, 255);
        java.util.Arrays.fill(rowMin, 255);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int v = img[y][x];
                colMax[x] = Math.max(colMax[x], v);
                colMin[x] = Math.min(colMin[x], v);
                rowMax[y] = Math.max(rowMax[y], v);
                rowMin[y] = Math.min(rowMin[y], v);
            }
        }
        return new int[][] {colMax, colMin, rowMax, rowMin};
    }

    private static float[] analyze(int[][] img) {
        int[][] p = profiles(img);
        return BlackBarDetector.analyze(p[0], p[1], p[0].length, p[2], p[3], p[2].length);
    }

    /** 黑底上画一块内容（亮度带噪声），坐标是 [x0,x1) × [y0,y1)，y 向上。 */
    private static int[][] frame(int w, int h, int x0, int y0, int x1, int y1, int base, long seed) {
        Random r = new Random(seed);
        int[][] img = new int[h][w];
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) img[y][x] = Math.max(0, Math.min(255, base + r.nextInt(80) - 40));
        }
        return img;
    }

    @Test
    public void landscape16by9OnWideScreenCropsSideBars() {
        // 280 宽的屏（20:9 缩小 10 倍），中间 224 宽是 16:9 视频
        float[] c = analyze(frame(280, 126, 28, 0, 252, 126, 120, 1));
        assertArrayEquals(new float[] {0.1f, 0f, 0.9f, 1f}, c, 0.001f);
    }

    @Test
    public void portraitAppWithStatusBarStripStillCropsToVideo() {
        // 竖屏 126×280：顶上 8 行状态栏（非黑），然后黑，中间 71 行视频，下面黑，最底 3 行导航条
        int[][] img = frame(126, 280, 0, 104, 126, 175, 120, 2);
        for (int y = 272; y < 280; y++) for (int x = 10; x < 30; x++) img[y][x] = 230; // 状态栏图标
        for (int y = 0; y < 3; y++) for (int x = 40; x < 86; x++) img[y][x] = 200;   // 导航条
        float[] c = analyze(img);
        assertArrayEquals(new float[] {0f, 104f / 280, 1f, 175f / 280}, c, 0.001f);
    }

    @Test
    public void darkSceneIsNotCropped() {
        // 夜景：整幅亮度 0~30 的噪声，中间一个亮月亮；边上的列不是均匀纯黑，不裁
        Random r = new Random(3);
        int[][] img = new int[126][280];
        for (int y = 0; y < 126; y++) for (int x = 0; x < 280; x++) img[y][x] = r.nextInt(31);
        for (int y = 60; y < 70; y++) for (int x = 140; x < 150; x++) img[y][x] = 220;
        assertArrayEquals(BlackBarDetector.FULL, analyze(img), 0.001f);
        // 整幅都很暗（没有亮处）：不下结论
        for (int y = 60; y < 70; y++) for (int x = 140; x < 150; x++) img[y][x] = 30;
        assertNull(analyze(img));
    }

    @Test
    public void allBlackFrameGivesNoDecision() {
        assertNull(analyze(new int[100][200]));
    }

    @Test
    public void narrowOrOneSidedBarsFollowProportionRule() {
        // 两侧各 1 像素（<3%）：不裁
        float[] c = analyze(frame(200, 100, 1, 0, 199, 100, 120, 4));
        assertArrayEquals(BlackBarDetector.FULL, c, 0.001f);
        // 只有左侧 6%：不裁
        c = analyze(frame(200, 100, 12, 0, 200, 100, 120, 5));
        assertArrayEquals(BlackBarDetector.FULL, c, 0.001f);
        // 只有左侧 20%：裁
        c = analyze(frame(200, 100, 40, 0, 200, 100, 120, 6));
        assertArrayEquals(new float[] {0.2f, 0f, 1f, 1f}, c, 0.001f);
    }

    @Test
    public void blackUiBackgroundWithContentAtEdgesIsNotCropped() {
        // 黑底界面，但左右边上都有文字/图标：内容从边上开始，不裁
        int[][] img = frame(200, 100, 0, 0, 0, 0, 0, 7);
        for (int y = 40; y < 60; y++) {
            img[y][2] = 200;
            img[y][197] = 200;
        }
        for (int y = 2; y < 6; y++) img[y][100] = 200;
        for (int y = 94; y < 98; y++) img[y][100] = 200;
        assertArrayEquals(BlackBarDetector.FULL, analyze(img), 0.001f);
    }

    @Test
    public void hysteresisShrinksAfterStableAndExpandsImmediately() {
        BlackBarDetector d = new BlackBarDetector();
        float[] bars = {0.1f, 0f, 0.9f, 1f};
        long s = 1_000_000_000L;
        assertFalse(d.update(bars, 10 * s));
        assertFalse(d.update(bars, 10 * s + 400_000_000L));
        assertTrue(d.update(bars, 11 * s + 100_000_000L)); // 稳定 >1s
        assertArrayEquals(bars, d.current(), 0f);
        // 黑边里出现内容（比如左边出现控件）：立即放大
        assertTrue(d.update(new float[] {0f, 0f, 0.9f, 1f}, 12 * s));
        assertEquals(0f, d.current()[0], 0f);
        // 马上又变回黑边：冷却加倍到 6s，期间不收紧
        assertFalse(d.update(bars, 13 * s));
        assertFalse(d.update(bars, 15 * s));
        assertFalse(d.update(bars, 17 * s));
        assertTrue(d.update(bars, 18 * s + 100_000_000L));
        // 无法判断的帧（全黑、暗场景）不改变
        assertFalse(d.update(null, 30 * s));
        assertArrayEquals(bars, d.current(), 0f);
    }
}
