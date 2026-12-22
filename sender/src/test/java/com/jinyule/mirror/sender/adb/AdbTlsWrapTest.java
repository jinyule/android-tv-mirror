package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.Provider;

import javax.net.ssl.SSLException;

/** 集成检视 a5：建 TLS 失败时原始连接也要关掉。 */
public class AdbTlsWrapTest {
    /** 记下有没有被关的 socket（不真的连）。 */
    static final class TrackedSocket extends Socket {
        volatile boolean closed;

        @Override
        public synchronized void close() throws IOException {
            closed = true;
            super.close();
        }
    }

    @SuppressWarnings("deprecation")
    private static Provider emptyProvider() {
        return new Provider("镜投测试-空", 1.0, "没有 TLS 实现") {
        };
    }

    @Test
    public void contextFailureClosesThePlainSocket() throws Exception {
        AdbTls tls = new AdbTls(TestTls.CLIENT, TestTls.EXPORTER, emptyProvider());
        TrackedSocket plain = new TrackedSocket();
        try {
            tls.wrap(plain, new InetSocketAddress(InetAddress.getLoopbackAddress(), 5555), true);
            fail("不该成功");
        } catch (SSLException expected) {
        }
        assertTrue(plain.closed);
    }

    @Test
    public void unresolvedTargetClosesThePlainSocket() throws Exception {
        AdbTls tls = TestTls.tls(TestTls.CLIENT);
        TrackedSocket plain = new TrackedSocket();
        try {
            tls.wrap(plain, InetSocketAddress.createUnresolved("example.invalid", 5555), true);
            fail("不该成功");
        } catch (IllegalArgumentException expected) {
        }
        assertTrue(plain.closed);
    }

    @Test
    public void createSocketFailureOnUnconnectedSocketClosesIt() throws Exception {
        AdbTls tls = TestTls.tls(TestTls.CLIENT);
        TrackedSocket plain = new TrackedSocket();
        try {
            // 没连上的 socket：createSocket / 握手会失败
            tls.wrap(plain, new InetSocketAddress(InetAddress.getLoopbackAddress(), 5555), true);
            fail("不该成功");
        } catch (IOException | RuntimeException expected) {
        }
        assertTrue(plain.closed);
    }
}
