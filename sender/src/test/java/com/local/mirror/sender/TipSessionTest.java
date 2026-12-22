package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Message;
import com.local.mirror.proto.MessageReader;
import com.local.mirror.proto.MessageWriter;
import com.local.mirror.proto.Protocol;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** 两种提示接在真的会话和连接上（BEHAVIOR-SPEC 第 53 节）。会话时钟和每秒一次的检查都快 10 倍。 */
public class TipSessionTest {
    private static final int SPEED = 10;

    static final class Env extends SwitchLoopbackTest.FakeEnv {
        volatile boolean playing;
        volatile boolean usable = true;

        @Override
        public long nowMs() {
            return 1_000_000 + (System.nanoTime() - t0) / 1_000_000 * SPEED;
        }

        @Override
        public boolean mediaPlaying() {
            return playing;
        }

        @Override
        public boolean screenUsable() {
            return usable;
        }
    }

    /** 真的会话 + 本机假电视（TipUiTest 也用）。 */
    static final class Rig {
        final Env env = new Env();
        final AtomicInteger accepted = new AtomicInteger();
        private final ServerSocket server;
        final MirrorSession session;
        /** 报告的已读字节数卡住不动：手机看到的就是积压越来越大。 */
        volatile boolean stuck;

        Rig() throws IOException {
            server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
            daemon(() -> {
                while (true) {
                    Socket s;
                    try {
                        s = server.accept();
                    } catch (IOException e) {
                        return;
                    }
                    daemon(() -> serve(s));
                }
            });
            session = new MirrorSession(env, Target.of("X", "127.0.0.1", server.getLocalPort()), Protocol.MODE_QUALITY,
                    Protocol.FIT_CONTAIN, 1080, true, new SwitchLoopbackTest.Recorder());
            session.tipTickMs = MirrorSession.TIP_TICK_MS / SPEED;
        }

        void close() throws IOException {
            session.stopByUser("测试结束");
            env.video.stop();
            server.close();
        }

        private static void daemon(Runnable r) {
            Thread t = new Thread(r, "假电视");
            t.setDaemon(true);
            t.start();
        }

        private void serve(Socket s) {
            try {
                MessageReader r = new MessageReader(s.getInputStream());
                BufferedOutputStream out = new BufferedOutputStream(s.getOutputStream());
                MessageWriter w = new MessageWriter(out);
                r.readPreamble();
                r.read();
                w.writePreamble();
                w.write(Message.kv(Protocol.HELLO_ACK, new KeyValues().put("proto", Protocol.VERSION).put("accepted", 1)
                        .put("name", "X").put("maxFps", 60).put("maxSize", "1920x1080").put("maxBitrate", 20_000_000)));
                out.flush();
                accepted.incrementAndGet();
                daemon(() -> {
                    try {
                        long bytes = 0;
                        while (!s.isClosed()) {
                            Thread.sleep(100);
                            if (!stuck) bytes = r.bytesRead();
                            w.write(Message.kv(Protocol.RECV_REPORT, new KeyValues().put("bytes", bytes)));
                            out.flush();
                        }
                    } catch (IOException | InterruptedException ignored) {
                    }
                });
                while (r.read() != null) {
                    // 丢弃
                }
                s.close();
            } catch (IOException ignored) {
            }
        }

        void start() throws InterruptedException {
            session.start();
            await("连上", () -> session.phase() == SessionStatus.Phase.CONNECTED);
        }

        void goBlack() {
            long since = env.nowMs();
            env.video.blackFor = () -> Math.max(1, env.nowMs() - since);
        }
    }

    private Rig rig;
    private Env env;
    private MirrorSession session;

    @Before
    public void setUp() throws IOException {
        rig = new Rig();
        env = rig.env;
        session = rig.session;
    }

    @After
    public void tearDown() throws IOException {
        rig.close();
    }

    static void await(String what, BooleanSupplier cond) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 25_000;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("等待超时：" + what);
            Thread.sleep(20);
        }
    }

    @Test
    public void blackScreenWithMediaPlaying() throws Exception {
        env.playing = true;
        rig.start();
        rig.goBlack();
        await("提示", () -> session.tip().kind == CastTips.Kind.BLACK);
        assertEquals(CopyTips.BLACK_TITLE, TipsUi.card(session).title);
        session.dismissBlackTip();
        await("关掉", () -> session.tip().kind == CastTips.Kind.NONE);
        assertNull(TipsUi.card(session));
    }

    @Test
    public void lockedScreenOrVirtualDisplayIsNotReported() throws Exception {
        env.playing = true;
        env.usable = false;
        rig.start();
        rig.goBlack();
        Thread.sleep(2_000); // 会话里过了约 20 秒
        assertEquals(CastTips.Kind.NONE, session.tip().kind);
    }

    /** 点「改用 720p」：不断开，换清晰度，说一句，只管这一次。 */
    @Test
    public void slowNetworkThenUse720() throws Exception {
        rig.start();
        assertFalse(session.stats().slow);
        rig.stuck = true;
        await("提示", () -> session.tip().kind == CastTips.Kind.SLOW);
        assertTrue(session.tip().popup);
        assertTrue(session.stats().slow);
        session.answerSlowTip(true);
        await("换成 720p", () -> session.resolution() == 720);
        await("撤掉", () -> session.tip().kind == CastTips.Kind.NONE);
        await("轻提示", () -> session.notice() != null && CopyTips.SNACK_DONE.equals(session.notice().text));
        assertEquals("没有断开重连", 1, rig.accepted.get());
        assertEquals(SessionStatus.Phase.CONNECTED, session.phase());
        // 再点一次（通知还在、点晚了）没有反应
        session.setResolution(1080);
        await("用户换回来", () -> session.resolution() == 1080);
        session.answerSlowTip(true);
        Thread.sleep(300);
        assertEquals(1080, session.resolution());
    }

    @Test
    public void audibleIgnoresNearSilence() {
        byte[] pcm = new byte[1920];
        assertFalse(MirrorSession.audible(pcm));
        pcm[100] = 40;
        assertFalse(MirrorSession.audible(pcm));
        pcm[501] = (byte) 0xF0; // 约 -4096
        assertTrue(MirrorSession.audible(pcm));
    }
}
