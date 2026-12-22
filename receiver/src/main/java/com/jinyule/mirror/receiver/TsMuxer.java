package com.jinyule.mirror.receiver;

/**
 * 最小 MPEG-TS 封装：单节目、纯视频（H.264 或 H.265），每帧一个 PES（长度字段为 0），
 * 每帧第一个 TS 包带 PCR（= PTS，与 ffmpeg 直播流一致），关键帧前插 PAT/PMT，并带随机访问标志。
 * 帧前补一个 AUD，关键帧前补 SPS/PPS（发送端的 CODEC_CONFIG 单独发，帧里不带）。
 * 非线程安全，只在一个线程里用。
 */
final class TsMuxer {
    static final int PMT_PID = 0x1000;
    static final int VIDEO_PID = 0x100;
    private static final int TS = 188;

    private static final byte[] AUD_AVC = {0, 0, 0, 1, 0x09, (byte) 0xF0};
    private static final byte[] AUD_HEVC = {0, 0, 0, 1, 0x46, 0x01, 0x50};

    private final boolean hevc;
    private int ccPat;
    private int ccPmt;
    private int ccVideo;

    private byte[] out = new byte[256 * 1024];
    private int outLen;
    private byte[] pes = new byte[256 * 1024];

    TsMuxer(boolean hevc) {
        this.hevc = hevc;
    }

    byte[] buffer() {
        return out;
    }

    int length() {
        return outLen;
    }

    /**
     * 封装一帧，结果在 {@link #buffer()} 的前 {@link #length()} 字节。
     *
     * @param pts90k 90kHz 的 PTS（33 位）
     * @param csd    关键帧前要补的 SPS/PPS（Annex-B），可为 null
     */
    void muxFrame(byte[] data, int off, int len, long pts90k, boolean key, byte[] csd) {
        outLen = 0;
        if (key) writeTables();
        byte[] aud = hevc ? AUD_HEVC : AUD_AVC;
        int csdLen = key && csd != null ? csd.length : 0;
        int pesLen = 14 + aud.length + csdLen + len;
        if (pes.length < pesLen) pes = new byte[pesLen + 64 * 1024];
        int p = 0;
        pes[p++] = 0;
        pes[p++] = 0;
        pes[p++] = 1;
        pes[p++] = (byte) 0xE0;
        pes[p++] = 0; // PES_packet_length = 0：视频允许不定长
        pes[p++] = 0;
        pes[p++] = (byte) 0x80; // '10' + 无加扰
        pes[p++] = (byte) 0x80; // 只有 PTS
        pes[p++] = 5;
        long t = pts90k & 0x1FFFFFFFFL;
        pes[p++] = (byte) (0x21 | ((t >> 29) & 0x0E));
        pes[p++] = (byte) (t >> 22);
        pes[p++] = (byte) (((t >> 14) & 0xFE) | 1);
        pes[p++] = (byte) (t >> 7);
        pes[p++] = (byte) (((t << 1) & 0xFE) | 1);
        System.arraycopy(aud, 0, pes, p, aud.length);
        p += aud.length;
        if (csdLen > 0) {
            System.arraycopy(csd, 0, pes, p, csdLen);
            p += csdLen;
        }
        System.arraycopy(data, off, pes, p, len);
        p += len;
        packetize(pes, p, t, key);
    }

    private void ensure(int extra) {
        if (outLen + extra <= out.length) return;
        byte[] n = new byte[Math.max(out.length * 2, outLen + extra)];
        System.arraycopy(out, 0, n, 0, outLen);
        out = n;
    }

