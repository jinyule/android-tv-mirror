package com.local.mirror.receiver;

import static org.junit.Assert.*;

import com.local.mirror.proto.DiscoveryQr;
import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Message;
import com.local.mirror.proto.MessageWriter;
import com.local.mirror.proto.Protocol;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** 令牌登记和「扫码添加」提示（协调者规则 3：只区分新旧码、不校验）；握手里可选的 qrToken。 */
public class DiscoveryScansTest {
    private final DiscoveryScans s = DiscoveryScans.get();

    @Before
    public void setUp() {
        s.reset();
    }

    @After
    public void tearDown() {
        s.reset();
    }

    @Test
    public void knownTokenShowsNoticeForFiveSeconds() {
        s.issued("AAAA2222");
        assertNull(s.notice(0));
        assertTrue(s.onHello("AAAA2222", "iQOO 12", 1000));
        assertEquals("iQOO 12", s.notice(1000));
        assertEquals("iQOO 12", s.notice(1000 + DiscoveryScans.NOTICE_MS - 1));
        assertNull(s.notice(1000 + DiscoveryScans.NOTICE_MS));
    }

    @Test
    public void unknownOrMissingTokenOnlyLogs() {
        s.issued("AAAA2222");
        assertFalse(s.onHello(null, "手机A", 1000));
        assertFalse(s.onHello("ZZZZ9999", "手机A", 1000));
        assertNull(s.notice(1000));
    }

    @Test
    public void keepsRecentTokensOnly() {
        for (int i = 0; i < DiscoveryScans.KEEP + 1; i++) s.issued("TOKEN" + i);
        assertFalse("最早的码已经忘了", s.onHello("TOKEN0", "手机A", 1000));
        assertTrue(s.onHello("TOKEN1", "手机A", 1000));
        assertTrue(s.onHello("TOKEN" + DiscoveryScans.KEEP, "手机A", 1000));
    }

    @Test
    public void emptyNameStillNotices() {
        s.issued("AAAA2222");
        s.onHello("AAAA2222", null, 0);
        assertEquals("", s.notice(10));
    }

    /** 真走一遍握手：HELLO 带 qrToken 能被读到；不带的老手机照常握手。 */
    @Test(timeout = 20000)
    public void helloWithQrTokenReachesScans() throws Exception {
        s.issued("ABCD2345");
        assertNull(handshake(new KeyValues().put("proto", 1).put("name", "手机B")));
        // returnDefaultValues：单测里 SystemClock.elapsedRealtime() 是 0
        assertNull(s.notice(0));
        assertNull(handshake(DiscoveryQr.putQrToken(new KeyValues().put("proto", 1).put("name", "手机B"), "ABCD2345")));
        assertEquals("手机B", s.notice(0));
    }

    private static Throwable handshake(KeyValues hello) throws Exception {
        final ServerSocket server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
        final AtomicReference<Throwable> err = new AtomicReference<Throwable>();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Socket sock = server.accept();
                    Session session = new Session(sock);
                    session.readHello();
                    sock.close();
                } catch (Throwable e) {
                    err.set(e);
                }
            }
        });
        t.start();
        try (Socket c = new Socket("127.0.0.1", server.getLocalPort())) {
            MessageWriter w = new MessageWriter(c.getOutputStream());
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO, hello));
            c.getOutputStream().flush();
            t.join(10000);
        } catch (IOException e) {
            t.join(10000);
        } finally {
            server.close();
        }
        assertFalse(t.isAlive());
        return err.get();
    }
}
