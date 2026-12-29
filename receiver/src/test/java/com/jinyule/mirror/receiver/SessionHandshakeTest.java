package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** 握手防护（M1）：绝对截止时间、握手阶段 4KB 上限。 */
public class SessionHandshakeTest {
    private ServerSocket server;
    private Socket client;

    @Before
    public void setUp() throws IOException {
        server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
    }

    @After
    public void tearDown() throws IOException {
        if (client != null) client.close();
        server.close();
    }

    /** 在后台线程里接受连接并握手，返回握手抛出的异常（成功时为 null）和耗时。 */
    private Thread handshakeInBackground(final AtomicReference<Throwable> error, final long[] elapsedMs) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long t0 = System.currentTimeMillis();
                try {
                    Socket s = server.accept();
                    Session session = new Session(s);
                    session.readHello();
                } catch (Throwable e) {
                    error.set(e);
                }
                elapsedMs[0] = System.currentTimeMillis() - t0;
            }
        });
        t.start();
        return t;
    }

    @Test(timeout = 20000)
    public void slowDripIsCutAtAbsoluteDeadline() throws Exception {
        AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        long[] elapsed = new long[1];
        Thread t = handshakeInBackground(error, elapsed);
        client = new Socket("127.0.0.1", server.getLocalPort());
        OutputStream out = client.getOutputStream();
        out.write(Protocol.PREAMBLE);
        out.flush();
        // 每 0.8 秒滴 1 字节：单次 read 永远不超时，但总时长要在 5 秒截止
        byte[] hdr = new byte[Protocol.HEADER_SIZE];
        hdr[0] = Protocol.HELLO;
        hdr[7] = 100;
        try {
            for (int i = 0; i < hdr.length && t.isAlive(); i++) {
                out.write(hdr[i]);
                out.flush();
                Thread.sleep(800);
            }
        } catch (IOException closedByServer) {
            // 服务端关了连接，正是预期
        }
        t.join(3000);
        assertFalse("握手线程应在截止后结束", t.isAlive());
        assertNotNull("应因超时失败", error.get());
        assertTrue("耗时 " + elapsed[0] + "ms，应约 5 秒", elapsed[0] < Session.HANDSHAKE_DEADLINE_MS + 1500);
    }

    @Test(timeout = 10000)
    public void helloOver4KbRejected() throws Exception {
        AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        long[] elapsed = new long[1];
        Thread t = handshakeInBackground(error, elapsed);
        client = new Socket("127.0.0.1", server.getLocalPort());
        MessageWriter w = new MessageWriter(client.getOutputStream());
        w.writePreamble();
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 5000; i++) big.append('x');
        w.write(Message.kv(Protocol.HELLO, new KeyValues().put("proto", 1).put("name", big.toString())));
        t.join(5000);
        assertTrue("HELLO 超过 4KB 应被拒绝，实际 " + error.get(),
                error.get() instanceof MessageReader.ProtocolException);
    }

    @Test(timeout = 10000)
    public void normalHelloParsed() throws Exception {
        final AtomicReference<Session> got = new AtomicReference<Session>();
        final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Session session = new Session(server.accept());
                    session.readHello();
                    got.set(session);
                } catch (Throwable e) {
                    error.set(e);
                }
            }
        });
        t.start();
        client = new Socket("127.0.0.1", server.getLocalPort());
        MessageWriter w = new MessageWriter(client.getOutputStream());
        w.writePreamble();
        w.write(Message.kv(Protocol.HELLO, new KeyValues().put("proto", 1).put("id", "abc-123")
                .put("name", "测试手机").put("mode", Protocol.MODE_QUALITY).put("fit", Protocol.FIT_COVER)));
        t.join(5000);
        assertNull(error.get());
        Session s = got.get();
        assertEquals("abc-123", s.deviceId);
        assertEquals("测试手机", s.senderName);
        assertEquals(Protocol.MODE_QUALITY, s.mode());
        assertEquals(Protocol.FIT_COVER, s.fit());
    }

    /** P8「取消请求」：新连接的第一条是 BYE（带 id），握手读到后标成取消请求，不当协议错误。 */
    @Test(timeout = 10000)
    public void firstMessageByeIsCancelRequest() throws Exception {
        final AtomicReference<Session> got = new AtomicReference<Session>();
        final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Session session = new Session(server.accept());
                    session.readHello();
                    got.set(session);
                } catch (Throwable e) {
                    error.set(e);
                }
            }
        });
        t.start();
        client = new Socket("127.0.0.1", server.getLocalPort());
        MessageWriter w = new MessageWriter(client.getOutputStream());
        w.writePreamble();
        w.write(Message.kv(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_USER).put("id", "phoneB")));
        t.join(5000);
        assertNull(error.get());
        assertTrue(got.get().isCancelRequest());
        assertEquals("phoneB", got.get().deviceId);
    }

    @Test(timeout = 10000)
    public void taggedHelloAtHandshakeLimitAndSameSocketBye() throws Exception {
        String id = "0123456789abcdef0123456789abcdef";
        for (String tag : new String[]{null, id, "bad", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}) {
            try (Socket phone = new Socket("127.0.0.1", server.getLocalPort());
                 Socket tv = server.accept()) {
                phone.setTcpNoDelay(true);
                MessageWriter w = new MessageWriter(phone.getOutputStream());
                w.writePreamble();
                KeyValues hello = new KeyValues().put("proto", 1).put("waitId", id).put("name", "");
                char[] name = new char[Protocol.MAX_HANDSHAKE_PAYLOAD - hello.encode().length];
                java.util.Arrays.fill(name, 'x');
                hello.put("name", new String(name));
                assertEquals(4096, hello.encode().length);
                w.write(Message.kv(Protocol.HELLO, hello));
                KeyValues bye = new KeyValues().put("reason", Protocol.BYE_USER);
                if (tag != null) bye.put("waitId", tag);
                w.write(Message.kv(Protocol.BYE, bye));
                Session session = new Session(tv);
                session.readHello();
                assertEquals(id, session.takeoverRequest().waitId);
                assertEquals(tag == null || tag.equals(id), session.byeAlreadySent());
            }
        }
    }

    // ---------------- 二维码配对（DESIGN-qr-pairing §7.2、§7.5） ----------------

    private static final String PASSWORD = "Xy7Qp2Lm9Rt4";
    private static final String QR = "WIFI:T:ADB;S:studio-k3j9x2m7qa;P:" + PASSWORD + ";;";

    /** 握手线程里 readHello(acceptPairQr)，返回 Session 或异常。 */
    private Thread readHelloInBackground(final boolean acceptPairQr, final AtomicReference<Session> got,
                                         final AtomicReference<Throwable> error) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                Session session = null;
                try {
                    session = new Session(server.accept());
                    got.set(session);
                    session.readHello(acceptPairQr);
                } catch (Throwable e) {
                    error.set(e);
                }
            }
        });
        t.start();
        return t;
    }

    /** 新电视：首条 PAIR_QR 记成二维码配对连接，不当协议错误，也不当 HELLO（不填手机名等）。 */
    @Test(timeout = 10000)
    public void firstMessagePairQrIsRecognised() throws Exception {
        AtomicReference<Session> got = new AtomicReference<Session>();
        AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        Thread t = readHelloInBackground(true, got, error);
        client = new Socket("127.0.0.1", server.getLocalPort());
        MessageWriter w = new MessageWriter(client.getOutputStream());
        w.writePreamble();
        w.write(PairQr.show("sid0000a", "phone-a", "iQOO 12", QR, Protocol.PAIR_QR_TTL_MS));
        t.join(5000);
        assertNull(error.get());
        assertTrue(got.get().isPairQr());
        assertFalse(got.get().isCancelRequest());
        assertEquals("", got.get().senderName);
        assertEquals(-1, got.get().proto());
    }

    /**
     * §7.5 老电视（不认识 PAIR_QR，等同 acceptPairQr=false 的路径，和改动前的 readHello 一模一样）：
     * 按「第一条不是 HELLO」抛协议错误；异常信息只有类型名和长度，不含密码。
     */
    @Test(timeout = 10000)
    public void oldTvTreatsPairQrAsProtocolErrorWithoutLeakingPassword() throws Exception {
        AtomicReference<Session> got = new AtomicReference<Session>();
        AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        Thread t = readHelloInBackground(false, got, error);
        client = new Socket("127.0.0.1", server.getLocalPort());
        MessageWriter w = new MessageWriter(client.getOutputStream());
        w.writePreamble();
        w.write(PairQr.show("sid0000a", "phone-a", "iQOO 12", QR, Protocol.PAIR_QR_TTL_MS));
        t.join(5000);
        assertTrue("应按协议错误断开，实际 " + error.get(), error.get() instanceof MessageReader.ProtocolException);
        String msg = error.get().getMessage();
        assertTrue(msg, msg.contains("第一条消息不是 HELLO"));
        assertTrue(msg, msg.contains("PAIR_QR"));
        assertFalse("异常信息（会进日志）不能含密码：" + msg, msg.contains(PASSWORD));
        assertFalse(msg, msg.contains("WIFI:"));
        assertFalse(got.get().isPairQr());
    }

    /**
     * §7.5 老电视的整条握手（同 MirrorService.handleConnection：readHello 抛错 → failHandshake 关连接）：
     * 手机只收到前导，随后连接被关；不进 admit，不拉起播放页（MirrorHub 没有当前会话、也没有在接管的会话）。
     */
    @Test(timeout = 10000)
    public void oldTvClosesPairQrConnectionWithoutStartingPlayer() throws Exception {
        MirrorHub.resetTakeoverForTest();
        final AtomicReference<Throwable> error = new AtomicReference<Throwable>();
        final boolean[] admitted = {false};
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                Socket s = null;
                try {
                    s = server.accept();
                    Session session = new Session(s);
                    session.readHello(false);
                    admitted[0] = true;
                    MirrorHub.admit(session);
                } catch (Throwable e) {
                    error.set(e);
                } finally {
                    try {
                        if (s != null) s.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        });
        t.start();
        client = new Socket("127.0.0.1", server.getLocalPort());
        client.setSoTimeout(5000);
        MessageWriter w = new MessageWriter(client.getOutputStream());
        MessageReader r = new MessageReader(client.getInputStream());
        w.writePreamble();
        w.write(PairQr.show("sid0000a", "phone-a", "iQOO 12", QR, Protocol.PAIR_QR_TTL_MS));
        r.readPreamble();
        Message reply;
        try {
            reply = r.read();
        } catch (java.net.SocketException reset) {
            reply = null;
        }
        assertNull("老电视不回任何消息（没有 HELLO_ACK、没有 PAIR_QR_STATE），直接关", reply);
        t.join(5000);
        assertTrue(error.get() instanceof MessageReader.ProtocolException);
        assertFalse("不进 admit", admitted[0]);
        assertNull("不拉起播放页：没有当前会话", MirrorHub.current());
    }

    /** HELLO_ACK 带 pairQr=1（能显示二维码的电视）；不能显示时不带。 */
    @Test
    public void ackCarriesPairQrCapability() throws Exception {
        client = new Socket("127.0.0.1", server.getLocalPort());
        Socket a = server.accept();
        Session s = new Session(a);
        KeyValues on = s.ackFields(new TvIdentity("电视", "1920x1080", "avc", "tv-1", true));
        assertEquals(1, com.jinyule.mirror.proto.ProtocolFields.pairQrVersion(on));
        KeyValues off = s.ackFields(new TvIdentity("电视", "1920x1080", "avc", "tv-1"));
        assertFalse(off.has(Protocol.KEY_PAIR_QR));
        a.close();
    }
}
