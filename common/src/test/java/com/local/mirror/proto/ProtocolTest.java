package com.local.mirror.proto;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import org.junit.Test;

public class ProtocolTest {

    @Test
    public void messageRoundTripAndByteCounting() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        MessageWriter w = new MessageWriter(bos);
        w.writePreamble();
        byte[] frame = {0, 0, 0, 1, 0x65, 1, 2, 3};
        w.write(new Message(Protocol.VIDEO_DATA, Protocol.FLAG_KEY_FRAME, -123456789012L, frame));
        w.write(Message.kv(Protocol.MODE, new KeyValues().put("mode", Protocol.MODE_QUALITY)));
        w.write(Message.empty(Protocol.KEYFRAME_REQUEST));
        long written = w.bytesWritten();
        assertEquals(bos.size(), written);

        MessageReader r = new MessageReader(new ByteArrayInputStream(bos.toByteArray()));
        r.readPreamble();
        Message m1 = r.read();
        assertEquals(Protocol.VIDEO_DATA, m1.type);
        assertTrue(m1.hasFlag(Protocol.FLAG_KEY_FRAME));
        assertFalse(m1.hasFlag(Protocol.FLAG_CODEC_CONFIG));
        assertEquals(-123456789012L, m1.ptsUs);
        assertArrayEquals(frame, m1.payloadCopy());
        Message m2 = r.read();
        assertEquals(Protocol.MODE, m2.type);
        assertEquals(Protocol.MODE_QUALITY, m2.kv().get("mode", null));
        Message m3 = r.read();
        assertEquals(Protocol.KEYFRAME_REQUEST, m3.type);
        assertEquals(0, m3.length);
        assertNull(r.read());
        assertEquals(written, r.bytesRead());
    }

    @Test
    public void headerLayoutIsBigEndian() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        new MessageWriter(bos).write(new Message(0x11, 0x03, 0x0102030405060708L, new byte[] {9}));
        byte[] b = bos.toByteArray();
        assertEquals(17, b.length);
        assertEquals(0x11, b[0]);
        assertEquals(0x03, b[1]);
        assertEquals(0, b[2]);
        assertEquals(0, b[3]);
        assertArrayEquals(new byte[] {0, 0, 0, 1}, java.util.Arrays.copyOfRange(b, 4, 8));
        assertArrayEquals(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}, java.util.Arrays.copyOfRange(b, 8, 16));
        assertEquals(9, b[16]);
    }

    @Test(expected = MessageReader.ProtocolException.class)
    public void badPreambleRejected() throws Exception {
        new MessageReader(new ByteArrayInputStream("HTTP/1.1".getBytes("US-ASCII"))).readPreamble();
    }

    @Test(expected = MessageReader.ProtocolException.class)
    public void oversizedPayloadRejected() throws Exception {
        byte[] h = new byte[16];
        MessageWriter.encodeHeader(Protocol.VIDEO_DATA, 0, 0, 0, h);
        h[4] = 0x7F; // 长度约 2GB
        new MessageReader(new ByteArrayInputStream(h)).read();
    }

    @Test(expected = EOFException.class)
    public void truncatedMessageIsEof() throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        new MessageWriter(bos).write(new Message(Protocol.AUDIO_DATA, 0, 1, new byte[100]));
        byte[] all = bos.toByteArray();
        new MessageReader(new ByteArrayInputStream(all, 0, all.length - 10)).read();
    }

    @Test
    public void keyValuesRoundTripAndTolerance() {
        KeyValues kv = new KeyValues().put("name", "客厅 电视=1").put("width", 1920).put("ratio", 1.5)
                .put("note", "a\nb");
        KeyValues back = KeyValues.decode(kv.encode());
        assertEquals("客厅 电视=1", back.get("name", null));
        assertEquals(1920, back.getInt("width", -1));
        assertEquals(1.5, back.getDouble("ratio", 0), 1e-9);
        assertEquals("a b", back.get("note", null));
        assertEquals(7, back.getInt("missing", 7));

        KeyValues loose = KeyValues.decode("x=1\r\ngarbage\n=noval\ny=abc\n".getBytes(Protocol.UTF8));
        assertEquals(1, loose.getInt("x", 0));
        assertEquals(-1, loose.getInt("y", -1));
        assertFalse(loose.has("garbage"));
    }

    @Test
    public void clockSyncPicksMinRttSample() throws Exception {
        ClockSync cs = new ClockSync();
        long offset = 5_000_000L; // 对方时钟比本方快 5 秒
        // 对称路径，单程 10ms，处理 1ms
        long t1 = 1_000_000L;
        long t2 = t1 + 10_000 + offset;
        long t3 = t2 + 1_000;
        long t4 = t3 - offset + 10_000;
        assertEquals(20_000L, cs.addSample(t1, t2, t3, t4));
        assertEquals(offset, cs.offsetUs());
        // 一个排队严重、不对称的样本：去程多排队 80ms，不应影响估计
        long u1 = 2_000_000L;
        long u2 = u1 + 90_000 + offset;
        long u3 = u2 + 1_000;
        long u4 = u3 - offset + 10_000;
        cs.addSample(u1, u2, u3, u4);
        assertEquals(offset, cs.offsetUs());
        assertEquals(20_000L, cs.bestRttUs());
        assertEquals(1_000L, cs.remoteToLocal(1_000L + offset));
        // 无效样本（rtt < 0）被拒绝
        assertEquals(-1, cs.addSample(10, 0, 100, 20));

        Message pong = ClockSync.makePong(t1, t2, t3);
        long[] p = ClockSync.parsePong(pong);
        assertEquals(t1, pong.ptsUs);
        assertEquals(t2, p[0]);
        assertEquals(t3, p[1]);
    }

    /** 构造一个对称路径样本：单程 oneWay，应答方处理 1ms。 */
    private static long[] sample(long t1, long offset, long oneWayUs) {
        long t2 = t1 + oneWayUs + offset;
        long t3 = t2 + 1_000;
        long t4 = t3 - offset + oneWayUs;
        return new long[] {t1, t2, t3, t4};
    }

    @Test
    public void clockSyncRejectsCongestedSamplesButAdaptsToRealRttChange() {
        ClockSync cs = new ClockSync();
        long offset = 5_000_000L;
        long t = 0;
        long[] s = sample(t, offset, 2_000); // RTT 4ms
        assertEquals(4_000L, cs.addSample(s[0], s[1], s[2], s[3]));

        // 拥塞：去程排队 300ms，严重不对称。前 8 个都应被丢弃，偏移不变
        for (int i = 0; i < ClockSync.MAX_CONSECUTIVE_REJECTS; i++) {
            t += 1_000_000;
            long t1 = t;
            long t2 = t1 + 300_000 + offset;
            long t3 = t2 + 1_000;
            long t4 = t3 - offset + 2_000;
            assertEquals(-1, cs.addSample(t1, t2, t3, t4));
            assertEquals(offset, cs.offsetUs());
        }
        // 第 9 个强制收下，但窗口里 RTT 最小的仍是好样本，偏移不受影响
        t += 1_000_000;
        assertTrue(cs.addSample(t, t + 300_000 + offset, t + 301_000 + offset, t + 303_000) > 0);
        assertEquals(offset, cs.offsetUs());
        assertEquals(4_000L, cs.bestRttUs());

        // 正常抖动范围内（≤ 最小 RTT + 10ms）的样本直接收下
        t += 1_000_000;
        s = sample(t, offset, 6_000);
        assertEquals(12_000L, cs.addSample(s[0], s[1], s[2], s[3]));

        // 路径 RTT 永久变大到 60ms（对称）：样本最终会填满窗口，估计跟上新路径
        long newOffset = offset + 1_000;
        for (int i = 0; i < 400; i++) {
            t += 1_000_000;
            s = sample(t, newOffset, 30_000);
            cs.addSample(s[0], s[1], s[2], s[3]);
        }
        assertEquals(newOffset, cs.offsetUs());
        assertEquals(60_000L, cs.bestRttUs());
    }

    @Test
    public void discoveryRoundTrip() {
        byte[] req = Discovery.buildRequest();
        assertTrue(Discovery.isRequest(req, 0, req.length));
        byte[] resp = Discovery.buildResponse("客厅电视", 27183);
        assertFalse(Discovery.isRequest(resp, 0, resp.length));
        KeyValues kv = Discovery.parseResponse(resp, 0, resp.length);
        assertNotNull(kv);
        assertEquals("客厅电视", kv.get("name", null));
        assertEquals(27183, kv.getInt("port", 0));
        assertEquals(1, kv.getInt("proto", 0));
        assertNull(Discovery.parseResponse(req, 0, req.length));
    }
}
