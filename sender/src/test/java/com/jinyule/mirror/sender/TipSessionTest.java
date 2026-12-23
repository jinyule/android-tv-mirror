package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.TvTip;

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
        /** 记成以后默认的模式；没记过为 null。 */
        volatile String savedMode;

        @Override
        public void saveMode(String mode) {
            savedMode = mode;
        }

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
        /** 电视说自己认得黑屏说明（第 60 节）；false = 老电视。 */
        volatile boolean knowsTvTip = true;
        /** 握手里报的播放方式（vo / codec）；null = 老电视，不报。 */
        volatile String pipeline;
        /** 电视收到的黑屏说明，按「第几次连接:代号」记，重说的也记。 */
        final java.util.List<String> tvTips = new java.util.concurrent.CopyOnWriteArrayList<>();

        /** 电视收到的换模式。 */
        final java.util.List<String> modes = new java.util.concurrent.CopyOnWriteArrayList<>();
        private volatile MessageWriter writer;
        private volatile BufferedOutputStream writerOut;

        /** 遥控器上换模式。 */
        void remoteMode(String mode) throws IOException {
            synchronized (writeLock) {
                writer.write(Message.kv(Protocol.MODE, new KeyValues().put("mode", mode)));
                writerOut.flush();
            }
        }

        private final Object writeLock = new Object();

        /** 第 n 次连接上收到的，去掉连着重复的。 */
        String told(int n) {
            StringBuilder b = new StringBuilder();
            String last = "";
            for (String t : tvTips) {
                if (!t.startsWith(n + ":") || t.equals(last)) continue;
                last = t;
                b.append(t.substring(t.indexOf(':') + 1)).append(' ');
            }
            return b.toString().trim();
        }

        Rig() throws IOException {
            this(1080);
        }

        Rig(int resolution) throws IOException {
            this(resolution, Protocol.MODE_QUALITY);
        }

        Rig(int resolution, String mode) throws IOException {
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
            session = new MirrorSession(env, Target.of("X", "127.0.0.1", server.getLocalPort()), mode,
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
                KeyValues ack = new KeyValues().put("proto", Protocol.VERSION).put("accepted", 1)
                        .put("name", "X").put("maxFps", 60).put("maxSize", "1920x1080").put("maxBitrate", 20_000_000);
                if (knowsTvTip) TvTip.putSupport(ack);
                if (pipeline != null) ack.put(Protocol.KEY_PIPELINE, pipeline);
                w.write(Message.kv(Protocol.HELLO_ACK, ack));
                out.flush();
                writer = w;
                writerOut = out;
                int n = accepted.incrementAndGet();
                daemon(() -> {
                    try {
                        long bytes = 0;
                        while (!s.isClosed()) {
                            Thread.sleep(100);
                            if (!stuck) bytes = r.bytesRead();
                            synchronized (writeLock) {
                                w.write(Message.kv(Protocol.RECV_REPORT, new KeyValues().put("bytes", bytes)));
                                out.flush();
                            }
                        }
                    } catch (IOException | InterruptedException ignored) {
                    }
                });
                for (Message m; (m = r.read()) != null; ) {
                    if (m.type == Protocol.MODE) modes.add(m.kv().get("mode", "?"));
                    if (m.type == Protocol.TV_TIP) tvTips.add(n + ":" + m.kv().get(TvTip.KEY, "?"));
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
        await("提示", () -> session.tip().kind == CastTips.Kind.SLOW_720);
        assertTrue(session.tip().popup);
        assertTrue(session.stats().slow);
        session.answerSlowTip(CastTips.Kind.SLOW_720, true);
        await("换成 720p", () -> session.resolution() == 720);
        await("撤掉", () -> session.tip().kind == CastTips.Kind.NONE);
        await("轻提示", () -> session.notice() != null && CopyTips.SNACK_DONE_720.equals(session.notice().text));
        assertEquals("没有断开重连", 1, rig.accepted.get());
        assertEquals(SessionStatus.Phase.CONNECTED, session.phase());
        // 再点一次（通知还在、点晚了）没有反应
        session.setResolution(1080);
        await("用户换回来", () -> session.resolution() == 1080);
        session.answerSlowTip(CastTips.Kind.SLOW_720, true);
        Thread.sleep(300);
        assertEquals(1080, session.resolution());
    }

    private void useLowLatency(int resolution) throws Exception {
        rig.close();
        rig = new Rig(resolution, Protocol.MODE_LOW_LATENCY);
        env = rig.env;
        session = rig.session;
        rig.stuck = true;
        rig.start();
        await("劝观影", () -> session.tip().kind == CastTips.Kind.SLOW_QUALITY);
        assertTrue(session.tip().popup);
    }

    /** 点「改用观影」：不断开、不记成默认；还是慢再劝 720p。 */
    @Test
    public void lowLatencyThenQualityThen720() throws Exception {
        useLowLatency(1080);
        session.answerSlowTip(CastTips.Kind.SLOW_QUALITY, true);
        await("换成观影", () -> Protocol.MODE_QUALITY.equals(session.mode()));
        await("撤掉", () -> session.tip().kind == CastTips.Kind.NONE);
        await("告诉电视", () -> rig.modes.contains(Protocol.MODE_QUALITY));
        await("轻提示", () -> session.notice() != null && CopyTips.SNACK_DONE_QUALITY.equals(session.notice().text));
        assertNull("只管这次投屏", env.savedMode);
        assertEquals("清晰度不动", 1080, session.resolution());
        await("还是慢", () -> session.tip().kind == CastTips.Kind.SLOW_720);
        assertEquals("没有断开重连", 1, rig.accepted.get());
        // 画面设置、模式那一栏自己换的照旧记住
        session.setMode(Protocol.MODE_LOW_LATENCY);
        await("自己换的记住", () -> Protocol.MODE_LOW_LATENCY.equals(env.savedMode));
        await("720p 那张收起", () -> session.tip().kind == CastTips.Kind.NONE);
    }

    /** 720p 下跟手也劝观影；点「不用」什么都不变，以后不再问。 */
    @Test
    public void lowLatencyAt720IsAskedAndNoMeansNo() throws Exception {
        useLowLatency(720);
        session.answerSlowTip(CastTips.Kind.SLOW_QUALITY, false);
        await("撤掉", () -> session.tip().kind == CastTips.Kind.NONE);
        await("轻提示", () -> session.notice() != null && CopyTips.SNACK_NO.equals(session.notice().text));
        assertEquals(Protocol.MODE_LOW_LATENCY, session.mode());
        assertTrue(rig.modes.isEmpty());
        Thread.sleep(2_500); // 会话里约 25 秒，一直慢
        assertEquals(CastTips.Kind.NONE, session.tip().kind);
    }

    /** 刚换成跟手，提示还没跟上就点了「改用 720p」：不换，也不说「已改用」，只收起。 */
    @Test
    public void staleAdviceIsNotFollowed() throws Exception {
        rig.start();
        rig.stuck = true;
        await("劝 720p", () -> session.tip().kind == CastTips.Kind.SLOW_720);
        assertTrue(session.slowTipFits(CastTips.Kind.SLOW_720));
        session.setMode(Protocol.MODE_LOW_LATENCY);
        session.answerSlowTip(CastTips.Kind.SLOW_720, true);
        await("换成跟手", () -> Protocol.MODE_LOW_LATENCY.equals(session.mode()));
        assertFalse(session.slowTipFits(CastTips.Kind.SLOW_720));
        await("收起", () -> session.tip().kind == CastTips.Kind.NONE);
        Thread.sleep(200);
        assertEquals(1080, session.resolution());
        assertNull(session.notice());
    }

    /** 没人答，网络好了：卡片自己收起，通知跟着撤（见 TipUiTest）。 */
    @Test
    public void unansweredTipGoesAway() throws Exception {
        rig.start();
        rig.stuck = true;
        await("劝 720p", () -> session.tip().kind == CastTips.Kind.SLOW_720);
        rig.stuck = false;
        await("自己收起", () -> session.tip().kind == CastTips.Kind.NONE);
        assertNull(session.notice());
        assertEquals(1080, session.resolution());
    }

    /** 遥控器先换成了观影：卡片收起；这时再点通知上的「改用观影」没有反应。 */
    @Test
    public void remoteSwitchedFirst() throws Exception {
        useLowLatency(720);
        rig.remoteMode(Protocol.MODE_QUALITY);
        await("换成观影", () -> Protocol.MODE_QUALITY.equals(session.mode()));
        await("收起", () -> session.tip().kind == CastTips.Kind.NONE);
        int told = rig.modes.size();
        session.answerSlowTip(CastTips.Kind.SLOW_QUALITY, true);
        Thread.sleep(300);
        assertNull(session.notice());
        assertEquals("不再换一次", told, rig.modes.size());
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

    /** 断线重连以后重新等 8 秒，断线前攒下的不算。 */
    @Test
    public void warmupStartsOverAfterReconnect() throws Exception {
        rig.stuck = true;
        rig.start();
        long connectedAt = env.nowMs();
        await("攒了几秒", () -> env.nowMs() - connectedAt >= 10_000);
        assertEquals("前提：还没说", CastTips.Kind.NONE, session.tip().kind);
        rig.drop();
        await("重连上", () -> rig.accepted.get() == 2 && session.phase() == SessionStatus.Phase.CONNECTED);
        long again = env.nowMs();
        await("后来还是慢", () -> session.tip().kind == CastTips.Kind.SLOW_720);
        long waited = env.nowMs() - again;
        assertTrue("重连后 " + waited + " ms 就说了", waited >= SlowNetJudge.WARMUP_MS);
    }

    // ---------------- 也写在电视上（第 60 节） ----------------

    /** 判断出来 → 让电视写，一直重说；画面一亮就让它收，这时手机上的提示还在。 */
    @Test
    public void tellsTvAndTakesItBackAtOnce() throws Exception {
        env.playing = true;
        rig.start();
        rig.goBlack();
        await("手机先说", () -> session.tip().kind == CastTips.Kind.BLACK);
        await("告诉电视", () -> rig.told(1).equals("black"));
        await("一直重说", () -> rig.tvTips.size() >= 4);
        env.video.blackFor = () -> 0;
        await("亮了就收", () -> rig.told(1).equals("black none"));
        assertEquals("手机上的还在", CastTips.Kind.BLACK, session.tip().kind);
        int n = rig.tvTips.size();
        Thread.sleep(600);
        assertEquals("收起只说一次，之后不再发", n, rig.tvTips.size());
    }

    /** 不等下一秒的检查：每秒那次检查停着，亮了照样收。 */
    @Test
    public void takesItBackBetweenTicks() throws Exception {
        env.playing = true;
        session.tipTickMs = 800; // 会话里 8 秒一次
        rig.start();
        rig.goBlack();
        await("告诉电视", () -> rig.told(1).equals("black"));
        long t0 = System.nanoTime();
        env.video.blackFor = () -> 0;
        await("收", () -> rig.told(1).equals("black none"));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("用了 " + ms + " ms", ms < 700); // 每秒那次在这里是 800 ms 一次
    }

    @Test
    public void closingTheCardClearsTv() throws Exception {
        env.playing = true;
        rig.start();
        rig.goBlack();
        await("告诉电视", () -> rig.told(1).equals("black"));
        session.dismissBlackTip();
        await("点了叉就收", () -> rig.told(1).equals("black none"));
        Thread.sleep(600); // 画面还黑着，不再写
        assertEquals("black none", rig.told(1));
    }

    /** 断线重连：新连接上重新说，不把上一条连接的状态带过来。 */
    @Test
    public void tellsAgainAfterReconnect() throws Exception {
        env.playing = true;
        rig.start();
        rig.goBlack();
        await("告诉电视", () -> rig.told(1).equals("black"));
        rig.drop();
        await("重连后还黑着，再说", () -> rig.told(2).equals("black"));
        env.video.blackFor = () -> 0;
        await("收", () -> rig.told(2).equals("black none"));
    }

    /** 一开始换电视，旧电视上的就收起；取消以后还黑着，再写上。 */
    @Test
    public void clearsOldTvWhileSwitching() throws Exception {
        env.playing = true;
        rig.start();
        rig.goBlack();
        await("告诉电视", () -> rig.told(1).equals("black"));
        try (ServerSocket silent = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            session.switchTo(Target.of("Y", "127.0.0.1", silent.getLocalPort()));
            await("旧电视收起", () -> rig.told(1).equals("black none"));
            session.cancelSwitch();
            await("取消后再写", () -> rig.told(1).equals("black none black"));
        }
    }

    /** 0.1.5 及以前的电视：手机照旧提示，什么都不多发。 */
    @Test
    public void oldTvIsNotTold() throws Exception {
        rig.knowsTvTip = false;
        env.playing = true;
        rig.start();
        rig.goBlack();
        await("手机照旧说", () -> session.tip().kind == CastTips.Kind.BLACK);
        Thread.sleep(800);
        assertEquals(java.util.Collections.emptyList(), rig.tvTips);
        assertEquals("没断", 1, rig.accepted.get());
    }

    /** 只投一个 App 不走这里（第 60 节写了为什么）。 */
    @Test
    public void singleAppIsNotTold() throws Exception {
        env.playing = true;
        rig.start();
        env.vdSource = new SwitchLoopbackTest.FakeVd(new java.util.concurrent.CopyOnWriteArrayList<>());
        rig.goBlack();
        Thread.sleep(1_500);
        assertEquals(java.util.Collections.emptyList(), rig.tvTips);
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

    /** 电视一开始就是兼容播放：连接详情照实写，但不提示「改用了」（BEHAVIOR-SPEC A13）。 */
    @Test
    public void tvThatStartsWithCodecIsShownInDetailsOnly() throws Exception {
        rig.pipeline = Protocol.PIPELINE_CODEC;
        rig.start();
        assertTrue(session.tvPlaysCompat());
        assertFalse(session.status().compatPlayback);
        assertEquals(Copy.P_KV_TV_COMPAT, tvRow());
    }

    @Test
    public void tvWithVideoLayerOrOldTvIsNotCompat() throws Exception {
        rig.pipeline = Protocol.PIPELINE_VO;
        rig.start();
        assertFalse(session.tvPlaysCompat());
        assertEquals(Copy.P_KV_TV_VO, tvRow());
        rig.pipeline = null;
        rig.drop();
        await("重连", () -> rig.accepted.get() == 2 && session.phase() == SessionStatus.Phase.CONNECTED);
        assertFalse(session.tvPlaysCompat());
    }

    private String tvRow() {
        MirrorSession.Stats s = new MirrorSession.Stats("1920x1080", 30, 8_000_000, 8e6, 5, 5, false, 0);
        for (String[] row : SessionUi.detailsRows(s, session.tvPlaysCompat())) {
            if (Copy.P_KV_TV.equals(row[0])) return row[1];
        }
        return null;
    }
}