    private void packetize(byte[] src, int srcLen, long pcrBase, boolean key) {
        ensure((srcLen / 176 + 2) * TS);
        int pos = 0;
        boolean first = true;
        while (pos < srcLen) {
            int rem = srcLen - pos;
            boolean pcr = first;
            boolean hasAf = pcr;
            int afBody = pcr ? 7 : 0; // 长度字节之后的字节数（标志 1 + PCR 6）
            int avail = 184 - (hasAf ? 1 + afBody : 0);
            if (rem < avail) {
                int stuff = avail - rem;
                if (hasAf) {
                    afBody += stuff;
                } else {
                    hasAf = true;
                    afBody = stuff - 1;
                }
                avail = rem;
            }
            int b = outLen;
            out[b] = 0x47;
            out[b + 1] = (byte) ((first ? 0x40 : 0) | (VIDEO_PID >> 8));
            out[b + 2] = (byte) VIDEO_PID;
            out[b + 3] = (byte) ((hasAf ? 0x30 : 0x10) | ccVideo);
            ccVideo = (ccVideo + 1) & 0x0F;
            int q = b + 4;
            if (hasAf) {
                out[q++] = (byte) afBody;
                if (afBody > 0) {
                    int filled = 1;
                    if (pcr) {
                        out[q++] = (byte) (0x10 | (key ? 0x40 : 0));
                        out[q++] = (byte) (pcrBase >> 25);
                        out[q++] = (byte) (pcrBase >> 17);
                        out[q++] = (byte) (pcrBase >> 9);
                        out[q++] = (byte) (pcrBase >> 1);
                        out[q++] = (byte) (((pcrBase & 1) << 7) | 0x7E);
                        out[q++] = 0;
                        filled = 7;
                    } else {
                        out[q++] = 0;
                    }
                    for (int i = filled; i < afBody; i++) out[q++] = (byte) 0xFF;
                }
            }
            System.arraycopy(src, pos, out, q, avail);
            pos += avail;
            outLen += TS;
            first = false;
        }
    }

    private void writeTables() {
        ensure(2 * TS);
        // PAT：节目 1 → PMT_PID
        byte[] pat = {
                0x00, (byte) 0xB0, 0x0D, 0x00, 0x01, (byte) 0xC1, 0x00, 0x00,
                0x00, 0x01, (byte) (0xE0 | (PMT_PID >> 8)), (byte) PMT_PID
        };
        writeSection(0, pat, ccPat);
        ccPat = (ccPat + 1) & 0x0F;
        // PMT：PCR 在视频 PID 上；H.264 = 0x1B，H.265 = 0x24
        byte[] pmt = {
                0x02, (byte) 0xB0, 0x12, 0x00, 0x01, (byte) 0xC1, 0x00, 0x00,
                (byte) (0xE0 | (VIDEO_PID >> 8)), (byte) VIDEO_PID, (byte) 0xF0, 0x00,
                (byte) (hevc ? 0x24 : 0x1B), (byte) (0xE0 | (VIDEO_PID >> 8)), (byte) VIDEO_PID, (byte) 0xF0, 0x00
        };
        writeSection(PMT_PID, pmt, ccPmt);
        ccPmt = (ccPmt + 1) & 0x0F;
    }

    private void writeSection(int pid, byte[] sec, int cc) {
        int b = outLen;
        out[b] = 0x47;
        out[b + 1] = (byte) (0x40 | (pid >> 8));
        out[b + 2] = (byte) pid;
        out[b + 3] = (byte) (0x10 | cc);
        out[b + 4] = 0; // pointer_field
        System.arraycopy(sec, 0, out, b + 5, sec.length);
        int crc = crc32(sec, sec.length);
        int q = b + 5 + sec.length;
        out[q++] = (byte) (crc >> 24);
        out[q++] = (byte) (crc >> 16);
        out[q++] = (byte) (crc >> 8);
        out[q++] = (byte) crc;
        while (q < b + TS) out[q++] = (byte) 0xFF;
        outLen += TS;
    }

    /** MPEG-2 CRC32（多项式 0x04C11DB7，初值全 1，不反转）。 */
    static int crc32(byte[] d, int n) {
        int crc = 0xFFFFFFFF;
        for (int i = 0; i < n; i++) {
            crc ^= (d[i] & 0xFF) << 24;
            for (int k = 0; k < 8; k++) {
                crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
            }
        }
        return crc;
    }
}
