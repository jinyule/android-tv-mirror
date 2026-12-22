package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.ClockSync;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * 回环上走一遍二维码配对连接（DESIGN-qr-pairing §7.2、§7.3）：握手线程读到首条 PAIR_QR → 交给 {@link QrPairChannel}
 * → show / shown、hide / hidden、EOF 不撤码、同 sid 重连、replaced、busy、bad、version、PING、首条 hide；日志不含密码。
 */
public class QrPairChannelTest {
    static final String PASSWORD = "Xy7Qp2Lm9Rt4";
    static final String QR = "WIFI:T:ADB;S:studio-k3j9x2m7qa;P:" + PASSWORD + ";;";

    /** 真时钟、真计时器；拉起页面后在另一个线程里模拟 onResume（resumeDelayMs &lt; 0 表示不 resume）。 */
    final class RealEnv implements QrPairHub.Env {
        final ScheduledExecutorService ex = Executors.newSingleThreadScheduledExecutor();
        volatile long resumeDelayMs = 50;
        volatile int launches;

        @Override
        public long nowMs() {
            return System.nanoTime() / 1_000_000L;
        }

        @Override
        public boolean takeoverPromptVisible() {
            return false;
        }

        @Override
        public boolean casting() {
            return false;
        }

        @Override
        public String castingPhoneId() {
            return null;
        }

        @Override
        public boolean launchUi() {
            launches++;
            if (resumeDelayMs >= 0) {
                ex.schedule(new Runnable() {
                    @Override
                    public void run() {
                        hub.uiResumed(page);
                    }
                }, resumeDelayMs, TimeUnit.MILLISECONDS);
            }
            return true;
        }

        @Override
        public QrPairHub.Cancellable schedule(Runnable r, long delayMs) {
            final ScheduledFuture<?> f = ex.schedule(r, delayMs, TimeUnit.MILLISECONDS);
            return new QrPairHub.Cancellable() {
                @Override
                public void cancel() {
                    f.cancel(false);
                }
            };
        }

        @Override
        public void postUi(Runnable r) {
            r.run();
        }
    }

    /** 手机端：连上、交换前导。 */
    static final class Phone {
        final Socket c;
        final MessageReader r;
        final MessageWriter w;

        Phone(int port) throws IOException {
            c = new Socket("127.0.0.1", port);
            c.setSoTimeout(5000);
            w = new MessageWriter(c.getOutputStream());
            r = new MessageReader(c.getInputStream());
            w.writePreamble();
            r.readPreamble();
        }

        PairQr.State state() throws IOException {
            Message m = r.read();
            assertNotNull("应收到 PAIR_QR_STATE，实际连接已关", m);
            assertEquals(Protocol.typeName(m.type), Protocol.PAIR_QR_STATE, m.type);
            PairQr.State st = PairQr.parseState(m.kv());
            assertNotNull(st);
            return st;
        }

        /** 电视关了连接（EOF 或连接被重置）。 */
        void expectClosed() throws IOException {
            try {
                assertNull("电视应关掉连接", r.read());
            } catch (java.net.SocketException reset) {
                // 也算关了
            }
        }
    }

    ServerSocket server;
    RealEnv env;
    QrPairHub hub;
    final Object page = new Object();
    final List<Phone> phones = new ArrayList<Phone>();
    final List<QrPairHub.View> views = new ArrayList<QrPairHub.View>();
    volatile Thread acceptor;

