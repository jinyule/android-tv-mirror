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
        /** 只投一个 App 时的来源；投整个屏幕为 null。 */
        volatile MirrorSession.VdSource vdSource;

        @Override
        public MirrorSession.VdSource vd() {
            return vdSource;
        }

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
        private volatile Socket last;
        final MirrorSession session;
        /** 报告的已读字节数卡住不动：手机看到的就是积压越来越大。 */
        volatile boolean stuck;

        Rig() throws IOException {
            this(1080);
        }

        Rig(int resolution) throws IOException {
            server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
            daemon(() -> {
                while (true) {
                    Socket s;
                    try {
                        s = server.accept();
                    } catch (IOException e) {
                        return;
                    }
                    last = s;
                    daemon(() -> serve(s));
                }
            });
            session = new MirrorSession(env, Target.of("X", "127.0.0.1", server.getLocalPort()), Protocol.MODE_QUALITY,
                    Protocol.FIT_CONTAIN, resolution, true, new SwitchLoopbackTest.Recorder());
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

        /** 断一次线，手机自己重连。 */
        void drop() throws IOException {
            last.close();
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

    // ---------------- 接线（DAY4-review-tips M2） ----------------

    /** 换电视途中：画面黑、有声音也不说；换完（取消）以后照常。 */
    @Test
    public void nothingIsSaidWhileSwitchingTv() throws Exception {
        env.playing = true;
        rig.start();
        // 只接受连接、从不应答的另一台：一直停在切换中
        try (ServerSocket silent = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            session.switchTo(Target.of("Y", "127.0.0.1", silent.getLocalPort()));
            await("开始切换", () -> session.status().switching != null);
            rig.goBlack();
            Thread.sleep(1_000); // 会话里约 10 秒，平时 5 秒就说了
            assertTrue("前提：还在切换", session.status().switching != null);
            assertEquals(CastTips.Kind.NONE, session.tip().kind);
            session.cancelSwitch();
            await("取消以后", () -> session.tip().kind == CastTips.Kind.BLACK);
        }
    }

    /** 只投一个 App 有自己的说明。 */
    @Test
    public void singleAppIsNotJudgedBlack() throws Exception {
        env.playing = true;
        rig.start();
        env.vdSource = new SwitchLoopbackTest.FakeVd(new java.util.concurrent.CopyOnWriteArrayList<>());
        rig.goBlack();
        Thread.sleep(2_000);
        assertEquals(CastTips.Kind.NONE, session.tip().kind);
        env.vdSource = null;
        await("前提：整个屏幕时会说", () -> session.tip().kind == CastTips.Kind.BLACK);
    }

    /** 系统说没有媒体在播，但采到的声音听得见：也算有声音。 */
    @Test
    public void capturedSoundCounts() throws Exception {
        env.audioPermission = true;
        SwitchLoopbackTest.FakeCapture cap = new SwitchLoopbackTest.FakeCapture();
        env.nextCapture = cap;
        rig.start();
        await("接上声音", () -> cap.sink != null);
        rig.goBlack();
        Thread.sleep(1_000);
        assertEquals("前提：没有声音不说", CastTips.Kind.NONE, session.tip().kind);
        byte[] loud = new byte[AudioPipeline.BLOCK_BYTES];
        loud[1] = 0x20;
        await("采到声音", () -> {
            AudioPipeline.Sink s = cap.sink;
            if (s != null) s.onAudio(loud, Protocol.nowUs());
            return session.tip().kind == CastTips.Kind.BLACK;
        });
    }

    @Test
    public void alreadyAt720IsNotAskedToUse720() throws Exception {
        rig.close();
        rig = new Rig(720);
        rig.stuck = true;
        rig.start();
        await("网络确实慢", () -> rig.session.stats().slow);
        Thread.sleep(500);
        assertEquals(CastTips.Kind.NONE, rig.session.tip().kind);
    }

    /** 断线重连以后重新等 15 秒，断线前攒下的不算。 */
    @Test
    public void warmupStartsOverAfterReconnect() throws Exception {
        rig.stuck = true;
        rig.start();
        long connectedAt = env.nowMs();
        await("攒了几秒", () -> env.nowMs() - connectedAt >= 21_000);
        assertEquals("前提：还没说", CastTips.Kind.NONE, session.tip().kind);
        rig.drop();
        await("重连上", () -> rig.accepted.get() == 2 && session.phase() == SessionStatus.Phase.CONNECTED);
        long again = env.nowMs();
        await("后来还是慢", () -> session.tip().kind == CastTips.Kind.SLOW);
        long waited = env.nowMs() - again;
        assertTrue("重连后 " + waited + " ms 就说了", waited >= SlowNetJudge.WARMUP_MS);
    }

    /** 画面设置里一选就变，不等控制线程换完（n1）。 */
    @Test
    public void chosenResolutionShowsAtOnce() throws Exception {
        rig.start();
        for (int i = 0; i < 40; i++) {
            int r = i % 2 == 0 ? 720 : 1080;
            session.setResolution(r);
            assertEquals(r, session.shownResolution());
        }
        await("真的换完", () -> session.resolution() == 1080);
        assertEquals(1080, session.shownResolution());
    }
}
