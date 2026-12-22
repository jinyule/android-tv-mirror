package com.jinyule.mirror.tools.testreceiver;

import java.io.IOException;
import java.io.InputStream;

/**
 * 计数 + 令牌桶限速的输入流。bytesRead 可在其他线程读取（RECV_REPORT 用）。
 * 限速时数据会积压在内核缓冲和路由器里，正好模拟慢链路。
 */
final class ThrottledInputStream extends InputStream {
    private final InputStream in;
    private volatile long bytesRead;
    /** 每秒允许的字节数，<=0 不限速。 */
    private volatile double rateBytesPerSec;
    private double tokens;
    private long lastRefillNs = System.nanoTime();

    ThrottledInputStream(InputStream in) {
        this.in = in;
    }

    void setRateMbps(double mbps) {
        rateBytesPerSec = mbps <= 0 ? 0 : mbps * 1_000_000 / 8;
    }

    double rateMbps() {
        return rateBytesPerSec * 8 / 1_000_000;
    }

    long bytesRead() {
        return bytesRead;
    }

    @Override
    public int read() throws IOException {
        byte[] b = new byte[1];
        int n = read(b, 0, 1);
        return n < 0 ? -1 : (b[0] & 0xFF);
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        int allowed = acquire(len);
        int n = in.read(b, off, allowed);
        if (n > 0) {
            bytesRead += n;
            if (rateBytesPerSec > 0) tokens -= n;
        }
        return n;
    }

    /** 等到桶里有令牌，返回本次最多可读的字节数。 */
    private int acquire(int want) throws IOException {
        while (true) {
            double rate = rateBytesPerSec;
            if (rate <= 0) {
                tokens = 0;
                lastRefillNs = System.nanoTime();
                return want;
            }
            long now = System.nanoTime();
            double burst = Math.max(4096, rate * 0.02); // 最多 20ms 的突发
            tokens = Math.min(burst, tokens + (now - lastRefillNs) / 1e9 * rate);
            lastRefillNs = now;
            if (tokens >= 1024 || tokens >= want) {
                return (int) Math.max(1, Math.min(want, tokens));
            }
            long sleepNs = (long) ((Math.min(want, 1024) - tokens) / rate * 1e9);
            try {
                Thread.sleep(Math.max(1, sleepNs / 1_000_000), 0);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("限速等待被中断");
            }
        }
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
