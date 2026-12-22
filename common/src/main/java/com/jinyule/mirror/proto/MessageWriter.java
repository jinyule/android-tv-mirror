package com.jinyule.mirror.proto;

import java.io.IOException;
import java.io.OutputStream;

/**
 * 把消息写到输出流。线程安全：多个线程可同时调用 write，单条消息不会被拆散。
 * 注意：TCP 写成功不代表对端已收到（中间路由器会缓存），拥塞控制要看 RECV_REPORT。
 */
public final class MessageWriter {
    private final OutputStream out;
    private final byte[] header = new byte[Protocol.HEADER_SIZE];
    private long bytesWritten;

    public MessageWriter(OutputStream out) {
        this.out = out;
    }

    public synchronized void writePreamble() throws IOException {
        out.write(Protocol.PREAMBLE);
        out.flush();
        bytesWritten += Protocol.PREAMBLE.length;
    }

    public synchronized void write(Message m) throws IOException {
        encodeHeader(m.type, m.flags, m.length, m.ptsUs, header);
        out.write(header);
        if (m.length > 0) out.write(m.payload, m.offset, m.length);
        out.flush();
        bytesWritten += m.wireSize();
    }

    /** 本连接累计写出的字节数（含前导和消息头）。 */
    public synchronized long bytesWritten() {
        return bytesWritten;
    }

    static void encodeHeader(int type, int flags, int length, long ptsUs, byte[] h) {
        h[0] = (byte) type;
        h[1] = (byte) flags;
        h[2] = 0;
        h[3] = 0;
        h[4] = (byte) (length >>> 24);
        h[5] = (byte) (length >>> 16);
        h[6] = (byte) (length >>> 8);
        h[7] = (byte) length;
        for (int i = 0; i < 8; i++) {
            h[8 + i] = (byte) (ptsUs >>> (56 - 8 * i));
        }
    }
}
