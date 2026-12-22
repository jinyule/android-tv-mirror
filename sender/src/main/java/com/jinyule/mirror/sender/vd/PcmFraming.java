package com.jinyule.mirror.sender.vd;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * shell 进程 → App 进程的 PCM 管道帧格式（WP-V-design.md 第 3 节），纯逻辑：
 * {@code [int32 长度（大端）][int64 ptsUs（大端）][长度个字节的 PCM]}。
 * PCM 是 s16le、48k、立体声，一般每帧 10ms（1920 字节），与 AudioPipeline 相同。
 */
public final class PcmFraming {
    public static final int RATE = 48000;
    public static final int CHANNELS = 2;
    public static final int BLOCK_FRAMES = RATE / 100;
    public static final int BLOCK_BYTES = BLOCK_FRAMES * CHANNELS * 2;
    public static final int HEADER_BYTES = 12;
    /** 单帧上限（防止管道错位时按垃圾长度分配内存）。 */
    public static final int MAX_FRAME_BYTES = 64 * 1024;

    private PcmFraming() {
    }

    /** 写一帧（调用方保证单线程写）。 */
    public static void write(OutputStream out, byte[] pcm, int len, long ptsUs) throws IOException {
        if (len < 0 || len > MAX_FRAME_BYTES || len > pcm.length) throw new IOException("PCM 帧长度不合法: " + len);
        byte[] h = new byte[HEADER_BYTES];
        putInt(h, 0, len);
        putLong(h, 4, ptsUs);
        out.write(h);
        out.write(pcm, 0, len);
    }

    /** 一帧 PCM。 */
    public static final class Frame {
        public final byte[] pcm;
        public final long ptsUs;

        Frame(byte[] pcm, long ptsUs) {
            this.pcm = pcm;
            this.ptsUs = ptsUs;
        }
    }

    /** 读一帧；对端正常关闭（在帧边界上 EOF）返回 null，帧中间断开或长度不合法抛 IOException。 */
    public static Frame read(InputStream in) throws IOException {
        byte[] h = new byte[HEADER_BYTES];
        int got = readFully(in, h, 0, HEADER_BYTES);
        if (got == 0) return null;
        if (got < HEADER_BYTES) throw new EOFException("PCM 帧头不完整");
        int len = getInt(h, 0);
        if (len < 0 || len > MAX_FRAME_BYTES) throw new IOException("PCM 帧长度不合法: " + len);
        long pts = getLong(h, 4);
        byte[] pcm = new byte[len];
        if (readFully(in, pcm, 0, len) < len) throw new EOFException("PCM 帧不完整");
        return new Frame(pcm, pts);
    }

    /** 读满 n 字节，返回实际读到的字节数（EOF 时可能不足）。 */
    private static int readFully(InputStream in, byte[] b, int off, int n) throws IOException {
        int got = 0;
        while (got < n) {
            int r = in.read(b, off + got, n - got);
            if (r < 0) break;
            got += r;
        }
        return got;
    }

    static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    static int getInt(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16) | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    static void putLong(byte[] b, int off, long v) {
        putInt(b, off, (int) (v >>> 32));
        putInt(b, off + 4, (int) v);
    }

    static long getLong(byte[] b, int off) {
        return ((long) getInt(b, off) << 32) | (getInt(b, off + 4) & 0xffffffffL);
    }
}
