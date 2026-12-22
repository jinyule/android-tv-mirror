package com.jinyule.mirror.receiver;

/**
 * 跨块相位连续的线性插值变速（DAY2-review2 m1）：把 frames 帧变成约 outFrames 帧，输出点在输入上的位置按固定步长
 * frames / outFrames 前进，小数部分带到下一块（下一块第一个输出点可以落在上一块最后一帧和本块第一帧之间）。
 * 原来每块独立插值、首尾样本保留，块内步长比块边界大约 2%，连续追回几秒时每 10ms 一个斜率突变；现在块边界的步长和块内一样。
 *
 * <p>只在播放线程使用。不变速的块要调 {@link #passThrough}（记下最后一帧、相位归零），输出断开（新 track、整块跳过）时 {@link #reset}。
 */
final class PhaseResampler {
    private short[] prev = new short[2];
    private boolean havePrev;
    /** 下一个输出点相对下一块开头的位置（输入帧为单位），在 (-1, 步长 - 1] 里。 */
    private double carry;

    void reset() {
        havePrev = false;
        carry = 0;
    }

    /** 这一块原样输出：记下最后一个输入帧，下一块从它之后整齐开始。 */
    void passThrough(short[] in, int frames, int ch) {
        if (frames <= 0) return;
        remember(in, frames, ch);
        carry = 0;
    }

    /**
     * in[0, frames × ch) 变速成约 outFrames 帧写进 out（交错 short），返回实际输出的帧数（和 outFrames 最多差 1，
     * 长期平均正好是 frames / 步长）。out 至少要有 (outFrames + 2) × ch 个位置。
     */
    int process(short[] in, int frames, int outFrames, int ch, short[] out) {
        if (frames <= 0 || outFrames <= 0) return 0;
        double step = (double) frames / outFrames;
        double pos = havePrev ? carry : Math.max(0, carry);
        int n = 0;
        int cap = out.length / ch;
        while (pos <= frames - 1 + 1e-9 && n < cap) {
            int i0 = (int) Math.floor(pos);
            double f = pos - i0;
            for (int c = 0; c < ch; c++) {
                double a = i0 < 0 ? prev[c] : in[i0 * ch + c];
                double b = i0 + 1 < frames ? in[(i0 + 1) * ch + c] : a;
                out[n * ch + c] = (short) Math.round(a + (b - a) * f);
            }
            n++;
            pos += step;
        }
        carry = pos - frames;
        remember(in, frames, ch);
        return n;
    }

    private void remember(short[] in, int frames, int ch) {
        if (prev.length != ch) prev = new short[ch];
        System.arraycopy(in, (frames - 1) * ch, prev, 0, ch);
        havePrev = true;
    }
}
