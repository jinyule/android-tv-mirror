package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.testing.Prop;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** TsMuxer 输出逐包检查：同步字节、连续计数、PAT/PMT CRC、PES 头里的 PTS、PCR、随机访问标志。 */
public class TsMuxerTest {
    private static final int TS = 188;

    /** 解析后的一个 PES（一帧）。 */
    private static final class Pes {
        long pts = -1;
        long pcr = -1;
        boolean randomAccess;
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
    }

    /** 一次 muxFrame 的输出解析结果。 */
    private static final class Parsed {
        boolean hasPat;
        boolean hasPmt;
        int pmtStreamType = -1;
        Pes pes;
    }

    private final Map<Integer, Integer> lastCc = new HashMap<Integer, Integer>();

    private Parsed parse(byte[] b, int len) {
        assertEquals("输出必须是整数个 TS 包", 0, len % TS);
        Parsed r = new Parsed();
        for (int off = 0; off < len; off += TS) {
            assertEquals("同步字节", 0x47, b[off] & 0xFF);
            boolean pusi = (b[off + 1] & 0x40) != 0;
            int pid = ((b[off + 1] & 0x1F) << 8) | (b[off + 2] & 0xFF);
            int afc = (b[off + 3] >> 4) & 0x3;
            int cc = b[off + 3] & 0x0F;
            assertTrue("每个包都带负载", (afc & 1) != 0);
            Integer prev = lastCc.get(pid);
            if (prev != null) assertEquals("PID " + pid + " 连续计数", (prev + 1) & 0x0F, cc);
            lastCc.put(pid, cc);
            int p = off + 4;
            long pcr = -1;
            boolean ra = false;
            if ((afc & 2) != 0) {
                int afLen = b[p] & 0xFF;
                if (afLen > 0) {
                    int flags = b[p + 1] & 0xFF;
                    ra = (flags & 0x40) != 0;
                    if ((flags & 0x10) != 0) {
                        pcr = ((b[p + 2] & 0xFFL) << 25) | ((b[p + 3] & 0xFFL) << 17) | ((b[p + 4] & 0xFFL) << 9)
                                | ((b[p + 5] & 0xFFL) << 1) | ((b[p + 6] & 0x80) >> 7);
                    }
                }
                p += 1 + afLen;
            }
            assertTrue("适配域不能越界", p <= off + TS);
            if (pid == 0 || pid == TsMuxer.PMT_PID) {
                assertTrue(pusi);
                assertEquals("pointer_field", 0, b[p]);
                int sec = p + 1;
                int secLen = ((b[sec + 1] & 0x0F) << 8) | (b[sec + 2] & 0xFF);
                byte[] whole = new byte[3 + secLen];
                System.arraycopy(b, sec, whole, 0, whole.length);
                byte[] body = new byte[whole.length - 4];
                System.arraycopy(whole, 0, body, 0, body.length);
                int crc = ((whole[whole.length - 4] & 0xFF) << 24) | ((whole[whole.length - 3] & 0xFF) << 16)
                        | ((whole[whole.length - 2] & 0xFF) << 8) | (whole[whole.length - 1] & 0xFF);
                assertEquals("PSI CRC", referenceCrc(body), crc);
                if (pid == 0) {
                    r.hasPat = true;
                    assertEquals("table_id PAT", 0, whole[0]);
                    int pmtPid = ((whole[10] & 0x1F) << 8) | (whole[11] & 0xFF);
                    assertEquals(TsMuxer.PMT_PID, pmtPid);
                } else {
                    r.hasPmt = true;
                    assertEquals("table_id PMT", 2, whole[0]);
                    int pcrPid = ((whole[8] & 0x1F) << 8) | (whole[9] & 0xFF);
                    assertEquals(TsMuxer.VIDEO_PID, pcrPid);
                    r.pmtStreamType = whole[12] & 0xFF;
                }
                continue;
            }
            assertEquals("只应有 PAT/PMT/视频三个 PID", TsMuxer.VIDEO_PID, pid);
            if (pusi) {
                assertNull("一次 muxFrame 只有一个 PES", r.pes);
                r.pes = new Pes();
                r.pes.pcr = pcr;
                r.pes.randomAccess = ra;
            } else {
                assertNotNull("PES 必须从 PUSI 包开始", r.pes);
                assertEquals("只有首包带 PCR", -1, pcr);
            }
            r.pes.body.write(b, p, off + TS - p);
        }
        if (r.pes != null) {
            byte[] h = r.pes.body.toByteArray();
            assertEquals(0, h[0]);
            assertEquals(0, h[1]);
            assertEquals(1, h[2]);
            assertEquals((byte) 0xE0, h[3]);
            assertEquals("只有 PTS", (byte) 0x80, h[7]);
            assertEquals(5, h[8]);
            r.pes.pts = ((h[9] & 0x0EL) << 29) | ((h[10] & 0xFFL) << 22) | ((h[11] & 0xFEL) << 14)
                    | ((h[12] & 0xFFL) << 7) | ((h[13] & 0xFEL) >> 1);
        }
        return r;
    }

    /** 独立实现的 MPEG-2 CRC32（逐位），用来核对 TsMuxer.crc32。 */
    private static int referenceCrc(byte[] d) {
        long crc = 0xFFFFFFFFL;
        for (byte x : d) {
            for (int bit = 7; bit >= 0; bit--) {
                boolean in = ((x >> bit) & 1) != 0;
                boolean top = (crc & 0x80000000L) != 0;
                crc = (crc << 1) & 0xFFFFFFFFL;
                if (in ^ top) crc ^= 0x04C11DB7L;
            }
        }
        return (int) crc;
    }