    @Before
    public void setUp() throws IOException {
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        env = new RealEnv();
        hub = new QrPairHub(env);
        hub.setUiListener(new QrPairHub.UiListener() {
            @Override
            public void onQrView(QrPairHub.View v) {
                synchronized (views) {
                    views.add(v);
                }
            }
        });
        // 电视端：和 MirrorService.handleConnection 的二维码分支相同
        acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!server.isClosed()) {
                    try {
                        Socket s = server.accept();
                        Session session = new Session(s);
                        session.readHello(true);
                        if (session.isPairQr() && hub.openChannel()) {
                            session.newPairQrChannel(hub).start();
                        } else {
                            s.close();
                        }
                    } catch (IOException e) {
                        // 服务端关了或握手失败
                    }
                }
            }
        });
        acceptor.start();
    }

    @After
    public void tearDown() throws Exception {
        for (Phone p : phones) p.c.close();
        server.close();
        acceptor.join(2000);
        env.ex.shutdownNow();
    }

    Phone phone() throws IOException {
        Phone p = new Phone(server.getLocalPort());
        phones.add(p);
        return p;
    }

    static Message show(String sid, String id) {
        return PairQr.show(sid, id, "iQOO 12", QR, Protocol.PAIR_QR_TTL_MS);
    }

    /** 等 hub 的页面状态变成 phase。 */
    void awaitPhase(QrPairHub.View.Phase phase) throws InterruptedException {
        long end = System.currentTimeMillis() + 3000;
        while (hub.view().phase != phase && System.currentTimeMillis() < end) Thread.sleep(10);
        assertSame(phase, hub.view().phase);
    }

    @Test(timeout = 15000)
    public void showShownThenHidePairedThenClosed() throws Exception {
        Phone p = phone();
        p.w.write(show("sid0000a", "phone-a"));
        PairQr.State st = p.state();
        assertTrue(st.isShown());
        assertEquals("sid0000a", st.sid);
        assertEquals(300_000L, st.ttlMs);
        assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
        assertEquals("iQOO 12", hub.view().name);
        assertEquals("47 字节（老格式）按纠错 L 起是版本 3", 29, hub.view().matrix.size);
        p.w.write(PairQr.hide("sid0000a", "phone-a", Protocol.PAIR_QR_WHY_PAIRED));
        st = p.state();
        assertTrue(st.isHidden());
        assertEquals(Protocol.PAIR_QR_WHY_PHONE, st.why);
        p.expectClosed();
        assertSame(QrPairHub.View.Phase.PAIRED, hub.view().phase);
    }

    @Test(timeout = 15000)
    public void phoneDisconnectKeepsCodeAndSameSidReconnectResumes() throws Exception {
        // 第 29 轮 N1：手机这边的连接被重置（OriginOS 冻结镜投）→ 码留着；同一 sid 重连上来接着管
        Phone p = phone();
        p.w.write(show("sid0000a", "phone-a"));
        assertTrue(p.state().isShown());
        p.c.setSoLinger(true, 0); // 关时发 RST，和真机上电视收到的 ECONNRESET 一样
        p.c.close();
        Thread.sleep(300);
        assertSame("码还在", QrPairHub.View.Phase.QR, hub.view().phase);
        // 连接数也还回去了：再开两条都行
        assertTrue(hub.openChannel());
        assertTrue(hub.openChannel());
        hub.onPeerClosed(new FakePeerForCount());
        hub.onPeerClosed(new FakePeerForCount());
        Phone again = phone();
        again.w.write(show("sid0000a", "phone-a"));
        PairQr.State st = again.state();
        assertTrue("接着管", st.isShown());
        assertTrue(st.ttlMs <= 300_000L);
        assertEquals("不重新拉起页面", 1, env.launches);
        again.w.write(PairQr.hide("sid0000a", "phone-a", Protocol.PAIR_QR_WHY_PAIRED));
        assertEquals(Protocol.PAIR_QR_WHY_PHONE, again.state().why);
        again.expectClosed();
        awaitPhase(QrPairHub.View.Phase.PAIRED);
    }

    /** 只为把 openChannel 的名额还回去。 */
    static final class FakePeerForCount implements QrPairHub.Peer {
        @Override
        public void send(Message m) {
        }

        @Override
        public void close() {
        }
    }

    @Test(timeout = 15000)
    public void samePhoneNewConnectionReplaces() throws Exception {
        Phone p1 = phone();
        p1.w.write(show("sid0000a", "phone-a"));
        assertTrue(p1.state().isShown());
        Phone p2 = phone();
        p2.w.write(show("sid0000b", "phone-a"));
        PairQr.State old = p1.state();
        assertTrue(old.isHidden());
        assertEquals(Protocol.PAIR_QR_WHY_REPLACED, old.why);
        assertEquals("sid0000a", old.sid);
        p1.expectClosed();
        PairQr.State st = p2.state();
        assertTrue(st.isShown());
        assertEquals("sid0000b", hub.view().sid);
    }

    @Test(timeout = 15000)
    public void otherPhoneRefusedBusy() throws Exception {
        Phone a = phone();
        a.w.write(show("sid0000a", "phone-a"));
        assertTrue(a.state().isShown());
        Phone b = phone();
        b.w.write(show("sid0000b", "phone-b"));
        PairQr.State st = b.state();
        assertTrue(st.isRefused());
        assertEquals(Protocol.PAIR_QR_WHY_BUSY, st.why);
        assertEquals("sid0000b", st.sid);
        b.expectClosed();
        assertEquals("sid0000a", hub.view().sid);
    }

    @Test(timeout = 15000)
    public void badFieldsAndVersion() throws Exception {
        Phone p = phone();
        p.w.write(Message.kv(Protocol.PAIR_QR, new KeyValues().put("v", 1).put("op", "show").put("sid", "sid0000a")
                .put("id", "x").put("qr", "not a qr").put("ttlMs", 1000)));
        PairQr.State st = p.state();
        assertEquals(Protocol.PAIR_QR_WHY_BAD, st.why);
        p.expectClosed();

        p = phone();
        p.w.write(Message.kv(Protocol.PAIR_QR, new KeyValues().put("v", 2).put("op", "show").put("sid", "sid0000a")));
        assertEquals(Protocol.PAIR_QR_WHY_VERSION, p.state().why);
        p.expectClosed();

        p = phone();
        p.w.write(Message.kv(Protocol.PAIR_QR, new KeyValues().put("v", 1).put("op", "blink").put("sid", "BAD SID")));
        st = p.state();
        assertEquals(Protocol.PAIR_QR_WHY_BAD, st.why);
        assertEquals("不合法的 sid 回空串", "", st.sid);
        p.expectClosed();
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
        assertEquals(0, env.launches);
    }

    @Test(timeout = 15000)
    public void pingPongAndUnknownTypesIgnored() throws Exception {
        Phone p = phone();
        p.w.write(show("sid0000a", "phone-a"));
        assertTrue(p.state().isShown());
        p.w.write(Message.kv(Protocol.MODE, new KeyValues().put("mode", "quality")));
        p.w.write(new Message(Protocol.PING, 0, 12345L, null));
        Message pong = p.r.read();
        assertEquals(Protocol.PONG, pong.type);
        assertEquals(12345L, pong.ptsUs);
        assertEquals(2, ClockSync.parsePong(pong).length);
        assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
    }

    @Test(timeout = 15000)
    public void byeClosesAndHides() throws Exception {
        Phone p = phone();
        p.w.write(show("sid0000a", "phone-a"));
        assertTrue(p.state().isShown());
        p.w.write(Message.kv(Protocol.BYE, new KeyValues().put("reason", "user")));
        p.expectClosed();
        awaitPhase(QrPairHub.View.Phase.NONE);
    }

    @Test(timeout = 15000)
    public void firstMessageHideOnNewConnection() throws Exception {
        Phone a = phone();
        a.w.write(show("sid0000a", "phone-a"));
        assertTrue(a.state().isShown());
        // 手机重启后补发：新连接首条就是 hide
        Phone again = phone();
        again.w.write(PairQr.hide("sid0000a", "phone-a", Protocol.PAIR_QR_WHY_CANCEL));
        assertEquals(Protocol.PAIR_QR_WHY_PHONE, again.state().why);
        again.expectClosed();
        assertEquals(Protocol.PAIR_QR_WHY_PHONE, a.state().why);
        a.expectClosed();
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
        // sid 不认识：hidden gone
        Phone late = phone();
        late.w.write(PairQr.hide("sid0000a", "phone-a", Protocol.PAIR_QR_WHY_TIMEOUT));
        assertEquals(Protocol.PAIR_QR_WHY_GONE, late.state().why);
        late.expectClosed();
    }

    @Test(timeout = 15000)
    public void pageNeverShowsRefusesError() throws Exception {
        env.resumeDelayMs = -1;
        Phone p = phone();
        p.w.write(show("sid0000a", "phone-a"));
        PairQr.State st = p.state();
        assertTrue(st.isRefused());
        assertEquals(Protocol.PAIR_QR_WHY_ERROR, st.why);
        p.expectClosed();
    }

    @Test
    public void readTimeoutCoversTtl() {
        assertEquals(300_000 + 2000 + 5000, QrPairChannel.readTimeoutMs(Protocol.PAIR_QR_TTL_MS));
        assertEquals(30_000 + 7000, QrPairChannel.readTimeoutMs(1));
        assertTrue(QrPairChannel.IDLE_READ_TIMEOUT_MS >= 5000);
    }

    /**
     * §7.4「日志不记 qr」：二维码相关代码里每一处 Log 调用都不直接拼 KV / qr；记 KV 只能经 PairQr.redact。
     * （android.util.Log 在 JVM 单测里是桩，抓不到输出，所以按源码查。）
     */
    @Test
    public void logsNeverContainQr() throws Exception {
        File dir = new File("src/main/java/com/jinyule/mirror/receiver");
        Pattern log = Pattern.compile("Log\\.[viwde]\\((.*)\\);");
        for (String name : new String[] {"QrPairChannel.java", "QrPairHub.java", "QrPairEnv.java", "QrMatrix.java"}) {
            String src = new String(Files.readAllBytes(new File(dir, name).toPath()), StandardCharsets.UTF_8);
            Matcher m = log.matcher(src);
            while (m.find()) {
                String args = m.group(1).replace("PairQr.redact(kv)", "");
                assertFalse(name + "：" + m.group(), args.matches(".*\\bkv\\b.*"));
                assertFalse(name + "：" + m.group(), args.contains(".qr") || args.contains("matrix"));
            }
        }
        String session = new String(Files.readAllBytes(new File(dir, "Session.java").toPath()), StandardCharsets.UTF_8);
        int i = session.indexOf("二维码配对连接 ");
        assertTrue(i > 0);
        String line = session.substring(i, session.indexOf('\n', i));
        assertTrue(line, line.contains("PairQr.redact("));
        // Show.toString 已打码（hub 记的是它）
        String s = PairQr.parseShow(show("sid0000a", "phone-a").kv()).toString();
        assertFalse(s.contains(PASSWORD));
    }
}
