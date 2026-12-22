package com.jinyule.mirror.proto;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import org.junit.Test;

/** 恶意/畸形输入：按类型限长、声明很大但不发数据时不预先分配（Fable 检视 M1）。 */
public class MessageReaderLimitsTest {

    /** 只给消息头，不给负载；记录读者传进来的最大缓冲区长度。 */
    private static final class HeaderOnlyStream extends InputStream {
        private final byte[] data;
        private int pos;
        int maxBufferSeen;

        HeaderOnlyStream(byte[] data) {
            this.data = data;
        }

        @Override
        public int read() {
            return pos < data.length ? data[pos++] & 0xFF : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            maxBufferSeen = Math.max(maxBufferSeen, b.length);
            if (pos >= data.length) return -1;
            int n = Math.min(len, data.length - pos);
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            return n;
        }
    }

    private static byte[] header(int type, long len, int extraBytes) {
        byte[] h = new byte[Protocol.HEADER_SIZE + extraBytes];
        h[0] = (byte) type;
        h[4] = (byte) (len >>> 24);
        h[5] = (byte) (len >>> 16);
        h[6] = (byte) (len >>> 8);
        h[7] = (byte) len;
        return h;
    }

    @Test
    public void hugeVideoHeaderWithoutDataDoesNotPreallocate() throws Exception {
        // 声明 16MiB 的 VIDEO_DATA，只发 100 字节就断开：不能先分配 16MiB
        HeaderOnlyStream in = new HeaderOnlyStream(header(Protocol.VIDEO_DATA, Protocol.MAX_PAYLOAD, 100));
        MessageReader r = new MessageReader(in);
        try {
            r.read();
            fail("应当因连接中途断开而抛异常");
        } catch (EOFException expected) {
            // 预期
        }
        assertTrue("读缓冲按已到数据增长，实际最大 " + in.maxBufferSeen,
                in.maxBufferSeen <= 2 * MessageReader.INITIAL_BUFFER);
    }

    @Test
    public void largeVideoFrameStillReadsCompletely() throws Exception {
        byte[] frame = new byte[3 * 1024 * 1024 + 17];
        for (int i = 0; i < frame.length; i++) frame[i] = (byte) (i * 31);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        new MessageWriter(bos).write(new Message(Protocol.VIDEO_DATA, Protocol.FLAG_KEY_FRAME, 42, frame));
        MessageReader r = new MessageReader(new java.io.ByteArrayInputStream(bos.toByteArray()));
        Message m = r.read();
        assertEquals(frame.length, m.length);
        assertArrayEquals(frame, m.payloadCopy());
        assertEquals(bos.size(), r.bytesRead());
    }

    @Test
    public void controlMessageOver64KbIsRejectedBeforeReadingPayload() {
        HeaderOnlyStream in = new HeaderOnlyStream(header(Protocol.MODE, Protocol.MAX_CONTROL_PAYLOAD + 1, 0));
        try {
            new MessageReader(in).read();
            fail("控制消息超过 64KB 应被拒绝");
        } catch (MessageReader.ProtocolException expected) {
            assertTrue(expected.getMessage().contains("MODE"));
        } catch (IOException e) {
            fail("应是协议错误而不是 " + e);
        }
        assertEquals("不应为负载分配缓冲", 0, in.maxBufferSeen > Protocol.HEADER_SIZE ? in.maxBufferSeen : 0);
    }

    @Test
    public void audioLimitIs256Kb() throws Exception {
        assertEquals(256 * 1024, Protocol.maxPayload(Protocol.AUDIO_DATA));
        assertEquals(64 * 1024, Protocol.maxPayload(Protocol.HELLO));
        assertEquals(64 * 1024, Protocol.maxPayload(0x7E)); // 未知类型按控制消息算
        assertEquals(Protocol.MAX_PAYLOAD, Protocol.maxPayload(Protocol.VIDEO_DATA));
        try {
            new MessageReader(new HeaderOnlyStream(header(Protocol.AUDIO_DATA, 256 * 1024 + 1, 0))).read();
            fail("音频块超过 256KB 应被拒绝");
        } catch (MessageReader.ProtocolException expected) {
            // 预期
        }
    }

    @Test
    public void handshakeLimitIs4Kb() throws Exception {
        HeaderOnlyStream in = new HeaderOnlyStream(header(Protocol.HELLO, 4097, 0));
        try {
            new MessageReader(in).read(Protocol.MAX_HANDSHAKE_PAYLOAD);
            fail("握手阶段超过 4KB 应被拒绝");
        } catch (MessageReader.ProtocolException expected) {
            // 预期
        }
        // 4KB 以内正常
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 1000; i++) name.append('a');
        new MessageWriter(bos).write(Message.kv(Protocol.HELLO, new KeyValues().put("proto", 1).put("name", name.toString())));
        Message m = new MessageReader(new java.io.ByteArrayInputStream(bos.toByteArray())).read(Protocol.MAX_HANDSHAKE_PAYLOAD);
        assertEquals(Protocol.HELLO, m.type);
    }
}
