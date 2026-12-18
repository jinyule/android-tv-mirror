package com.local.mirror.receiver;

import static org.junit.Assert.*;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Message;
import com.local.mirror.proto.MessageReader;
import com.local.mirror.proto.MessageWriter;
import com.local.mirror.proto.Protocol;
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
}
