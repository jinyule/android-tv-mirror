package com.jinyule.mirror.proto;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/** 从输入流读取消息。非线程安全，只应在一个读线程里使用。 */
public final class MessageReader {
    /** 大消息的初始读缓冲，之后按实际到达的数据倍增。 */
    static final int INITIAL_BUFFER = 64 * 1024;
    private final InputStream in;
    private final byte[] header = new byte[Protocol.HEADER_SIZE];
    private long bytesRead;

    public MessageReader(InputStream in) {
        this.in = in;
    }

    /** 读取并校验对端前导，不符时抛 ProtocolException。 */
    public void readPreamble() throws IOException {
        byte[] p = new byte[Protocol.PREAMBLE.length];
        readFully(p, 0, p.length);
        if (!Arrays.equals(p, Protocol.PREAMBLE)) {
            throw new ProtocolException("前导不匹配");
        }
    }

    /** 读一条消息；对端正常关闭（消息边界处 EOF）时返回 null。负载上限按类型（{@link Protocol#maxPayload}）。 */
    public Message read() throws IOException {
        return read(Integer.MAX_VALUE);
    }

    /**
     * 同 {@link #read()}，但负载上限再收紧到 maxPayload（例如握手阶段用 {@link Protocol#MAX_HANDSHAKE_PAYLOAD}）。
     * 先校验长度再分配；大消息的缓冲随实际到达的数据倍增，对端声明很大却不发数据时不会先占满内存。
     */
    public Message read(int maxPayload) throws IOException {
        int first = in.read();
        if (first < 0) return null;
        header[0] = (byte) first;
        bytesRead++;
        readFully(header, 1, Protocol.HEADER_SIZE - 1);
        int type = header[0] & 0xFF;
        int flags = header[1] & 0xFF;
        long len = ((header[4] & 0xFFL) << 24) | ((header[5] & 0xFFL) << 16)
                | ((header[6] & 0xFFL) << 8) | (header[7] & 0xFFL);
        int limit = Math.min(maxPayload, Protocol.maxPayload(type));
        if (len > limit) {
            throw new ProtocolException(Protocol.typeName(type) + " 负载长度 " + len + " 超过上限 " + limit);
        }
        long pts = 0;
        for (int i = 0; i < 8; i++) {
            pts = (pts << 8) | (header[8 + i] & 0xFFL);
        }
        byte[] payload = readPayload((int) len);
        return new Message(type, flags, pts, payload, 0, payload.length);
    }

    /** 读 len 字节负载：不超过 {@link #INITIAL_BUFFER} 时一次分配，否则边读边扩（每次最多翻倍）。 */
    private byte[] readPayload(int len) throws IOException {
        if (len <= INITIAL_BUFFER) {
            byte[] b = new byte[len];
            readFully(b, 0, len);
            return b;
        }
        byte[] b = new byte[INITIAL_BUFFER];
        int got = 0;
        while (true) {
            readFully(b, got, b.length - got);
            got = b.length;
            if (got == len) return b;
            b = Arrays.copyOf(b, (int) Math.min(len, 2L * got));
        }
    }

    /** 本连接累计读到的字节数（含前导和消息头），用于 RECV_REPORT.bytes。 */
    public long bytesRead() {
        return bytesRead;
    }

    private void readFully(byte[] b, int off, int len) throws IOException {
        while (len > 0) {
            int n = in.read(b, off, len);
            if (n < 0) throw new EOFException("连接在消息中间断开");
            off += n;
            len -= n;
            bytesRead += n;
        }
    }

    /** 协议错误。 */
    public static final class ProtocolException extends IOException {
        public ProtocolException(String msg) {
            super(msg);
        }
    }
}
