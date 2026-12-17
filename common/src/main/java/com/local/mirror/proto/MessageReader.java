package com.local.mirror.proto;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/** 从输入流读取消息。非线程安全，只应在一个读线程里使用。 */
public final class MessageReader {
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

    /** 读一条消息；对端正常关闭（消息边界处 EOF）时返回 null。 */
    public Message read() throws IOException {
        int first = in.read();
        if (first < 0) return null;
        header[0] = (byte) first;
        bytesRead++;
        readFully(header, 1, Protocol.HEADER_SIZE - 1);
        int type = header[0] & 0xFF;
        int flags = header[1] & 0xFF;
        long len = ((header[4] & 0xFFL) << 24) | ((header[5] & 0xFFL) << 16)
                | ((header[6] & 0xFFL) << 8) | (header[7] & 0xFFL);
        if (len > Protocol.MAX_PAYLOAD) {
            throw new ProtocolException("负载长度非法: " + len);
        }
        long pts = 0;
        for (int i = 0; i < 8; i++) {
            pts = (pts << 8) | (header[8 + i] & 0xFFL);
        }
        byte[] payload = new byte[(int) len];
        readFully(payload, 0, payload.length);
        return new Message(type, flags, pts, payload, 0, payload.length);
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