    private static byte[] frame(int size, int seed) {
        byte[] f = new byte[size];
        f[0] = 0;
        f[1] = 0;
        f[2] = 0;
        f[3] = 1;
        f[4] = (byte) (seed == 0 ? 0x65 : 0x41);
        for (int i = 5; i < size; i++) f[i] = (byte) (i * 7 + seed);
        return f;
    }

    private static byte[] tail(byte[] pes, int len) {
        byte[] t = new byte[len];
        System.arraycopy(pes, pes.length - len, t, 0, len);
        return t;
    }

    @Test
    public void crc32MatchesMpeg2CheckValue() {
        byte[] s = "123456789".getBytes();
        assertEquals(0x0376E6E7, TsMuxer.crc32(s, s.length));
    }

    @Test
    public void framesAreValidTransportStream() {
        TsMuxer m = new TsMuxer(false);
        byte[] csd = {0, 0, 0, 1, 0x67, 0x42, 0, 0x1E, 0, 0, 0, 1, 0x68, (byte) 0xCE, 0x38, (byte) 0x80};
        // 各种大小：刚好凑整、差一字节、跨很多包、远超初始缓冲（256KB）
        int[] sizes = {50, 160, 161, 176, 177, 1000, 30000, 400000, 7, 184 * 3};
        List<Long> ptsSeen = new ArrayList<Long>();
        for (int i = 0; i < sizes.length * 3; i++) {
            int size = sizes[i % sizes.length];
            boolean key = i % 10 == 0;
            byte[] f = frame(size, key ? 0 : i);
            long pts = i * 1500L;
            m.muxFrame(f, 0, f.length, pts, key, csd);
            Parsed r = parse(m.buffer(), m.length());
            assertEquals("关键帧前要有 PAT", key, r.hasPat);
            assertEquals("关键帧前要有 PMT", key, r.hasPmt);
            if (key) assertEquals("H.264 stream_type", 0x1B, r.pmtStreamType);
            assertNotNull(r.pes);
            assertEquals("PTS", pts, r.pes.pts);
            assertEquals("PCR = PTS", pts, r.pes.pcr);
            assertEquals("随机访问标志", key, r.pes.randomAccess);
            byte[] pes = r.pes.body.toByteArray();
            assertArrayEquals("PES 末尾是原始帧数据", f, tail(pes, f.length));
            // 头 14 字节 + AUD 6 字节 + （关键帧）csd + 帧
            int expect = 14 + 6 + (key ? csd.length : 0) + f.length;
            assertEquals("PES 长度（无多余填充）", expect, pes.length);
            assertEquals("AUD", 0x09, pes[14 + 4]);
            ptsSeen.add(r.pes.pts);
        }
        assertEquals(sizes.length * 3, ptsSeen.size());
    }

    @Test
    public void hevcUsesStreamType0x24() {
        TsMuxer m = new TsMuxer(true);
        byte[] f = frame(500, 0);
        m.muxFrame(f, 0, f.length, 0, true, null);
        Parsed r = parse(m.buffer(), m.length());
        assertEquals(0x24, r.pmtStreamType);
    }

    @Test
    public void ptsIsTruncatedTo33Bits() {
        TsMuxer m = new TsMuxer(false);
        byte[] f = frame(300, 0);
        long pts = (1L << 33) + 12345;
        m.muxFrame(f, 0, f.length, pts, true, null);
        Parsed r = parse(m.buffer(), m.length());
        assertEquals(12345, r.pes.pts);
        assertEquals(12345, r.pes.pcr);
    }

    /** 5e0a5d29：多帧复用同一 muxer，连续计数、PTS 回绕、适配域差一字节和非零输入偏移。 */
    @Test
    public void generatedFramesRoundTrip() {
        Prop.forAll("TS", 40, rng -> {
            lastCc.clear();
            boolean hevc = rng.nextBoolean();
            TsMuxer m = new TsMuxer(hevc);
            long pts = (1L << 33) - rng.nextInt(1, 10000);
            byte[] csd = rng.bytes(rng.nextInt(1, 80));
            for (int i = 0; i < 24; i++) {
                boolean key = i == 0 || rng.nextBoolean();
                int prefix = 14 + (hevc ? 7 : 6) + (key ? csd.length : 0);
                int size = 176 - prefix + 184 * rng.nextInt(0, 18) + rng.nextInt(-2, 2);
                int off = rng.nextInt(1, 13);
                byte[] frame = rng.bytes(off + size + 7);
                m.muxFrame(frame, off, size, pts, key, csd);
                Parsed parsed = parse(m.buffer(), m.length());
                assertEquals(key, parsed.hasPat);
                assertEquals(key, parsed.hasPmt);
                if (key) assertEquals(hevc ? 0x24 : 0x1b, parsed.pmtStreamType);
                assertEquals(key, parsed.pes.randomAccess);
                assertEquals(pts & 0x1ffffffffL, parsed.pes.pts);
                assertEquals(parsed.pes.pts, parsed.pes.pcr);
                byte[] pes = parsed.pes.body.toByteArray();
                assertEquals(prefix + size, pes.length);
                if (key) assertArrayEquals(csd, java.util.Arrays.copyOfRange(pes, prefix - csd.length, prefix));
                assertArrayEquals(java.util.Arrays.copyOfRange(frame, off, off + size), tail(pes, size));
                pts += rng.nextInt(1, 3000);
            }
        });
    }

}
