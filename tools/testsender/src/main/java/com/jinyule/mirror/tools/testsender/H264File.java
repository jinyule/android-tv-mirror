package com.jinyule.mirror.tools.testsender;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 读取 H.264 Annex-B 文件，切成访问单元（帧），模仿 MediaCodec 编码器输出：
 * SPS/PPS 单独作为 CODEC_CONFIG，帧里去掉 AUD/SPS/PPS，IDR 帧标为关键帧。
 */
final class H264File {
    static final class Frame {
        final byte[] data;
        final boolean key;

        Frame(byte[] data, boolean key) {
            this.data = data;
            this.key = key;
        }
    }

    final Path path;
    final List<Frame> frames = new ArrayList<>();
    byte[] config;
    int width;
    int height;

    private H264File(Path path) {
        this.path = path;
    }

    static H264File load(Path path) throws IOException {
        byte[] b = Files.readAllBytes(path);
        H264File f = new H264File(path);
        f.parse(b);
        if (f.frames.isEmpty()) throw new IOException("文件里没有视频帧: " + path);
        if (f.config == null) throw new IOException("文件里没有 SPS/PPS: " + path);
        if (!f.frames.get(0).key) throw new IOException("文件第一帧不是 IDR: " + path);
        return f;
    }

    int keyFrameCount() {
        int n = 0;
        for (Frame fr : frames) if (fr.key) n++;
        return n;
    }

    /** 从 idx 之后（不含）找下一个关键帧下标，循环查找。 */
    int nextKeyFrame(int idx) {
        int n = frames.size();
        for (int i = 1; i <= n; i++) {
            int j = (idx + i) % n;
            if (frames.get(j).key) return j;
        }
        return 0;
    }

    private void parse(byte[] b) {
        // 找出所有 NAL 的 [负载起点, 终点)
        List<int[]> nals = new ArrayList<>();
        int i = 0;
        int start = -1;
        while (i + 3 <= b.length) {
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1) {
                if (start >= 0) {
                    int end = i;
                    while (end > start && b[end - 1] == 0) end--; // 去掉尾随 0（含 4 字节起始码的首字节）
                    nals.add(new int[] {start, end});
                }
                start = i + 3;
                i += 3;
            } else {
                i++;
            }
        }
        if (start >= 0 && start < b.length) nals.add(new int[] {start, b.length});

        ByteArrayOutputStream au = new ByteArrayOutputStream();
        ByteArrayOutputStream cfg = new ByteArrayOutputStream();
        boolean hasVcl = false;
        boolean key = false;
        for (int[] n : nals) {
            if (n[1] <= n[0]) continue;
            int type = b[n[0]] & 0x1F;
            boolean boundary = false;
            if (hasVcl) {
                if (type == 9 || type == 7 || type == 8 || type == 6 || (type >= 14 && type <= 18)) {
                    boundary = true;
                } else if ((type == 1 || type == 5) && n[1] - n[0] > 1 && (b[n[0] + 1] & 0x80) != 0) {
                    boundary = true; // first_mb_in_slice == 0：新的一帧
                }
            }
            if (boundary) {
                frames.add(new Frame(au.toByteArray(), key));
                au.reset();
                hasVcl = false;
                key = false;
            }
            if (type == 7 || type == 8) {
                if (type == 7 && width == 0) parseSps(b, n[0], n[1]);
                if (frames.isEmpty() && !hasVcl) {
                    // 只取文件开头的那组 SPS/PPS 作为 CODEC_CONFIG
                    writeNal(cfg, b, n);
                }
                continue;
            }
            if (type == 9) continue; // AUD 不发
            writeNal(au, b, n);
            if (type >= 1 && type <= 5) hasVcl = true;
            if (type == 5) key = true;
        }
        if (hasVcl) frames.add(new Frame(au.toByteArray(), key));
        if (cfg.size() > 0) config = cfg.toByteArray();
    }

    private static void writeNal(ByteArrayOutputStream out, byte[] b, int[] n) {
        out.write(0);
        out.write(0);
        out.write(0);
        out.write(1);
        out.write(b, n[0], n[1] - n[0]);
    }

    // ---------------- SPS 解析（只取宽高） ----------------

    private void parseSps(byte[] b, int from, int to) {
        // 去掉防竞争字节 0x000003
        byte[] rbsp = new byte[to - from];
        int len = 0;
        int zeros = 0;
        for (int i = from + 1; i < to; i++) {
            int v = b[i] & 0xFF;
            if (zeros >= 2 && v == 3) {
                zeros = 0;
                continue;
            }
            rbsp[len++] = (byte) v;
            zeros = v == 0 ? zeros + 1 : 0;
        }
        BitReader r = new BitReader(rbsp, len);
        int profile = r.u(8);
        r.u(8);
        r.u(8);
        r.ue();
        int chroma = 1;
        if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44
                || profile == 83 || profile == 86 || profile == 118 || profile == 128 || profile == 138
                || profile == 139 || profile == 134 || profile == 135) {
            chroma = r.ue();
            if (chroma == 3) r.u(1);
            r.ue();
            r.ue();
            r.u(1);
            if (r.u(1) == 1) {
                int lists = chroma != 3 ? 8 : 12;
                for (int i = 0; i < lists; i++) {
                    if (r.u(1) == 1) skipScalingList(r, i < 6 ? 16 : 64);
                }
            }
        }
        r.ue();
        int pocType = r.ue();
        if (pocType == 0) {
            r.ue();
        } else if (pocType == 1) {
            r.u(1);
            r.se();
            r.se();
            int n = r.ue();
            for (int i = 0; i < n; i++) r.se();
        }
        r.ue();
        r.u(1);
        int wMbs = r.ue() + 1;
        int hMapUnits = r.ue() + 1;
        int frameMbsOnly = r.u(1);
        if (frameMbsOnly == 0) r.u(1);
        r.u(1);
        int cl = 0, cr = 0, ct = 0, cb = 0;
        if (r.u(1) == 1) {
            cl = r.ue();
            cr = r.ue();
            ct = r.ue();
            cb = r.ue();
        }
        int subW = chroma == 1 || chroma == 2 ? 2 : 1;
        int subH = chroma == 1 ? 2 : 1;
        int cropUnitX = chroma == 0 ? 1 : subW;
        int cropUnitY = (chroma == 0 ? 1 : subH) * (2 - frameMbsOnly);
        width = wMbs * 16 - cropUnitX * (cl + cr);
        height = (2 - frameMbsOnly) * hMapUnits * 16 - cropUnitY * (ct + cb);
    }

    private static void skipScalingList(BitReader r, int size) {
        int last = 8;
        int next = 8;
        for (int j = 0; j < size; j++) {
            if (next != 0) {
                int delta = r.se();
                next = (last + delta + 256) % 256;
            }
            last = next == 0 ? last : next;
        }
    }

    private static final class BitReader {
        private final byte[] d;
        private final int len;
        private int pos;

        BitReader(byte[] d, int len) {
            this.d = d;
            this.len = len;
        }

        int u(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                int byteIdx = pos >> 3;
                int bit = byteIdx < len ? (d[byteIdx] >> (7 - (pos & 7))) & 1 : 0;
                v = (v << 1) | bit;
                pos++;
            }
            return v;
        }

        int ue() {
            int zeros = 0;
            while (u(1) == 0 && zeros < 32) zeros++;
            return (int) ((1L << zeros) - 1 + (zeros == 0 ? 0 : u(zeros)));
        }

        int se() {
            int k = ue();
            return (k & 1) == 1 ? (k + 1) / 2 : -(k / 2);
        }
    }
}
