package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;

/** 整屏投判黑：取样节奏和「整块纯黑」（BEHAVIOR-SPEC 第 53 节）。 */
public class BlackSamplerTest {
    private static final long MS = 1_000_000L;

    /** 60 帧一直有新画面、自动裁黑边关着：每秒只读一次。 */
    @Test
    public void readsOncePerSecondNotPerFrame() {
        BlackSampler s = new BlackSampler();
        int reads = 0;
        for (long t = 0; t < 10_000; t += 16) {
            s.onNewFrame(t * MS);
            if (s.due(t * MS)) {
                reads++;
                s.onSample(true, t * MS);
            }
        }
        assertTrue("10 秒读了 " + reads + " 次", reads >= 9 && reads <= 10);
    }

    /** 真机日志靠它确认取样接通了：只有第一次是 true。 */
    @Test
    public void onlyTheFirstReadIsReported() {
        BlackSampler s = new BlackSampler();
        assertTrue(s.onSample(false, 0));
        assertFalse(s.onSample(true, 400 * MS));
    }

    /** 裁黑边每 400ms 顺带取样：一次都不用另外读；停住后只补读最后一张。 */
    @Test
    public void piggybacksOnCropAndReadsLastFrameOnce() {
        BlackSampler s = new BlackSampler();
        s.onNewFrame(0);
        s.onSample(false, 0);
        for (long t = 16; t < 5_000; t += 16) {
            s.onNewFrame(t * MS);
            assertFalse(s.due(t * MS));
            if (t % 400 == 0) s.onSample(false, t * MS);
        }
        // 最后来了一张黑的，没赶上顺带那次，然后画面停住
        s.onNewFrame(4_999 * MS);
        int reads = 0;
        for (long t = 5_000; t < 15_000; t += 16) {
            if (s.due(t * MS)) {
                reads++;
                s.onSample(true, t * MS);
            }
        }
        assertEquals("静止画面只补读一次", 1, reads);
        assertTrue("没有新画面，一直算黑着", s.blackForMs(15_000 * MS) >= 9_000);
    }

    @Test
    public void blackTimeRestartsAfterContent() {
        BlackSampler s = new BlackSampler();
        assertEquals(0, s.blackForMs(0));
        s.onSample(true, 1000 * MS);
        s.onSample(true, 3000 * MS);
        assertEquals(3000, s.blackForMs(4000 * MS));
        s.onSample(false, 5000 * MS);
        assertEquals(0, s.blackForMs(6000 * MS));
        s.onSample(true, 7000 * MS);
        assertEquals(1000, s.blackForMs(8000 * MS));
    }

    /** 编码器重建卡住：来了新画面却一直没取样，2 秒后不再说黑着；取到了从那时重新数。 */
    @Test
    public void doesNotTrustAnOldAnswerWhenNewFramesGoUnread() {
        BlackSampler s = new BlackSampler();
        s.onNewFrame(0);
        s.onSample(true, 0);
        assertEquals(10_000, s.blackForMs(10_000 * MS));
        s.onNewFrame(10_000 * MS);
        s.onNewFrame(11_500 * MS);
        assertEquals("正常等取样的时候不变", 12_000, s.blackForMs(12_000 * MS));
        assertEquals("从最早没看过的那张算", 0, s.blackForMs(12_001 * MS));
        s.onSample(true, 13_000 * MS);
        assertEquals(1_000, s.blackForMs(14_000 * MS));
    }

    private static int[] line(int n, int v) {
        int[] a = new int[n];
        Arrays.fill(a, v);
        return a;
    }

    @Test
    public void pureBlackIgnoresSystemBarsButNotDarkScenes() {
        int w = 1080, h = 2400;
        int[] col = line(w, 0), row = line(h, 0);
        assertTrue(BlackBarDetector.pureBlack(col, w, row, h));
        // 竖屏：状态栏、导航条照常投出来
        for (int i = 0; i < 100; i++) row[h - 1 - i] = 255;
        for (int i = 0; i < 60; i++) row[i] = 200;
        assertTrue(BlackBarDetector.pureBlack(col, w, row, h));
        // 暗场电影：大半是黑的，有一处稍亮
        row[h / 2] = 9;
        assertFalse(BlackBarDetector.pureBlack(col, w, row, h));
        row[h / 2] = 0;
        assertFalse("整片很暗但不是纯黑", BlackBarDetector.pureBlack(line(w, 6), w, line(h, 6), h));
        // 一行字幕
        for (int i = 400; i < 700; i++) col[i] = 230;
        assertFalse(BlackBarDetector.pureBlack(col, w, row, h));
    }
}
