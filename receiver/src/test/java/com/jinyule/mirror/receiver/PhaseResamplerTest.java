package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * DAY2-review2 m1：晚到追回时有声音的块每块删 10 个采样（约 2% 变速），连续几秒。原来每块独立插值、首尾样本保留，
 * 块内步长 479/469、块边界步长 1，每 10ms 一个相位折点；现在输出点按固定步长 480/470 跨块前进。
 */
public class PhaseResamplerTest {
    private static final int RATE = 48000;
    private static final int BLOCK = 480;
    private static final int OUT = 470;
    private static final int BLOCKS = 40;

    private static short[] sine(int n, double hz, double amp, int ch) {
        short[] s = new short[n * ch];
        for (int i = 0; i < n; i++) {
            short v = (short) Math.round(amp * Math.sin(2 * Math.PI * hz * i / RATE));
            for (int c = 0; c < ch; c++) s[i * ch + c] = v;
        }
        return s;
    }

    /** 整段输入在小数位置 pos 处的线性插值（理想的、步长处处相同的变速）。 */
    private static double at(short[] in, double pos, int ch, int c) {
        int i0 = (int) Math.floor(pos);
        double f = pos - i0;
        double a = in[i0 * ch + c];
        double b = (i0 + 1) * ch + c < in.length ? in[(i0 + 1) * ch + c] : a;
        return a + (b - a) * f;
    }

    /** 逐块送进去，拼成一段输出。 */
    private static short[] runBlocks(short[] in, int ch, int[] countsOut) {
        PhaseResampler r = new PhaseResampler();
        short[] all = new short[(BLOCKS * BLOCK + 10) * ch];
        short[] block = new short[BLOCK * ch];
        short[] out = new short[(OUT + 2) * ch];
        int total = 0;
        for (int b = 0; b < BLOCKS; b++) {
            System.arraycopy(in, b * BLOCK * ch, block, 0, BLOCK * ch);
            int n = r.process(block, BLOCK, OUT, ch, out);
            System.arraycopy(out, 0, all, total * ch, n * ch);
            total += n;
        }
        countsOut[0] = total;
        short[] res = new short[total * ch];
        System.arraycopy(all, 0, res, 0, total * ch);
        return res;
    }

    /** 6kHz 正弦（相位误差最显眼）：输出和步长处处相同的理想变速逐点一致，块边界也一样（修前块边界偏约 165）。 */
    @Test
    public void sineStaysPhaseContinuousAcrossBlocks() {
        int ch = 2;
        short[] in = sine(BLOCKS * BLOCK, 6000, 10000, ch);
        int[] count = new int[1];
        short[] out = runBlocks(in, ch, count);
        double step = (double) BLOCK / OUT;
        assertTrue("长期帧数按步长走：" + count[0], Math.abs(count[0] - BLOCKS * OUT) <= 1);
        double worst = 0;
        for (int j = 0; j < count[0]; j++) {
            double pos = j * step;
            if (pos > BLOCKS * BLOCK - 1) break;
            for (int c = 0; c < ch; c++) worst = Math.max(worst, Math.abs(out[j * ch + c] - at(in, pos, ch, c)));
        }
        assertTrue("和理想变速最多差 2（取整），实际 " + worst, worst <= 2);
        // 对照：修前的做法（每块独立插值、首尾样本保留）同一输入在块边界附近偏得多
        assertTrue("修前做法的误差应明显更大，实际 " + oldWorst(in, ch), oldWorst(in, ch) > 50);
    }

