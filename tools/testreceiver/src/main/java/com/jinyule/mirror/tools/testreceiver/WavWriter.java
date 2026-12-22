package com.jinyule.mirror.tools.testreceiver;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** 把 PCM s16le 写成 WAV，每次写入后都回填头部长度，进程被杀也能播放。 */
final class WavWriter {
    private final RandomAccessFile raf;
    private final int rate;
    private final int channels;
    private long dataBytes;

    WavWriter(File f, int rate, int channels) throws IOException {
        this.raf = new RandomAccessFile(f, "rw");
        this.rate = rate;
        this.channels = channels;
        raf.setLength(0);
        writeHeader();
    }

    void write(byte[] b, int off, int len) throws IOException {
        raf.seek(44 + dataBytes);
        raf.write(b, off, len);
        dataBytes += len;
        writeHeader();
    }

    long dataBytes() {
        return dataBytes;
    }

    void close() throws IOException {
        writeHeader();
        raf.close();
    }

    private void writeHeader() throws IOException {
        int byteRate = rate * channels * 2;
        byte[] h = new byte[44];
        put(h, 0, "RIFF");
        le32(h, 4, (int) (36 + dataBytes));
        put(h, 8, "WAVE");
        put(h, 12, "fmt ");
        le32(h, 16, 16);
        le16(h, 20, 1);
        le16(h, 22, channels);
        le32(h, 24, rate);
        le32(h, 28, byteRate);
        le16(h, 32, channels * 2);
        le16(h, 34, 16);
        put(h, 36, "data");
        le32(h, 40, (int) dataBytes);
        raf.seek(0);
        raf.write(h);
    }

    private static void put(byte[] h, int off, String s) {
        for (int i = 0; i < 4; i++) h[off + i] = (byte) s.charAt(i);
    }

    private static void le32(byte[] h, int off, int v) {
        h[off] = (byte) v;
        h[off + 1] = (byte) (v >>> 8);
        h[off + 2] = (byte) (v >>> 16);
        h[off + 3] = (byte) (v >>> 24);
    }

    private static void le16(byte[] h, int off, int v) {
        h[off] = (byte) v;
        h[off + 1] = (byte) (v >>> 8);
    }
}
