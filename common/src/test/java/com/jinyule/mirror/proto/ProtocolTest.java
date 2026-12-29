package com.jinyule.mirror.proto;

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
        KeyValues kv = new KeyValues().put("name", "示例电视 电视=1").put("width", 1920).put("ratio", 1.5)
                .put("note", "a\nb");
        KeyValues back = KeyValues.decode(kv.encode());
        assertEquals("示例电视 电视=1", back.get("name", null));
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
        byte[] resp = Discovery.buildResponse("示例电视", 27183);
        assertFalse(Discovery.isRequest(resp, 0, resp.length));
        KeyValues kv = Discovery.parseResponse(resp, 0, resp.length);
        assertNotNull(kv);
        assertEquals("示例电视", kv.get("name", null));
        assertEquals(27183, kv.getInt("port", 0));
        assertEquals(1, kv.getInt("proto", 0));
        assertNull(Discovery.parseResponse(req, 0, req.length));
    }
    // ---------------- UI 重设计新增字段（BEHAVIOR-SPEC §5 P1–P7） ----------------

    private static KeyValues kv(String text) {
        return KeyValues.decode(text.getBytes(Protocol.UTF8));
    }

    /** 模拟走一遍线路：编码成消息再读回来。 */
    private static KeyValues wire(int type, KeyValues kv) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        new MessageWriter(bos).write(Message.kv(type, kv));
        Message m = new MessageReader(new ByteArrayInputStream(bos.toByteArray())).read();
        assertEquals(type, m.type);
        return m.kv();
    }

    @Test
    public void protoVersionStaysOne() {
        assertEquals(1, Protocol.VERSION);
    }

    @Test
    public void helloWaitFieldsRoundTripAndClamp() throws Exception {
        KeyValues hello = new KeyValues().put("proto", Protocol.VERSION).put("id", "x");
        ProtocolFields.putWait(hello, 14_000, 106_000);
        KeyValues back = wire(Protocol.HELLO, hello);
        assertEquals(14_000, ProtocolFields.waitMs(back));
        assertEquals(106_000, ProtocolFields.waitLeftMs(back));

        // 写入时也钳范围
        KeyValues w = ProtocolFields.putWait(new KeyValues(), -5, 999_999);
        assertEquals("0", w.get(Protocol.KEY_WAIT_MS, null));
        assertEquals("120000", w.get(Protocol.KEY_WAIT_LEFT_MS, null));
        w = ProtocolFields.putWait(new KeyValues(), 10_000_000, -1);
        assertEquals("600000", w.get(Protocol.KEY_WAIT_MS, null));
        assertEquals("0", w.get(Protocol.KEY_WAIT_LEFT_MS, null));
    }

    @Test
    public void helloWaitFieldsMissingOrIllegal() {
        // 老手机：没带
        KeyValues old = kv("proto=1\nid=abc\nname=老手机\nmode=low_latency\n");
        assertEquals(ProtocolFields.ABSENT, ProtocolFields.waitMs(old));
        assertEquals(ProtocolFields.ABSENT, ProtocolFields.waitLeftMs(old));
        assertFalse(ProtocolFields.isWaitAlmostOver(ProtocolFields.waitLeftMs(old)));
        // 解析失败当作没带
        KeyValues bad = kv("waitMs=abc\nwaitLeftMs=\n");
        assertEquals(ProtocolFields.ABSENT, ProtocolFields.waitMs(bad));
        assertEquals(ProtocolFields.ABSENT, ProtocolFields.waitLeftMs(bad));
        assertEquals(ProtocolFields.ABSENT, ProtocolFields.waitMs(kv("waitMs=1.5\n")));
        assertEquals(ProtocolFields.ABSENT, ProtocolFields.waitMs(kv("waitMs=99999999999999999999\n")));
        // 超范围钳住，前后空白容忍
        assertEquals(0, ProtocolFields.waitMs(kv("waitMs=-3000\n")));
        assertEquals(600_000, ProtocolFields.waitMs(kv("waitMs=9000000\n")));
        assertEquals(120_000, ProtocolFields.waitLeftMs(kv("waitLeftMs=200000\n")));
        assertEquals(0, ProtocolFields.waitLeftMs(kv("waitLeftMs=-1\n")));
        assertEquals(1_500, ProtocolFields.waitLeftMs(kv("waitLeftMs= 1500 \n")));
        // 只带一个
        KeyValues one = kv("waitMs=3000\n");
        assertEquals(3_000, ProtocolFields.waitMs(one));
        assertEquals(ProtocolFields.ABSENT, ProtocolFields.waitLeftMs(one));
        assertEquals(ProtocolFields.ABSENT, ProtocolFields.waitMs(null));
    }

    @Test
    public void waitAlmostOverBoundary() {
        assertTrue(ProtocolFields.isWaitAlmostOver(0));
        assertTrue(ProtocolFields.isWaitAlmostOver(1_000));
        assertFalse(ProtocolFields.isWaitAlmostOver(1_001));
        assertFalse(ProtocolFields.isWaitAlmostOver(ProtocolFields.ABSENT));
    }

    @Test
    public void byeSwitchedRoundTripAndUnknownReasonPassesThrough() throws Exception {
        KeyValues bye = wire(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_SWITCHED));
        assertEquals("switched", bye.get("reason", ""));
        assertEquals(Protocol.BYE_SWITCHED, bye.get("reason", ""));
        assertEquals("vd_lost", Protocol.BYE_VD_LOST);
        assertEquals(Protocol.BYE_VD_LOST,
                wire(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_VD_LOST)).get("reason", ""));
        // 未知 reason 原样读出（老电视记成「对端结束：<reason>」，新电视按「其他 / 未知」处理）
        assertEquals("future_reason", wire(Protocol.BYE, new KeyValues().put("reason", "future_reason")).get("reason", ""));
        // S→R 的取值和 R→S 的取值不重名
        java.util.Set<String> all = new java.util.HashSet<>(java.util.Arrays.asList(Protocol.BYE_REPLACED,
                Protocol.BYE_USER, Protocol.BYE_TV_EXIT, Protocol.BYE_PROJECTION_STOPPED, Protocol.BYE_ENCODER_ERROR,
                Protocol.BYE_SWITCHED, Protocol.BYE_VD_LOST));
        assertEquals(7, all.size());
    }

    @Test
    public void pipelineInAckAndCaps() throws Exception {
        KeyValues ack = new KeyValues().put("proto", 1).put("accepted", 1).put("maxFps", 60);
        ProtocolFields.putPipeline(ack, Protocol.PIPELINE_VO);
        assertSame(Protocol.PIPELINE_VO, ProtocolFields.pipeline(wire(Protocol.HELLO_ACK, ack)));
        KeyValues caps = ProtocolFields.putPipeline(new KeyValues().put("maxFps", 30), Protocol.PIPELINE_CODEC);
        assertSame(Protocol.PIPELINE_CODEC, ProtocolFields.pipeline(wire(Protocol.CAPS, caps)));
        // 老电视没带 / 未知取值 / 大小写不符 → null（手机按 maxFps 推断）
        assertNull(ProtocolFields.pipeline(kv("maxFps=30\nmaxSize=1920x1080\n")));
        assertNull(ProtocolFields.pipeline(kv("pipeline=hevc\n")));
        assertNull(ProtocolFields.pipeline(kv("pipeline=VO\n")));
        assertNull(ProtocolFields.pipeline(kv("pipeline=\n")));
        assertSame(Protocol.PIPELINE_CODEC, ProtocolFields.pipeline(kv("pipeline= codec\n")));
        assertNull(ProtocolFields.pipeline(null));
    }

    @Test(expected = IllegalArgumentException.class)
    public void putPipelineRejectsUnknownValue() {
        ProtocolFields.putPipeline(new KeyValues(), "mediacodec");
    }

    @Test
    public void denialNewFields() throws Exception {
        KeyValues ack = new KeyValues().put("proto", 1).put("accepted", 0).put("reason", Protocol.REASON_DENIED);
        ProtocolFields.putDeny(ack, Protocol.DENY_SCOPE_BUSY, 20_001);
        ProtocolFields.Denial d = ProtocolFields.denial(wire(Protocol.HELLO_ACK, ack));
        assertSame(Protocol.DENY_SCOPE_BUSY, d.scope);
        assertFalse(d.isIdle());
        assertEquals(20_001, d.retryAfterMs);
        assertEquals(21, d.retryAfterSeconds());
        assertFalse(d.legacy);

        KeyValues idle = ProtocolFields.putDeny(new KeyValues(), Protocol.DENY_SCOPE_IDLE, 0);
        d = ProtocolFields.denial(wire(Protocol.HELLO_ACK, idle));
        assertTrue(d.isIdle());
        assertSame(Protocol.DENY_SCOPE_IDLE, d.scope);
        assertEquals(0, d.retryAfterMs);
        assertEquals(0, d.retryAfterSeconds());
    }

    @Test
    public void putDenyClampsAndNormalizesScope() {
        KeyValues a = ProtocolFields.putDeny(new KeyValues(), "whatever", 90_000);
        assertEquals(Protocol.DENY_SCOPE_BUSY, a.get(Protocol.KEY_DENY_SCOPE, null));
        assertEquals("60000", a.get(Protocol.KEY_RETRY_AFTER_MS, null));
        a = ProtocolFields.putDeny(new KeyValues(), null, -5);
        assertEquals(Protocol.DENY_SCOPE_BUSY, a.get(Protocol.KEY_DENY_SCOPE, null));
        assertEquals("0", a.get(Protocol.KEY_RETRY_AFTER_MS, null));
    }

    @Test
    public void denialLegacyAndIllegalValues() {
        // 老电视：两个字段都没有 → busy + 60 秒
        ProtocolFields.Denial d = ProtocolFields.denial(kv("proto=1\naccepted=0\nreason=denied\nname=电视\n"));
        assertSame(Protocol.DENY_SCOPE_BUSY, d.scope);
        assertEquals(60_000, d.retryAfterMs);
        assertEquals(60, d.retryAfterSeconds());
        assertTrue(d.legacy);
        assertTrue(ProtocolFields.denial(null).legacy);

        // 未知 scope 按 busy，剩余时间照用
        d = ProtocolFields.denial(kv("denyScope=forever\nretryAfterMs=5000\n"));
        assertSame(Protocol.DENY_SCOPE_BUSY, d.scope);
        assertEquals(5_000, d.retryAfterMs);
        assertFalse(d.legacy);
        d = ProtocolFields.denial(kv("denyScope=IDLE\nretryAfterMs=0\n"));
        assertSame(Protocol.DENY_SCOPE_BUSY, d.scope);
        d = ProtocolFields.denial(kv("denyScope=\n"));
        assertSame(Protocol.DENY_SCOPE_BUSY, d.scope);
        assertEquals(60_000, d.retryAfterMs);

        // 只带 scope
        d = ProtocolFields.denial(kv("denyScope=idle\n"));
        assertTrue(d.isIdle());
        assertEquals(0, d.retryAfterMs);
        assertFalse(d.legacy);
        d = ProtocolFields.denial(kv("denyScope=busy\n"));
        assertEquals(60_000, d.retryAfterMs);
        // 只带 retryAfterMs → busy
        d = ProtocolFields.denial(kv("retryAfterMs=12000\n"));
        assertSame(Protocol.DENY_SCOPE_BUSY, d.scope);
        assertEquals(12_000, d.retryAfterMs);
        assertEquals(12, d.retryAfterSeconds());
        assertFalse(d.legacy);

        // 非法 / 超范围
        assertEquals(60_000, ProtocolFields.denial(kv("denyScope=busy\nretryAfterMs=abc\n")).retryAfterMs);
        assertEquals(0, ProtocolFields.denial(kv("denyScope=idle\nretryAfterMs=abc\n")).retryAfterMs);
        assertEquals(0, ProtocolFields.denial(kv("denyScope=busy\nretryAfterMs=-10\n")).retryAfterMs);
        assertEquals(60_000, ProtocolFields.denial(kv("denyScope=busy\nretryAfterMs=999999\n")).retryAfterMs);
        assertEquals(1, ProtocolFields.denial(kv("retryAfterMs=1\n")).retryAfterSeconds());
        assertEquals(0, ProtocolFields.denial(kv("retryAfterMs=0\n")).retryAfterSeconds());
    }

    @Test
    public void discoveryResponseWithTvId() {
        String id = "3f2504e0-4f89-11d3-9a0c-0305e82c3301";
        byte[] resp = Discovery.buildResponse("示例电视", 27183, id);
        KeyValues kv = Discovery.parseResponse(resp, 0, resp.length);
        assertNotNull(kv);
        assertEquals("示例电视", kv.get("name", null));
        assertEquals(27183, kv.getInt("port", 0));
        assertEquals(id, ProtocolFields.tvId(kv));

        // 不带 / 非法 tvId 时不写这一行，老格式不变
        byte[] noId = Discovery.buildResponse("示例电视", 27183, null);
        assertArrayEquals(Discovery.buildResponse("示例电视", 27183), noId);
        assertFalse(new String(Discovery.buildResponse("示例电视", 27183, "a b"), Protocol.UTF8).contains("tvId"));
        assertNull(ProtocolFields.tvId(Discovery.parseResponse(noId, 0, noId.length)));
    }

    @Test
    public void discoveryNameIsNotPrefixedAndLegacyResponseParses() {
        // common 不加也不去「镜投-」前缀，名字原样由调用方决定（A33）
        byte[] resp = Discovery.buildResponse("示例电视", 27183, null);
        assertTrue(new String(resp, Protocol.UTF8).contains("\nname=示例电视\n"));
        byte[] legacy = "MIRROR_HERE\nproto=1\nname=镜投-示例电视\nport=27183\n".getBytes(Protocol.UTF8);
        KeyValues kv = Discovery.parseResponse(legacy, 0, legacy.length);
        assertEquals("镜投-示例电视", kv.get("name", null));
        assertNull(ProtocolFields.tvId(kv));
        // 未来的未知 key 被忽略
        byte[] future = "MIRROR_HERE\nproto=1\nname=x\nport=27183\ntvId=abc\nfoo=bar\n".getBytes(Protocol.UTF8);
        kv = Discovery.parseResponse(future, 0, future.length);
        assertEquals("abc", ProtocolFields.tvId(kv));
        assertEquals(27183, kv.getInt("port", 0));
    }

    @Test
    public void tvIdValidation() {
        assertTrue(ProtocolFields.isValidTvId("3f2504e0-4f89-11d3-9a0c-0305e82c3301"));
        assertTrue(ProtocolFields.isValidTvId("tv_1.a"));
        assertFalse(ProtocolFields.isValidTvId(null));
        assertFalse(ProtocolFields.isValidTvId(""));
        assertFalse(ProtocolFields.isValidTvId("a b"));
        assertFalse(ProtocolFields.isValidTvId("a\tb"));
        assertFalse(ProtocolFields.isValidTvId("电视"));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Protocol.MAX_TV_ID_LENGTH; i++) sb.append('a');
        assertTrue(ProtocolFields.isValidTvId(sb.toString()));
        assertFalse(ProtocolFields.isValidTvId(sb.append('a').toString()));

        assertEquals("abc", ProtocolFields.tvId(kv("tvId=  abc \n")));
        assertNull(ProtocolFields.tvId(kv("tvId=\n")));
        assertNull(ProtocolFields.tvId(kv("tvId=a\tb\n")));
        assertNull(ProtocolFields.tvId(kv("name=x\n")));
        assertNull(ProtocolFields.tvId(null));
        // HELLO_ACK 里同样可选
        KeyValues ack = ProtocolFields.putTvId(new KeyValues().put("accepted", 1), "tv-1");
        assertEquals("tv-1", ProtocolFields.tvId(ack));
        assertFalse(ProtocolFields.putTvId(new KeyValues(), "").has(Protocol.KEY_TV_ID));
    }

    @Test
    public void newAckWithAllFieldsStillReadableByOldLogic() throws Exception {
        // 新电视的 denied 应答：老手机只认 accepted / reason，其余 key 忽略
        KeyValues ack = new KeyValues().put("proto", Protocol.VERSION).put("name", "示例电视")
                .put("accepted", 0).put("reason", Protocol.REASON_DENIED);
        ProtocolFields.putPipeline(ack, Protocol.PIPELINE_VO);
        ProtocolFields.putDeny(ack, Protocol.DENY_SCOPE_IDLE, 0);
        ProtocolFields.putTvId(ack, "tv-1");
        KeyValues back = wire(Protocol.HELLO_ACK, ack);
        assertEquals(0, back.getInt("accepted", 1));
        assertEquals(Protocol.REASON_DENIED, back.get("reason", ""));
        assertEquals(Protocol.VERSION, back.getInt("proto", -1));
        assertTrue(ProtocolFields.denial(back).isIdle());
        assertEquals("tv-1", ProtocolFields.tvId(back));
        assertSame(Protocol.PIPELINE_VO, ProtocolFields.pipeline(back));
        // 新手机的 HELLO：老电视只读 id / name / mode / fit，waitMs 等被忽略
        KeyValues hello = ProtocolFields.putWait(new KeyValues().put("proto", 1).put("id", "u").put("mode",
                Protocol.MODE_QUALITY), 1000, 2000);
        KeyValues h = wire(Protocol.HELLO, hello);
        assertEquals("u", h.get("id", ""));
        assertEquals(Protocol.MODE_QUALITY, h.get("mode", ""));
    }

    // ---------------- 二维码配对的能力字段（DESIGN-qr-pairing §7.1，P10） ----------------

    @Test
    public void discoveryResponseWithPairQr() {
        byte[] resp = Discovery.buildResponse("示例电视", 27183, "tv-1", true);
        KeyValues kv = Discovery.parseResponse(resp, 0, resp.length);
        assertNotNull(kv);
        assertEquals(1, ProtocolFields.pairQrVersion(kv));
        assertEquals("tv-1", ProtocolFields.tvId(kv));
        assertEquals("示例电视", kv.get("name", ""));
        assertEquals(27183, kv.getInt("port", 0));
        // 不带时和老格式一模一样
        assertArrayEquals(Discovery.buildResponse("示例电视", 27183, "tv-1"),
                Discovery.buildResponse("示例电视", 27183, "tv-1", false));
        byte[] old = Discovery.buildResponse("示例电视", 27183, null, false);
        assertFalse(new String(old, Protocol.UTF8).contains(Protocol.KEY_PAIR_QR));
        assertEquals(0, ProtocolFields.pairQrVersion(Discovery.parseResponse(old, 0, old.length)));
        // 老电视的应答
        byte[] legacy = "MIRROR_HERE\nproto=1\nname=镜投-示例电视\nport=27183\n".getBytes(Protocol.UTF8);
        assertEquals(0, ProtocolFields.pairQrVersion(Discovery.parseResponse(legacy, 0, legacy.length)));
    }

    @Test
    public void pairQrVersionParsing() {
        assertEquals(0, ProtocolFields.pairQrVersion(null));
        assertEquals(0, ProtocolFields.pairQrVersion(kv("name=x\n")));
        assertEquals(0, ProtocolFields.pairQrVersion(kv("pairQr=\n")));
        assertEquals(0, ProtocolFields.pairQrVersion(kv("pairQr=yes\n")));
        assertEquals(0, ProtocolFields.pairQrVersion(kv("pairQr=0\n")));
        assertEquals(0, ProtocolFields.pairQrVersion(kv("pairQr=-3\n")));
        assertEquals(0, ProtocolFields.pairQrVersion(kv("pairQr=1.5\n")));
        assertEquals(1, ProtocolFields.pairQrVersion(kv("pairQr= 1 \n")));
        assertEquals(2, ProtocolFields.pairQrVersion(kv("pairQr=2\n")));
        assertEquals(Integer.MAX_VALUE, ProtocolFields.pairQrVersion(kv("pairQr=99999999999\n")));
        KeyValues ack = new KeyValues().put("accepted", 1);
        ProtocolFields.putPairQr(ack);
        assertEquals(String.valueOf(Protocol.PAIR_QR_VERSION), ack.get(Protocol.KEY_PAIR_QR, ""));
        assertEquals(Protocol.PAIR_QR_VERSION, ProtocolFields.pairQrVersion(ack));
    }

    @Test
    public void ackWithPairQrSurvivesWireAndOldLogic() throws Exception {
        KeyValues ack = new KeyValues().put("proto", 1).put("accepted", 1);
        ProtocolFields.putPairQr(ack);
        KeyValues back = wire(Protocol.HELLO_ACK, ack);
        assertEquals(1, back.getInt("accepted", 0));
        assertEquals(1, ProtocolFields.pairQrVersion(back));
    }

    @Test
    public void pairQrTypesAndConstants() {
        assertEquals(0x70, Protocol.PAIR_QR);
        assertEquals(0x71, Protocol.PAIR_QR_STATE);
        assertEquals("PAIR_QR", Protocol.typeName(Protocol.PAIR_QR));
        assertEquals("PAIR_QR_STATE", Protocol.typeName(Protocol.PAIR_QR_STATE));
        // 用户 12-19 拍板：显示 5 分钟；MAX 不能比它小
        assertEquals(300_000L, Protocol.PAIR_QR_TTL_MS);
        assertTrue(Protocol.PAIR_QR_TTL_MAX_MS >= Protocol.PAIR_QR_TTL_MS);
        assertTrue(Protocol.PAIR_QR_TTL_MIN_MS < Protocol.PAIR_QR_TTL_MS);
        // 控制类上限（首条消息还要再收紧到握手上限）
        assertEquals(Protocol.MAX_CONTROL_PAYLOAD, Protocol.maxPayload(Protocol.PAIR_QR));
        assertEquals(1, Protocol.VERSION);
    }

    @Test
    public void mediaStuckSurvivesWireAndOldPhonesSeeTheSentence() throws Exception {
        KeyValues ack = ProtocolFields.putMediaStuck(new KeyValues().put("proto", 1), "电视的播放功能卡住了，要重新开机");
        KeyValues back = wire(Protocol.HELLO_ACK, ack);
        assertTrue(ProtocolFields.isMediaStuck(back));
        // 老手机只看这两个：不接，原因是一整句话，不是代号
        assertEquals(0, back.getInt("accepted", 1));
        assertEquals("电视的播放功能卡住了，要重新开机", back.get("reason", ""));
        assertFalse(ProtocolFields.isMediaStuck(null));
        assertFalse(ProtocolFields.isMediaStuck(kv("reason=x\n")));
        assertFalse(ProtocolFields.isMediaStuck(kv("rejectCode=later\n")));
    }

    @Test public void optionalWaitIdIsStrictAndBounded() {
        String valid = "0123456789abcdef0123456789abcdef";
        KeyValues kv = new KeyValues();
        assertNull(ProtocolFields.waitId(kv));
        assertEquals(valid, ProtocolFields.waitId(kv.put("waitId", valid)));
        for (String bad : new String[]{"", " " + valid, valid.substring(1), valid + "0",
                valid.replace('a', 'A'), valid.replace('0', '０'), valid.replace('f', 'g')}) {
            assertNull(ProtocolFields.waitId(kv.put("waitId", bad)));
        }
    }
}