    /** 修前 AudioPipeline.resample 的做法：每块 frames → outFrames，步长 (frames-1)/(outFrames-1)，首尾样本保留。 */
    private static double oldWorst(short[] in, int ch) {
        double step = (double) (BLOCK - 1) / (OUT - 1);
        double ideal = (double) BLOCK / OUT;
        double worst = 0;
        for (int b = 0; b < BLOCKS; b++) {
            for (int j = 0; j < OUT; j++) {
                double pos = b * BLOCK + j * step;
                int i0 = (int) pos;
                int i1 = Math.min(i0 + 1, b * BLOCK + BLOCK - 1);
                double f = pos - i0;
                double v = Math.round(in[i0 * ch] * (1 - f) + in[i1 * ch] * f);
                double posIdeal = (b * OUT + j) * ideal;
                if (posIdeal > BLOCKS * BLOCK - 1) continue;
                worst = Math.max(worst, Math.abs(v - at(in, posIdeal, ch, 0)));
            }
        }
        return worst;
    }

    /** 块边界前后的输出间距和块内一样（斜坡：相邻输出差 ≈ 步长 × 斜率，取整后 15 或 16）。 */
    @Test
    public void rampSpacingAtBlockBoundaryMatchesInside() {
        int ch = 1;
        // 每帧 +15 的斜坡（4 块不溢出）：相邻输出差 = 步长 × 15，块内约 15.3
        short[] in = new short[4 * BLOCK];
        for (int i = 0; i < 4 * BLOCK; i++) in[i] = (short) (-15000 + i * 15);
        PhaseResampler r = new PhaseResampler();
        short[] block = new short[BLOCK];
        short[] out = new short[OUT + 2];
        int prevLast = Integer.MIN_VALUE;
        double expect = 15.0 * BLOCK / OUT;
        for (int b = 0; b < 4; b++) {
            System.arraycopy(in, b * BLOCK, block, 0, BLOCK);
            int m = r.process(block, BLOCK, OUT, ch, out);
            if (prevLast != Integer.MIN_VALUE) {
                double boundary = out[0] - prevLast;
                assertEquals("第 " + b + " 块边界的间距", expect, boundary, 1.0);
            }
            for (int j = 1; j < m; j++) assertEquals(expect, out[j] - out[j - 1], 1.0);
            prevLast = out[m - 1];
        }
    }

    /** 脉冲落在块边界上：不丢、不重复（能量和理想变速一样，最多出现在相邻两个输出点上）。 */
    @Test
    public void pulseAtBlockBoundaryIsNeitherLostNorDuplicated() {
        int ch = 1;
        for (int at : new int[] {BLOCK - 1, BLOCK, 3 * BLOCK - 1, 3 * BLOCK}) {
            short[] in = new short[BLOCKS * BLOCK];
            in[at] = 20000;
            int[] count = new int[1];
            short[] out = runBlocks(in, ch, count);
            int nonZero = 0;
            int first = -1;
            int last = -1;
            long sum = 0;
            for (int j = 0; j < count[0]; j++) {
                if (out[j] != 0) {
                    nonZero++;
                    if (first < 0) first = j;
                    last = j;
                    sum += out[j];
                }
            }
            assertTrue("脉冲在 " + at + "：非零点 " + nonZero, nonZero >= 1 && nonZero <= 2);
            assertTrue("相邻：" + first + "～" + last, last - first <= 1);
            // 线性插值下脉冲落在两个输出点之间时两点加起来 = 20000 × (2 - 步长)，正好落在点上时 = 20000
            assertTrue("能量 " + sum, sum >= 20000 * (2 - (double) BLOCK / OUT) - 2 && sum <= 20000 + 2);
        }
    }

    /** 不变速的块之后接着变速：从块开头整齐开始；变速之后原样输出：相位归零。 */
    @Test
    public void passThroughResetsPhase() {
        PhaseResampler r = new PhaseResampler();
        short[] block = new short[BLOCK];
        for (int i = 0; i < BLOCK; i++) block[i] = (short) i;
        short[] out = new short[OUT + 2];
        r.passThrough(block, BLOCK, 1);
        int m = r.process(block, BLOCK, OUT, 1, out);
        assertEquals("第一个输出点就是本块第一帧", 0, out[0]);
        assertTrue(Math.abs(m - OUT) <= 1);
        r.passThrough(block, BLOCK, 1);
        m = r.process(block, BLOCK, OUT, 1, out);
        assertEquals(0, out[0]);
    }
}
