package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.DiscoveryQr;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** 令牌登记（有效期、存盘）和「扫码添加」提示；握手里可选的 qrToken。 */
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
        s.issued("AAAA2222", 0, WALL);
        assertNull(s.notice(0));
        assertTrue(s.onHello("AAAA2222", "iQOO 12", 1000, WALL));
        assertEquals("iQOO 12", s.notice(1000));
        assertEquals("iQOO 12", s.notice(1000 + DiscoveryScans.NOTICE_MS - 1));
        assertNull(s.notice(1000 + DiscoveryScans.NOTICE_MS));
    }

    @Test
    public void unknownOrMissingTokenOnlyLogs() {
        s.issued("AAAA2222", 0, WALL);
        assertFalse(s.onHello(null, "手机A", 1000, WALL));
        assertFalse(s.onHello("ZZZZ9999", "手机A", 1000, WALL));
        assertNull(s.notice(1000));
    }

    /** 手机保证扫码后 24 小时内都带着令牌；扫的时候码可能已经显示了 3 分钟。 */
    @Test
    public void tokenStaysValidForADayAfterScanning() {
        s.issued("AAAA2222", 0, WALL);
        long scan = DiscoveryQr.REFRESH_MS;
        assertTrue(s.onHello("AAAA2222", "手机A", scan + DAY, WALL + scan + DAY));
        assertFalse(s.onHello("AAAA2222", "手机A", DiscoveryScans.TOKEN_TTL_MS + 1, WALL + DiscoveryScans.TOKEN_TTL_MS + 1));
    }

    /** 一整天亮着、3 分钟换一次，最早那个码也还认得。 */
    @Test
    public void wholeDayOfCodesFits() {
        long end = 0;
        for (int i = 0; end < DAY + DiscoveryQr.REFRESH_MS; i++, end += DiscoveryQr.REFRESH_MS) {
            s.issued("TOKEN" + i, end, WALL + end);
        }
        assertTrue(s.onHello("TOKEN0", "手机A", DAY, WALL + DAY));
    }

    @Test
    public void tokensSurviveReceiverRestart() {
        TextStorage disk = new TextStorage.Memory();
        s.attach(disk);
        s.issued("AAAA2222", 5_000_000, WALL);
        restart(disk);
        // 重启后单调时钟从头来，按系统时间算
        assertTrue(s.onHello("AAAA2222", "手机A", 10, WALL + DAY));
        assertFalse("系统时间没校准时不认", s.onHello("AAAA2222", "手机A", 10, 1000));
        s.issued("BBBB2222", 20, 1000);
        assertTrue("没校时期间换码不会丢掉旧的", s.onHello("AAAA2222", "手机A", 30, WALL + DAY));
        assertFalse(s.onHello("AAAA2222", "手机A", 40, WALL + DiscoveryScans.TOKEN_TTL_MS + 1));
        assertFalse("时间倒回去也不认", s.onHello("AAAA2222", "手机A", 40, WALL - 1));
    }

    @Test
    public void tokenIssuedBeforeClockWasSetWorksOnlyInThisRun() {
        TextStorage disk = new TextStorage.Memory();
        s.attach(disk);
        s.issued("AAAA2222", 100, 1000);
        assertTrue(s.onHello("AAAA2222", "手机A", 200, WALL));
        restart(disk);
        assertFalse(s.onHello("AAAA2222", "手机A", 10, WALL));
    }

    @Test
    public void forgetVoidsEveryCode() {
        TextStorage disk = new TextStorage.Memory();
        s.attach(disk);
        s.issued("AAAA2222", 0, WALL);
        s.forgetTokens();
        assertFalse(s.onHello("AAAA2222", "手机A", 10, WALL));
        restart(disk);
        assertFalse(s.onHello("AAAA2222", "手机A", 10, WALL));
    }

    private void restart(TextStorage disk) {
        s.reset();
        s.attach(disk);
    }

    private static final long WALL = 1_800_000_000_000L;
    private static final long DAY = 24L * 3600 * 1000;

    @Test
    public void emptyNameStillNotices() {
        s.issued("AAAA2222", 0, WALL);
        s.onHello("AAAA2222", null, 0, WALL);
        assertEquals("", s.notice(10));
    }

    /** 真走一遍握手：HELLO 带 qrToken 能被读到；不带的老手机照常握手。 */
    @Test(timeout = 20000)
    public void helloWithQrTokenReachesScans() throws Exception {
        s.issued("ABCD2345", 0, WALL);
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
