package com.jinyule.mirror.receiver;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;

/**
 * 握手阶段的绝对截止时间（DESIGN 第 7 节"27183 端口的防护"）：每次读之前把 socket 的读超时设成剩余时间，
 * 过了截止就抛 {@link SocketTimeoutException}。对端每隔几秒滴 1 字节也占不住握手线程。
 * 握手完成后 {@link #disarm(int)}，之后按会话的读超时透传。
 */
final class DeadlineInputStream extends FilterInputStream {
    private final Socket socket;
    private volatile long deadlineMs;

    DeadlineInputStream(Socket socket, InputStream in, long deadlineMs) {
        super(in);
        this.socket = socket;
        this.deadlineMs = deadlineMs;
    }

    /** 取消截止，读超时改成 readTimeoutMs。 */
    void disarm(int readTimeoutMs) throws IOException {
        deadlineMs = 0;
        socket.setSoTimeout(readTimeoutMs);
    }

    private void arm() throws IOException {
        long d = deadlineMs;
        if (d == 0) return;
        long left = d - System.currentTimeMillis();
        if (left <= 0) throw new SocketTimeoutException("握手超过截止时间");
        socket.setSoTimeout((int) Math.max(1, left));
    }

    @Override
    public int read() throws IOException {
        arm();
        return super.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        arm();
        return super.read(b, off, len);
    }

    @Override
    public long skip(long n) throws IOException {
        arm();
        return super.skip(n);
    }
}
