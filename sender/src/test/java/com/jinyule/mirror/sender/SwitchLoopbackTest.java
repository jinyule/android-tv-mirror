package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;
import com.jinyule.mirror.sender.vd.VdAppState.Location;
import com.jinyule.mirror.sender.vd.VdAppState.Playback;

import org.junit.After;
import org.junit.Test;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * A20 投屏中切换电视：在 127.0.0.1 上起两个假接收端（X = 正在投的电视，Y = 要切到的电视），用假编码器和假环境
 * 跑真实的 {@link MirrorSession} + {@link Connection}（BEHAVIOR-SPEC A20.6 测试 1–9），另含首次连接中改投、
 * A28 c 中途接上声音、§4 结构化结束原因、A6 HELLO 已等时长。
 */
public class SwitchLoopbackTest {
    private final List<Closeable> closeables = new ArrayList<>();
    private MirrorSession session;
    private FakeEnv env;
    private final Recorder cb = new Recorder();

    @After
    public void tearDown() throws IOException {
        if (session != null) session.stopByUser("测试结束");
        for (Closeable c : closeables) c.close();
        if (env != null) env.video.stop();
    }

    // ---------------- 假电视 ----------------

    enum Policy { ACCEPT, BUSY, DROP, NEED_CONFIRM, DENIED, STALL, ACCEPT_THEN_CLOSE, ACCEPT_THEN_BYE, HOLD }

    /** 假电视的一条连接。 */
    static final class TvConn {
        final Socket socket;
        final MessageWriter w;
        final Message hello;
        final List<Message> in = new CopyOnWriteArrayList<>();
        volatile boolean accepted;
        volatile boolean reports = true;
        volatile boolean closedByPeer;

        TvConn(Socket socket, MessageWriter w, Message hello) {
            this.socket = socket;
            this.w = w;
            this.hello = hello;
        }

        int count(int type) {
            int n = 0;
            for (Message m : in) if (m.type == type) n++;
            return n;
        }

        Message first(int type) {
            for (Message m : in) if (m.type == type) return m;
            return null;
        }

        String byeReason() {
            Message m = first(Protocol.BYE);
            return m == null ? null : m.kv().get("reason", "");
        }

        void send(Message m) throws IOException {
            w.write(m);
        }

        void close() throws IOException {
            socket.close();
        }
    }

    final class FakeTv implements Closeable {
        final String name;
        final ServerSocket server;
        final ArrayDeque<Policy> script = new ArrayDeque<>();
        volatile Policy policy = Policy.ACCEPT;
        final List<TvConn> conns = new CopyOnWriteArrayList<>();
        final List<Message> withdrawals = new CopyOnWriteArrayList<>();
        final AtomicInteger hellos = new AtomicInteger();
        final List<Long> helloTimes = Collections.synchronizedList(new ArrayList<>());
        volatile CountDownLatch hold = new CountDownLatch(1);
        volatile CountDownLatch holdWithdrawal;
        volatile boolean closed;
        /** HELLO_ACK 里的 P6 tvId（null = 老电视）。 */
        volatile String tvId;

        FakeTv(String name) throws IOException {
            this.name = name;
            server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
            closeables.add(this);
            Thread t = new Thread(this::acceptLoop, "假电视-" + name);
            t.setDaemon(true);
            t.start();
        }

        int port() {
            return server.getLocalPort();
        }

        Target target() {
            return Target.of(name, "127.0.0.1", port());
        }

        synchronized Policy nextPolicy() {
            Policy p = script.pollFirst();
            return p != null ? p : policy;
        }

        private void acceptLoop() {
            while (!closed) {
                try {
                    Socket s = server.accept();
                    Thread t = new Thread(() -> handle(s), "假电视-" + name + "-连接");
                    t.setDaemon(true);
                    t.start();
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void handle(Socket s) {
            try {
                MessageReader r = new MessageReader(s.getInputStream());
                MessageWriter w = new MessageWriter(new BufferedOutputStream(s.getOutputStream()) {
                    @Override
                    public synchronized void write(byte[] b, int off, int len) throws IOException {
                        super.write(b, off, len);
                        flush();
                    }
                });
                r.readPreamble();
                Message hello = r.read();
                if (hello == null || hello.type != Protocol.HELLO) {
                    if (hello != null && hello.type == Protocol.BYE) {
                        // 旧电视不看 waitId，先发前导，处理完撤回再关连接。
                        withdrawals.add(hello);
                        w.writePreamble();
                        CountDownLatch gate = holdWithdrawal;
                        if (gate != null) gate.await(5, TimeUnit.SECONDS);
                    }
                    s.close();
                    return;
                }
                hellos.incrementAndGet();
                helloTimes.add(System.nanoTime());
                TvConn c = new TvConn(s, w, hello);
                conns.add(c);
                Policy p = nextPolicy();
                if (p == Policy.HOLD) {
                    hold.await(20, TimeUnit.SECONDS);
                    p = Policy.ACCEPT;
                }
                switch (p) {
                    case DROP:
                        s.close();
                        return;
                    case BUSY:
                    case NEED_CONFIRM:
                        w.writePreamble();
                        w.write(Message.kv(Protocol.HELLO_ACK, reject(p == Policy.BUSY
                                ? Protocol.REASON_BUSY : Protocol.REASON_NEED_CONFIRM)));
                        s.close();
                        return;
                    case DENIED:
                        w.writePreamble();
                        w.write(Message.kv(Protocol.HELLO_ACK, ProtocolFields.putDeny(reject(Protocol.REASON_DENIED),
                                Protocol.DENY_SCOPE_BUSY, 30_000)));
                        s.close();
                        return;
                    case STALL:
                        // 读了 HELLO 却一直不回（接收端卡住）：手机 5 秒读超时
                        while (s.getInputStream().read() >= 0) {
                            // 丢弃
                        }
                        return;
                    case ACCEPT_THEN_CLOSE:
                        w.writePreamble();
                        w.write(Message.kv(Protocol.HELLO_ACK, ack()));
                        s.close();
                        return;
                    case ACCEPT_THEN_BYE:
                        w.writePreamble();
                        w.write(Message.kv(Protocol.HELLO_ACK, ack()));
                        w.write(Message.kv(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_USER)));
                        Thread.sleep(300);
                        s.close();
                        return;
                    default:
                        break;
                }
                w.writePreamble();
                w.write(Message.kv(Protocol.HELLO_ACK, ack()));
                c.accepted = true;
                Thread reporter = new Thread(() -> {
                    try {
                        while (!s.isClosed()) {
                            Thread.sleep(100);
                            if (c.reports) {
                                w.write(Message.kv(Protocol.RECV_REPORT, new KeyValues().put("bytes", r.bytesRead())));
                            }
                        }
                    } catch (IOException | InterruptedException ignored) {
                    }
                }, "假电视-报告");
                reporter.setDaemon(true);
                reporter.start();
                Message m;
                while ((m = r.read()) != null) {
                    c.in.add(m);
                    if (m.type == Protocol.BYE) break;
                }
                c.closedByPeer = true;
                s.close();
            } catch (IOException | InterruptedException e) {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        }

        KeyValues ack() {
            KeyValues kv = new KeyValues().put("proto", Protocol.VERSION).put("accepted", 1).put("name", "镜投-" + name)
                    .put("maxFps", 60).put("maxSize", "1920x1080").put("maxBitrate", 20_000_000);
            if (tvId != null) kv.put(Protocol.KEY_TV_ID, tvId);
            return kv;
        }

        KeyValues reject(String reason) {
            KeyValues kv = new KeyValues().put("proto", Protocol.VERSION).put("accepted", 0).put("reason", reason)
                    .put("name", name);
            return tvId == null ? kv : kv.put(Protocol.KEY_TV_ID, tvId);
        }

        /** 最近一条已接受的连接。 */
        TvConn accepted() {
            for (int i = conns.size() - 1; i >= 0; i--) {
                if (conns.get(i).accepted) return conns.get(i);
            }
            return null;
        }

        int acceptedCount() {
            int n = 0;
            for (TvConn c : conns) if (c.accepted) n++;
            return n;
        }

        @Override
        public void close() throws IOException {
            closed = true;
            hold.countDown();
            if (holdWithdrawal != null) holdWithdrawal.countDown();
            server.close();
            for (TvConn c : conns) c.close();
        }
    }

    // ---------------- 假编码器 / 假环境 ----------------

    static final byte[] CONFIG = {0, 0, 0, 1, 0x67, 1, 2, 3};

    static final class FakeVideo implements VideoSource {
        private VideoPipeline.Sink sink;
        volatile int bitrate;
        volatile boolean pendingKey;
        volatile boolean stopped;
        /** false = 编码器还没出帧（首帧前）。 */
        volatile boolean frames = true;
        final List<Integer> bitrates = new CopyOnWriteArrayList<>();

        @Override
        public synchronized void attach(VideoPipeline.Sink s) {
            sink = s;
            if (s != null) {
                s.onVideoFormat(new KeyValues().put("codec", Protocol.CODEC_AVC).put("width", 1920).put("height", 1080));
                s.onVideoData(CONFIG, Protocol.FLAG_CODEC_CONFIG, 0);
                pendingKey = true;
            }
        }

        @Override
        public void setLimits(int maxFps, int maxLong, int maxShort) {
        }

        @Override
        public void setKeyFrameInterval(long us) {
        }

        @Override
        public void setBitrate(int bps) {
            bitrate = bps;
            bitrates.add(bps);
        }

        @Override
        public void requestKeyFrame() {
            pendingKey = true;
        }

        @Override
        public void setFit(String fit) {
        }

        @Override
        public void setAutoCrop(boolean on) {
        }

        @Override
        public void start() {
            Thread t = new Thread(() -> {
                while (!stopped) {
                    synchronized (this) {
                        if (sink != null && frames) {
                            int flags = pendingKey ? Protocol.FLAG_KEY_FRAME : 0;
                            pendingKey = false;
                            sink.onVideoData(new byte[2000], flags, Protocol.nowUs());
                        }
                    }
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }, "假编码器");
            t.setDaemon(true);
            t.start();
        }

        @Override
        public void stop() {
            stopped = true;
            List<String> log = order;
            if (log != null) log.add("video.stop");
        }

        /** 画面连续黑了多久（第 53 节，TipSessionTest 用）。 */
        volatile java.util.function.LongSupplier blackFor = () -> 0;

        @Override
        public long blackForMs() {
            return blackFor.getAsLong();
        }

        /** 检视 M5：和 FakeVd、FakeCapture 共用的调用顺序记录（null = 不记）。 */
        volatile List<String> order;

        @Override
        public float fps() {
            return 50;
        }

        @Override
        public String sizeText() {
            return "1920x1080";
        }
    }

    static final class FakeCapture implements AudioSlot.Capture {
        volatile AudioPipeline.Sink sink;
        volatile int starts;
        volatile int stops;
        /** 模拟 AudioRecord.startRecording() 抛异常（A28 c 的失败路径）。 */
        volatile boolean failStart;

        @Override
        public void setSink(AudioPipeline.Sink s) {
            sink = s;
        }

        @Override
        public void start() {
            starts++;
            if (failStart) throw new IllegalStateException("startRecording() called on an uninitialized AudioRecord.");
            Thread t = new Thread(() -> {
                for (int i = 0; i < 50 && stops == 0; i++) {
                    AudioPipeline.Sink s = sink;
                    if (s != null) s.onAudio(new byte[AudioPipeline.BLOCK_BYTES], Protocol.nowUs());
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
            t.setDaemon(true);
            t.start();
        }

        @Override
        public void stop() {
            stops++;
        }

        volatile List<String> order;

        @Override
        public void endSession() {
            List<String> log = order;
            if (log != null) log.add("capture.end");
            stop();
        }
    }

    /** 检视 M5：记录调用顺序的单独投来源。 */
    static final class FakeVd implements MirrorSession.VdSource {
        final List<String> order;
        volatile Location location = Location.DISPLAY;

        FakeVd(List<String> order) {
            this.order = order;
        }

        @Override
        public void start(MirrorSession session) {
            order.add("vd.start");
        }

        @Override
        public void configure(int width, int height) {
            order.add("vd.configure");
        }

        @Override
        public void release(boolean moveToPhone) {
            order.add("vd.release(" + moveToPhone + ")");
        }

        @Override
        public VdUi.Live snapshot() {
            return new VdUi.Live(new VdUi.App("tv.danmaku.bili", "哔哩哔哩"), null, location, Playback.UNKNOWN,
                    false, false, false, false, 34);
        }

        int count(String call) {
            int n = 0;
            for (String c : order) if (c.equals(call)) n++;
            return n;
        }
    }

    static class FakeEnv implements MirrorSession.Env {
        final FakeVideo video = new FakeVideo();
        final long t0 = System.nanoTime();
        volatile boolean audioPermission;
        volatile FakeCapture nextCapture;
        final AtomicInteger createAudioCalls = new AtomicInteger();
        final AtomicInteger createVideoCalls = new AtomicInteger();
        final List<String> remembered = new CopyOnWriteArrayList<>();
        final List<String> rememberedTvIds = new CopyOnWriteArrayList<>();
        final List<String> learnedTvIds = new CopyOnWriteArrayList<>();
        volatile boolean released;
        /** 第 70 节：记录里另一台的编号；握手时认出过它以后，按编号另找会给出的地址（null = 没找到）。 */
        volatile String anotherId;
        volatile Target foundAt;
        volatile boolean metAnother;
        final AtomicInteger rejections = new AtomicInteger();
        volatile Runnable onRejection;
        /** 记到历史时「想投的编号>握手报的编号」。 */
        final List<String> wanted = new CopyOnWriteArrayList<>();

        @Override
        public Target locate(Target t) {
            return metAnother && anotherId != null && !anotherId.equals(t.tvId) ? foundAt : t;
        }

        @Override
        public boolean isAnother(Target t, String name, String tvId) {
            if (!tvId.equals(anotherId)) return false;
            metAnother = true;
            return true;
        }

        @Override
        public void tvRejected(Target t, Connection.RejectedException e) {
            rejections.incrementAndGet();
            Runnable hook = onRejection;
            if (hook != null) hook.run();
        }

        @Override
        public long nowMs() {
            return 1_000_000 + (System.nanoTime() - t0) / 1_000_000;
        }

        @Override
        public long wallMs() {
            return System.currentTimeMillis();
        }

        @Override
        public KeyValues helloBase() {
            return new KeyValues().put("proto", Protocol.VERSION).put("name", "测试手机")
                    .put("id", "00000000-0000-0000-0000-000000000001");
        }

        @Override
        public VideoSource createVideo(int initialBitrate, VideoPipeline.ErrorListener errors) {
            createVideoCalls.incrementAndGet();
            video.bitrate = initialBitrate;
            return video;
        }

        /** 检视 M5：单独投 App 的来源（null = 整屏会话）。 */
        volatile FakeVd vdSource;

        @Override
        public MirrorSession.VdSource vd() {
            return vdSource;
        }

        @Override
        public AudioSlot.Capture createAudio() {
            createAudioCalls.incrementAndGet();
            return audioPermission ? nextCapture : null;
        }

        @Override
        public boolean hasAudioPermission() {
            return audioPermission;
        }

        @Override
        public void saveFit(String fit) {
        }

        @Override
        public void remember(Target t, String tvId) {
            wanted.add(t.tvId + ">" + tvId);
            remembered.add(t.host + ":" + t.port + "=" + t.name);
            if (tvId != null) rememberedTvIds.add(tvId);
        }

        @Override
        public void learnTvId(Target t, String tvId) {
            wanted.add(t.tvId + ">" + tvId);
            learnedTvIds.add(t.name + "=" + tvId);
        }

        @Override
        public void rename(Target t) {
        }

        @Override
        public void releaseProjection() {
            released = true;
        }
    }

    static final class Recorder implements MirrorSession.Callback {
        volatile EndReason ended;
        final CountDownLatch endLatch = new CountDownLatch(1);
        volatile Runnable onChange;

        @Override
        public void onStateChanged(MirrorSession s) {
            Runnable hook = onChange;
            if (hook != null) hook.run();
        }

        @Override
        public void onSessionEnded(MirrorSession s, EndReason reason) {
            ended = reason;
            endLatch.countDown();
        }
    }

    // ---------------- 工具 ----------------

    private static void await(String what, long timeoutMs, BooleanSupplier cond) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("等待超时：" + what);
            Thread.sleep(20);
        }
    }

    private MirrorSession startOn(FakeTv x) {
        return startOn(x, new FakeEnv());
    }

    private MirrorSession startOn(FakeTv x, FakeEnv fake) {
        env = fake;
        session = new MirrorSession(env, x.target(), Protocol.MODE_LOW_LATENCY, Protocol.FIT_CONTAIN, 1080, true, cb);
        session.start();
        return session;
    }

    /** 开始投 X，等到 X 收到画面。 */
    private TvConn castOn(FakeTv x) throws InterruptedException {
        startOn(x);
        await("X 接受", 5000, () -> x.accepted() != null);
        TvConn xc = x.accepted();
        await("X 收到画面", 5000, () -> xc.count(Protocol.VIDEO_DATA) > 3);
        await("状态变成已连接", 2000, () -> session.status().phase == SessionStatus.Phase.CONNECTED);
        return xc;
    }

    /** X 在 ms 毫秒内继续收到画面。 */
    private static void assertStillReceiving(TvConn c, long ms) throws InterruptedException {
        int before = c.count(Protocol.VIDEO_DATA);
        Thread.sleep(ms);
        assertTrue("X 应继续收到画面", c.count(Protocol.VIDEO_DATA) > before);
    }

    // ---------------- A20.6 测试 1–9 ----------------

    /** 1：Y 接受前 X 一直收到帧；Y 接受后 X 收到 BYE switched；Y 先收到 VIDEO_FORMAT → CODEC_CONFIG → 关键帧。 */
    @Test
    public void switchMakesBeforeBreak() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.HOLD;
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        assertNotNull(session.status().switching);
        assertEquals(SessionStatus.Old.CASTING, session.status().switching.old);
        assertStillReceiving(xc, 400);
        assertNull("Y 接受前 X 不能收到 BYE", xc.byeReason());

        y.hold.countDown();
        await("X 收到 BYE", 3000, () -> xc.byeReason() != null);
        assertEquals(Protocol.BYE_SWITCHED, xc.byeReason());
        TvConn yc = y.accepted();
        assertNotNull(yc);
        await("Y 收到关键帧", 3000, () -> {
            for (Message m : yc.in) if (m.type == Protocol.VIDEO_DATA && m.hasFlag(Protocol.FLAG_KEY_FRAME)) return true;
            return false;
        });
        List<Message> video = new ArrayList<>();
        for (Message m : yc.in) if (m.type == Protocol.VIDEO_FORMAT || m.type == Protocol.VIDEO_DATA) video.add(m);
        assertEquals("Y 先收到 VIDEO_FORMAT", Protocol.VIDEO_FORMAT, video.get(0).type);
        assertTrue("再收到 CODEC_CONFIG", video.get(1).hasFlag(Protocol.FLAG_CODEC_CONFIG));
        assertTrue("然后第一帧就是关键帧", video.get(2).hasFlag(Protocol.FLAG_KEY_FRAME));

        SessionStatus st = session.status();
        assertEquals(SessionStatus.Phase.CONNECTED, st.phase);
        assertNull(st.switching);
        assertTrue(st.target.sameAddress(y.target()));
        assertEquals("名字去掉前缀", "Y", st.target.name);
        assertEquals("初次创建来源之后，换电视只换 sink", 1, env.createVideoCalls.get());
        assertEquals("PCM 来源只创建一次", 1, env.createAudioCalls.get());
        assertTrue("切换成功写入历史", env.remembered.contains("127.0.0.1:" + y.port() + "=Y"));
        assertNotNull(session.notice());
        assertTrue(session.notice().text.equals("已切换到「Y」"));
    }

    /** 2a：Y 回 need_confirm 时 X 不受影响；随后 Y 拒绝（denied）→ 切换终止，仍投 X。 */
    @Test
    public void candidateNeedConfirmThenDeniedLeavesXAlone() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.NEED_CONFIRM;
        session.switchTo(y.target());
        await("Y 收到第二次请求（约每秒一次）", 4000, () -> y.hellos.get() >= 2);
        SessionStatus st = session.status();
        assertNotNull(st.switching);
        assertEquals(SessionStatus.Phase.WAIT_CONFIRM, st.switching.phase);
        assertEquals("请在「Y」上按确认键", SessionUi.switchCard(st).title);
        assertStillReceiving(xc, 300);

        y.policy = Policy.DENIED;
        await("切换终止", 4000, () -> session.status().switching == null);
        assertTrue(session.notice().text, session.notice().text.equals("「Y」拒绝了，仍在投「X」"));
        assertEquals(MirrorSession.Notice.Kind.FAIL, session.notice().kind);
        assertNull(xc.byeReason());
        assertStillReceiving(xc, 300);
        assertEquals(SessionStatus.Phase.CONNECTED, session.status().phase);
        assertTrue(session.status().target.sameAddress(x.target()));
    }

    /** 2b：Y 不可达时 X 不受影响；取消切换后仍投 X。 */
    @Test
    public void candidateUnreachableThenCancel() throws Exception {
        FakeTv x = new FakeTv("X");
        TvConn xc = castOn(x);
        int deadPort;
        try (ServerSocket tmp = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            deadPort = tmp.getLocalPort();
        }
        session.switchTo(Target.of("Z", "127.0.0.1", deadPort));
        await("候选第一次失败", 3000, () -> {
            SessionStatus.Switching s = session.status().switching;
            return s != null && s.failure == ConnectFailure.RECEIVER_NOT_RUNNING;
        });
        assertStillReceiving(xc, 300);
        session.cancelSwitch();
        await("取消后切换结束", 2000, () -> session.status().switching == null);
        assertTrue(session.notice().text.equals("已取消切换，仍在投「X」"));
        assertNull(xc.byeReason());
        assertStillReceiving(xc, 300);
    }

    /** 3（M1）：Y 接受后立刻发 BYE（提交前已关闭）→ X 没有收到 BYE、仍在收帧，会话没卡在死连接上。 */
    @Test
    public void candidateByeBeforeCommitKeepsX() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.ACCEPT_THEN_BYE;
        session.testBeforeCandidateAccepted = c -> {
            long deadline = System.currentTimeMillis() + 2000;
            while (!c.isClosed() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    return;
                }
            }
        };
        session.switchTo(y.target());
        await("切换终止", 4000, () -> session.status().switching == null && session.notice() != null);
        assertTrue(session.notice().text, session.notice().text.equals("「Y」结束了这次投屏，仍在投「X」"));
        assertNull("X 不能收到 BYE", xc.byeReason());
        assertStillReceiving(xc, 400);
        assertEquals(SessionStatus.Phase.CONNECTED, session.status().phase);
        assertTrue(session.status().target.sameAddress(x.target()));
        assertEquals("Y 结束后不再重试", 1, y.hellos.get());
    }

    /** 4（M2）：X 停发 RECV_REPORT（拥塞），切换后编码器码率等于 Y 控制器的码率，不被 X 的拥塞动作改掉。 */
    @Test
    public void oldConnectionCongestionCannotTouchEncoderAfterSwitch() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        Connection xConn = session.currentConnection();
        xc.reports = false;
        // 报告中断超过 500ms，X 的控制器进入拥塞（会下调码率 / 停发视频）
        Thread.sleep(800);
        y.policy = Policy.HOLD;
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        y.hold.countDown();
        await("切换提交", 3000, () -> xc.byeReason() != null);
        Connection yConn = session.currentConnection();
        assertNotNull(yConn);
        assertTrue(yConn != xConn);
        // X 的写线程最多还活 300ms：这期间 X 的控制器再下调码率也不能作用到编码器
        xConn.cc.setCaps(1_500_000, 1_000_000, 1_000_000, Protocol.nowUs());
        Thread.sleep(500);
        assertEquals("编码器码率应等于 Y 控制器的码率", yConn.cc.bitrate(), env.video.bitrate);
        assertTrue("Y 的码率不应被 X 拖住", env.video.bitrate > 1_500_000);
    }

    /** 5a（M3）：切换中 X 断线 → 照常重连；X 重连回来后 Y 再接受 → X 收到 BYE switched。 */
    @Test
    public void xReconnectsDuringSwitchThenYAccepts() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.NEED_CONFIRM;
        session.switchTo(y.target());
        await("Y 收到请求", 3000, () -> y.hellos.get() >= 1);
        xc.close();
        await("X 断线进入重连", 3000, () -> session.status().phase == SessionStatus.Phase.RECONNECTING);
        assertEquals(SessionStatus.Old.RECONNECTING, session.status().switching.old);
        assertTrue(SessionUi.switchCard(session.status()).sub.contains("的连接断了，正在重连；同时在切换到"));
        await("X 重连回来", 5000, () -> x.acceptedCount() == 2);
        TvConn xc2 = x.accepted();
        await("X 新连接收到画面", 3000, () -> xc2.count(Protocol.VIDEO_DATA) > 3);
        assertEquals(SessionStatus.Old.CASTING, session.status().switching.old);
        y.policy = Policy.ACCEPT;
        await("X 新连接收到 BYE switched", 5000, () -> xc2.byeReason() != null);
        assertEquals(Protocol.BYE_SWITCHED, xc2.byeReason());
        assertTrue(session.status().target.sameAddress(y.target()));
    }

    /** 5b（M3）：切换中 X 断线并重连回来，Y 拒绝 → 仍投 X。 */
    @Test
    public void xReconnectsDuringSwitchThenYDenied() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.NEED_CONFIRM;
        session.switchTo(y.target());
        await("Y 收到请求", 3000, () -> y.hellos.get() >= 1);
        xc.close();
        await("X 重连回来", 5000, () -> x.acceptedCount() == 2);
        TvConn xc2 = x.accepted();
        y.policy = Policy.DENIED;
        await("切换终止", 5000, () -> session.status().switching == null);
        assertStillReceiving(xc2, 400);
        assertNull(xc2.byeReason());
        assertEquals(SessionStatus.Phase.CONNECTED, session.status().phase);
        assertTrue(session.status().target.sameAddress(x.target()));
    }

    /** 6（m1 / n3）：切换中 X 发来 BYE replaced → 只剩 Y；Y 被接受 → 切换成功、会话不结束。 */
    @Test
    public void xReplacedDuringSwitchThenYAccepts() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.HOLD;
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        xc.send(Message.kv(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_REPLACED)));
        await("只剩 Y", 3000, () -> {
            SessionStatus.Switching s = session.status().switching;
            return s != null && s.old == SessionStatus.Old.GONE;
        });
        assertTrue(session.status().running());
        assertTrue("只剩候选时主按钮是停止投屏", session.status().onlyCandidateLeft());
        assertEquals("停止投屏", SessionUi.switchCard(session.status()).button);
        y.hold.countDown();
        await("切换成功", 3000, () -> session.status().phase == SessionStatus.Phase.CONNECTED
                && session.status().target.sameAddress(y.target()));
        assertNull(cb.ended);
        assertNull("X 已结束，不再发 BYE", xc.byeReason());
    }

    /** 6b（n3）：切换中 X 发来 BYE replaced，Y 拒绝 → 会话结束，原因用 X 的 BYE（被接管）。 */
    @Test
    public void xReplacedDuringSwitchThenYDeniedEndsWithXReason() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.NEED_CONFIRM;
        session.switchTo(y.target());
        await("Y 收到请求", 3000, () -> y.hellos.get() >= 1);
        xc.send(Message.kv(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_REPLACED)));
        await("只剩 Y", 3000, () -> session.status().onlyCandidateLeft());
        y.policy = Policy.DENIED;
        assertTrue("会话结束", cb.endLatch.await(5, TimeUnit.SECONDS));
        assertEquals(EndReason.Kind.REPLACED, cb.ended.kind);
        assertTrue(env.released);
    }

    /** 7（m3）：握手期间改模式 → Y 收到补发的 MODE。 */
    @Test
    public void modeChangedDuringHandshakeIsResent() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.HOLD;
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        assertEquals(Protocol.MODE_LOW_LATENCY, y.conns.get(0).hello.kv().get("mode", ""));
        session.setMode(Protocol.MODE_QUALITY);
        await("X 收到 MODE", 2000, () -> xc.count(Protocol.MODE) > 0);
        y.hold.countDown();
        await("Y 收到补发的 MODE", 3000, () -> y.accepted() != null && y.accepted().count(Protocol.MODE) > 0);
        assertEquals(Protocol.MODE_QUALITY, y.accepted().first(Protocol.MODE).kv().get("mode", ""));
        assertEquals(0, y.accepted().count(Protocol.VIEW));
    }

    /** 8（n1）：同一个候选 C 断开（onLost 和提交第 0 步都能看到）→ 只起一条重试链。 */
    @Test
    public void lostCandidateRetriesOnce() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        castOn(x);
        y.script.add(Policy.ACCEPT_THEN_CLOSE);
        y.policy = Policy.NEED_CONFIRM;
        CountDownLatch closedSeen = new CountDownLatch(1);
        session.testBeforeCandidateAccepted = c -> {
            long deadline = System.currentTimeMillis() + 2000;
            while (!c.isClosed() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    return;
                }
            }
            // 让读线程的 onLost 也先排进控制线程
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
            }
            closedSeen.countDown();
        };
        session.switchTo(y.target());
        assertTrue(closedSeen.await(4, TimeUnit.SECONDS));
        long t0 = System.nanoTime();
        Thread.sleep(3200);
        int n = 0;
        synchronized (y.helloTimes) {
            for (long t : y.helloTimes) if (t > t0) n++;
        }
        // 一条链：约 2 秒后第一次重试，之后 need_confirm 约每秒一次 → 3.2 秒内 2 次；两条链会翻倍
        assertTrue("3.2 秒内的重试次数 " + n + " 说明起了多条重试链", n >= 1 && n <= 3);
        assertNotNull(session.status().switching);
    }

    /** 9（n2）：X 重连握手卡住时 Y 接受 → 提交在 1 秒内完成，不等 X 的 3 + 5 秒。 */
    @Test
    public void commitDoesNotWaitForStuckXHandshake() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.HOLD;
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        x.policy = Policy.STALL;
        xc.close();
        await("X 的重连握手卡住", 4000, () -> x.hellos.get() == 2);
        Thread.sleep(200);
        long t0 = System.nanoTime();
        y.hold.countDown();
        await("Y 收到画面", 3000, () -> y.accepted() != null && y.accepted().count(Protocol.VIDEO_FORMAT) > 0);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("提交用了 " + ms + "ms", ms < 1000);
        assertTrue(session.status().target.sameAddress(y.target()));
        Thread.sleep(300);
        assertEquals("X 不再重连", 2, x.hellos.get());
    }

    /** 9b（n2）：提交最终没发生（Y 提交前结束）→ X 被打断的重连立即重排，不等握手超时。 */
    @Test
    public void abandonedCommitReschedulesXImmediately() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.HOLD;
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        x.policy = Policy.STALL;
        xc.close();
        await("X 的重连握手卡住", 4000, () -> x.hellos.get() == 2);
        x.policy = Policy.ACCEPT;
        // Y 接受后立刻发 BYE，且让 C 在提交前已关闭
        session.testBeforeCandidateAccepted = c -> {
            try {
                long until = System.currentTimeMillis() + 2000;
                while (y.accepted() == null && System.currentTimeMillis() < until) Thread.sleep(5);
                y.accepted().send(Message.kv(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_USER)));
            } catch (IOException | InterruptedException ignored) {
            }
            long deadline = System.currentTimeMillis() + 2000;
            while (!c.isClosed() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    return;
                }
            }
        };
        long t0 = System.nanoTime();
        y.hold.countDown();
        await("X 立即重连上", 2500, () -> x.acceptedCount() == 2);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("X 重连用了 " + ms + "ms（握手超时要 5 秒）", ms < 2000);
        await("切换终止", 2000, () -> session.status().switching == null);
        assertTrue(session.status().target.sameAddress(x.target()));
    }

    // ---------------- 其他 ----------------

    /** A20.1：X 还在首次连接（等确认）时改投 Y → 放弃 X，连上 Y 后写历史。 */
    @Test
    public void retargetDuringFirstConnection() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        x.policy = Policy.NEED_CONFIRM;
        startOn(x);
        await("X 等确认", 4000, () -> session.status().phase == SessionStatus.Phase.WAIT_CONFIRM);
        assertTrue(session.status().firstConnection());
        assertEquals("改为投到「Y」？", SessionUi.ask(session.status(), y.target()).title);
        session.switchTo(y.target());
        await("连上 Y", 4000, () -> session.status().phase == SessionStatus.Phase.CONNECTED);
        assertTrue(session.status().target.sameAddress(y.target()));
        int xHellos = x.hellos.get();
        Thread.sleep(1500);
        assertEquals("放弃 X 后不再请求 X", xHellos, x.hellos.get());
        assertTrue(env.remembered.contains("127.0.0.1:" + y.port() + "=Y"));
    }

    /** A28 c：开始时没有录音权限，中途授权后接上声音；只试一次。 */
    @Test
    public void enableAudioMidSession() throws Exception {
        FakeTv x = new FakeTv("X");
        TvConn xc = castOn(x);
        assertEquals(SessionStatus.Audio.NO_PERMISSION, session.status().audio);
        assertEquals(0, xc.count(Protocol.AUDIO_FORMAT));
        assertFalse(session.currentConnection().cc.audioOn());
        env.audioPermission = true;
        FakeCapture cap = new FakeCapture();
        env.nextCapture = cap;
        int calls = env.createAudioCalls.get();
        session.enableAudio();
        await("X 收到中途的 AUDIO_FORMAT 和声音", 3000, () -> xc.count(Protocol.AUDIO_DATA) > 0);
        assertEquals(1, xc.count(Protocol.AUDIO_FORMAT));
        assertEquals(SessionStatus.Audio.ON, session.status().audio);
        assertTrue("给音频预留码率", session.currentConnection().cc.audioOn());
        assertEquals("已接上声音", session.notice().text);
        assertEquals(MirrorSession.Notice.Kind.AUDIO_JOINED, session.notice().kind);
        session.enableAudio();
        Thread.sleep(200);
        assertEquals("只试一次", calls + 1, env.createAudioCalls.get());
        session.stopByUser("测试");
        session = null;
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertEquals("会话结束释放中途接上的采集", 1, cap.stops);
    }

    /** 检视 M1：中途授权后采集对象建好了，但启动采集抛异常 → 常驻「这次没能接上声音」，不能静默变成 UNAVAILABLE。 */
    @Test
    public void enableAudioMidSessionAttachFailsShowsJoinFailed() throws Exception {
        FakeTv x = new FakeTv("X");
        TvConn xc = castOn(x);
        assertEquals(SessionStatus.Audio.NO_PERMISSION, session.status().audio);
        env.audioPermission = true;
        FakeCapture cap = new FakeCapture();
        cap.failStart = true;
        env.nextCapture = cap;
        session.enableAudio();
        await("启动采集失败", 3000, () -> session.notice() != null
                && session.notice().kind == MirrorSession.Notice.Kind.AUDIO_FAILED);
        assertEquals(SessionStatus.Audio.JOIN_FAILED, session.status().audio);
        assertEquals(Copy.P_AUDIO_JOIN_FAILED, session.notice().text);
        assertFalse("失败后不给音频留码率", session.currentConnection().cc.audioOn());
        assertEquals("失败时当场释放采集", 1, cap.stops);
        assertTrue("常驻行仍在", SessionUi.infoRows(session.status(), false).stream()
                .anyMatch(r -> Copy.P_AUDIO_JOIN_FAILED.equals(r.text)));
        assertEquals(0, xc.count(Protocol.AUDIO_DATA));
        session.enableAudio();
        Thread.sleep(200);
        assertEquals("只试一次", SessionStatus.Audio.JOIN_FAILED, session.status().audio);
    }

    /** 检视 M1：重连期间授权、装上采集，到 onConnected 才启动且失败 → 同样是 JOIN_FAILED。 */
    @Test
    public void enableAudioWhileReconnectingThenAttachFailsShowsJoinFailed() throws Exception {
        FakeTv x = new FakeTv("X");
        TvConn xc = castOn(x);
        // 重连时电视先要确认（每次很快回 need_confirm，控制线程在两次请求之间空闲）
        x.policy = Policy.NEED_CONFIRM;
        xc.close();
        await("X 断线进入重连", 3000, () -> session.status().phase == SessionStatus.Phase.RECONNECTING);
        await("X 收到重连 HELLO", 5000, () -> x.hellos.get() >= 2);
        env.audioPermission = true;
        FakeCapture cap = new FakeCapture();
        cap.failStart = true;
        env.nextCapture = cap;
        session.enableAudio();
        await("先装上采集", 3000, () -> session.notice() != null
                && session.notice().kind == MirrorSession.Notice.Kind.AUDIO_JOINED);
        assertEquals(SessionStatus.Audio.ON, session.status().audio);
        x.policy = Policy.ACCEPT;
        await("重连后启动采集失败", 5000, () -> session.notice().kind == MirrorSession.Notice.Kind.AUDIO_FAILED);
        assertEquals(SessionStatus.Phase.CONNECTED, session.status().phase);
        assertEquals(SessionStatus.Audio.JOIN_FAILED, session.status().audio);
        assertEquals(1, cap.stops);
    }

    /** 检视 M1：声音状态的优先级。 */
    @Test
    public void audioStatusPriority() {
        assertEquals(SessionStatus.Audio.ON, MirrorSession.audioStatus(true, true, true));
        assertEquals(SessionStatus.Audio.JOIN_FAILED, MirrorSession.audioStatus(false, true, false));
        assertEquals(SessionStatus.Audio.JOIN_FAILED, MirrorSession.audioStatus(false, true, true));
        assertEquals(SessionStatus.Audio.NO_PERMISSION, MirrorSession.audioStatus(false, false, true));
        assertEquals(SessionStatus.Audio.UNAVAILABLE, MirrorSession.audioStatus(false, false, false));
    }

    /** A28 c：会话已停止后不再新建采集对象（先判 stopped）。 */
    @Test
    public void enableAudioAfterStopDoesNothing() throws Exception {
        FakeTv x = new FakeTv("X");
        castOn(x);
        env.audioPermission = true;
        env.nextCapture = new FakeCapture();
        int calls = env.createAudioCalls.get();
        session.stopByUser("测试");
        session.enableAudio();
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        Thread.sleep(200);
        assertEquals(calls, env.createAudioCalls.get());
        session = null;
    }

    /** §4：电视端 BYE user → 结构化结束原因 TV_ENDED。 */
    @Test
    public void tvByeEndsWithStructuredReason() throws Exception {
        FakeTv x = new FakeTv("X");
        TvConn xc = castOn(x);
        xc.send(Message.kv(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_USER)));
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertEquals(EndReason.Kind.TV_ENDED, cb.ended.kind);
        assertEquals(Protocol.BYE_USER, cb.ended.code);
        assertFalse(cb.ended.byLocalUser());
        assertEquals(SessionStatus.Phase.STOPPED, session.status().phase);
        session = null;
    }

    /** §4 / A26：首次连接被拒（denied 带 retryAfterMs / denyScope）→ DENIED 带字段。 */
    @Test
    public void deniedEndsWithRetryAfter() throws Exception {
        FakeTv x = new FakeTv("X");
        x.policy = Policy.DENIED;
        startOn(x);
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertEquals(EndReason.Kind.DENIED, cb.ended.kind);
        assertEquals(Protocol.DENY_SCOPE_BUSY, cb.ended.denyScope);
        assertEquals(30_000, cb.ended.retryAfterMs);
        assertEquals(30, cb.ended.denyLeftSec(cb.ended.atMs));
        session = null;
    }

    /** §4 / A25：本机停止 → LOCAL_STOP，电视收到 BYE user。 */
    @Test
    public void localStopIsByLocalUser() throws Exception {
        FakeTv x = new FakeTv("X");
        TvConn xc = castOn(x);
        session.stopByUser("测试");
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertTrue(cb.ended.byLocalUser());
        await("电视收到 BYE", 2000, () -> xc.byeReason() != null);
        assertEquals(Protocol.BYE_USER, xc.byeReason());
        assertNull(SessionUi.resultCard(cb.ended, 1080, 0));
        session = null;
    }

    /** A6 / P1：HELLO 带本轮已等时长和剩余预算。 */
    @Test
    public void helloCarriesWaitFields() throws Exception {
        FakeTv x = new FakeTv("X");
        x.script.add(Policy.NEED_CONFIRM);
        startOn(x);
        await("第二次请求", 4000, () -> x.hellos.get() >= 2);
        KeyValues h1 = x.conns.get(0).hello.kv();
        KeyValues h2 = x.conns.get(1).hello.kv();
        long w1 = ProtocolFields.waitMs(h1);
        long w2 = ProtocolFields.waitMs(h2);
        assertTrue(w1 >= 0 && w1 < 500);
        assertTrue("第二次请求的已等时长应更长", w2 > w1 + 500);
        long l2 = ProtocolFields.waitLeftMs(h2);
        assertTrue(l2 > 100_000 && l2 <= RetryPolicy.FIRST_BUDGET_MS - w2 + 50);
    }

    // ---------------- 检视（Fable，第 1 轮）探针与修改轮 ----------------

    @Test
    public void stoppingFirstConfirmationWithdrawsRequestOnNewConnection() throws Exception {
        FakeTv tv = new FakeTv("X");
        tv.policy = Policy.NEED_CONFIRM;
        startOn(tv);
        await("首次连接等确认", 3000, () -> session.status().phase == SessionStatus.Phase.WAIT_CONFIRM);
        session.stopByUser("测试");
        assertWithdrawal(tv);
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertTrue(cb.ended.byLocalUser());
    }

    @Test
    public void cancellingSwitchWithdrawsOnlyCandidateRequest() throws Exception {
        FakeTv old = new FakeTv("X");
        FakeTv candidate = waitingCandidate(old);
        session.cancelSwitch();
        assertWithdrawal(candidate);
        await("切换已取消", 3000, () -> session.status().switching == null);
        assertStillReceiving(old.accepted(), 150);
    }

    @Test
    public void stoppingSwitchWithdrawsCandidateRequestAndSendsByeToPlayingTv() throws Exception {
        FakeTv old = new FakeTv("X");
        FakeTv candidate = waitingCandidate(old);
        session.stopByUser("测试");
        assertWithdrawal(candidate);
        await("X 收到停止消息", 3000, () -> old.accepted().byeReason() != null);
        assertEquals(Protocol.BYE_USER, old.accepted().byeReason());
    }

    @Test
    public void choosingThirdTvWithdrawsCandidateRequest() throws Exception {
        FakeTv old = new FakeTv("X");
        FakeTv candidate = waitingCandidate(old);
        FakeTv next = new FakeTv("Z");
        session.switchTo(next.target());
        assertWithdrawal(candidate);
        await("新电视接上", 3000, () -> next.accepted() != null);
    }

    /** 检视 m7：断线重连时电视被另一台手机接管、本机等确认 → 点停止也撤回请求。 */
    @Test
    public void stoppingWhileReconnectWaitsForConfirmWithdrawsRequest() throws Exception {
        FakeTv x = new FakeTv("X");
        TvConn xc = castOn(x);
        x.policy = Policy.NEED_CONFIRM;
        xc.close();
        await("重连等确认", 5000, () -> session.status().phase == SessionStatus.Phase.RECONNECTING
                && x.hellos.get() >= 2 && session.status().failure == ConnectFailure.NEED_CONFIRM);
        session.stopByUser("测试");
        assertWithdrawal(x);
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        session = null;
    }

    /** 联动 R3-2：重连时旧电视被另一台手机接管（本机等确认），改投 Y 成功 → 立即撤回旧电视上的确认请求。 */
    @Test
    public void switchCommitWhileOldWaitsForConfirmWithdrawsOldRequest() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        x.policy = Policy.NEED_CONFIRM;
        xc.close();
        await("重连等确认", 5000, () -> session.status().phase == SessionStatus.Phase.RECONNECTING
                && x.hellos.get() >= 2 && session.status().failure == ConnectFailure.NEED_CONFIRM);
        session.switchTo(y.target());
        await("Y 接上", 3000, () -> y.accepted() != null
                && session.status().phase == SessionStatus.Phase.CONNECTED && session.status().switching == null);
        long committed = System.currentTimeMillis();
        await("旧电视 1 秒内收到撤回", 1000, () -> !x.withdrawals.isEmpty());
        assertTrue(System.currentTimeMillis() - committed < 1000);
        assertWithdrawal(x);
        assertTrue(session.status().target.sameAddress(y.target()));
        assertTrue("Y 上没有撤回", y.withdrawals.isEmpty());
    }

    /** R3-2 的反例：旧电视在重连但没在等确认（只是连不上）→ 不发撤回。 */
    @Test
    public void switchCommitWhileOldUnreachableSendsNoWithdrawal() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        x.policy = Policy.DENIED;
        x.script.add(Policy.STALL);
        xc.close();
        await("进入重连", 5000, () -> session.status().phase == SessionStatus.Phase.RECONNECTING);
        session.switchTo(y.target());
        await("Y 接上", 3000, () -> y.accepted() != null && session.status().switching == null
                && session.status().phase == SessionStatus.Phase.CONNECTED);
        Thread.sleep(400);
        assertTrue(x.withdrawals.isEmpty());
    }

    private FakeTv waitingCandidate(FakeTv old) throws Exception {
        castOn(old);
        FakeTv candidate = new FakeTv("Y");
        candidate.policy = Policy.NEED_CONFIRM;
        session.switchTo(candidate.target());
        await("候选等确认", 3000, () -> {
            SessionStatus.Switching sw = session.status().switching;
            return sw != null && sw.phase == SessionStatus.Phase.WAIT_CONFIRM;
        });
        return candidate;
    }

    private static void assertWithdrawal(FakeTv tv) throws InterruptedException {
        await("新连接的第一条消息为 BYE", 3000, () -> !tv.withdrawals.isEmpty());
        assertEquals(1, tv.withdrawals.size());
        KeyValues bye = tv.withdrawals.get(0).kv();
        assertEquals(Protocol.BYE_USER, bye.get("reason", ""));
        assertEquals(tv.conns.get(0).hello.kv().get("id", ""), bye.get("id", ""));
        assertNotNull(ProtocolFields.waitId(bye));
        assertEquals(ProtocolFields.waitId(tv.conns.get(tv.conns.size() - 1).hello.kv()), ProtocolFields.waitId(bye));
    }

    /** 检视 P1 / m1：切换中（Y 握手挂起）点停止 → X 收到 BYE user，Y 上不留活连接，之后不再请求 Y。 */
    @Test
    public void stopDuringSwitchLeavesNoCandidate() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.HOLD;
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        session.stopByUser("测试");
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        await("X 收到 BYE", 2000, () -> xc.byeReason() != null);
        assertEquals(Protocol.BYE_USER, xc.byeReason());
        y.hold.countDown();
        Thread.sleep(1500);
        assertEquals("Y 不再有新请求", 1, y.hellos.get());
        TvConn yc = y.accepted();
        if (yc != null) assertTrue("Y 上不能留一条活连接", yc.closedByPeer || yc.socket.isClosed());
        session = null;
    }

    /**
     * 检视 m1：Y 握手刚成功、提交还在排队时停止 → 排队的提交照常执行并关掉 Y 的连接。
     * 控制线程在 shutdown 之后必须保留排队任务（Android 的 ScheduledThreadPoolExecutor 在策略为 false 时会全部丢掉）。
     */
    @Test
    public void stopWhileCommitQueuedClosesCandidate() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        assertTrue("控制线程 shutdown 后要执行已排队的任务", session.keepsQueuedTasksAfterShutdown());
        y.policy = Policy.HOLD;
        session.testAfterCandidateClaim = () -> session.stopByUser("测试");
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        y.hold.countDown();
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertTrue(cb.ended.byLocalUser());
        await("Y 被接受", 2000, () -> y.accepted() != null);
        TvConn yc = y.accepted();
        await("Y 的连接被关掉", 3000, () -> yc.closedByPeer || yc.socket.isClosed());
        assertEquals(Protocol.BYE_USER, yc.byeReason());
        await("X 收到 BYE", 2000, () -> xc.byeReason() != null);
        session = null;
    }

    /** 检视 P2：只剩 Y 时取消 = 停止，原因用 X 的；之后不再请求 Y。 */
    @Test
    public void cancelWhenOnlyCandidateLeftStops() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.NEED_CONFIRM;
        session.switchTo(y.target());
        await("Y 收到请求", 3000, () -> y.hellos.get() >= 1);
        xc.send(Message.kv(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_REPLACED)));
        await("只剩 Y", 3000, () -> session.status().onlyCandidateLeft());
        session.cancelSwitch();
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertEquals(EndReason.Kind.REPLACED, cb.ended.kind);
        int n = y.hellos.get();
        Thread.sleep(2500);
        assertTrue("结束后 Y 不再被请求: " + n + " -> " + y.hellos.get(), y.hellos.get() <= n + 1);
        session = null;
    }

    /** 检视 P3：切换到 Y 的途中改投 Z → Z 接上、X 收到 BYE switched、Y 不留连接。 */
    @Test
    public void retargetToZDuringSwitch() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        FakeTv z = new FakeTv("Z");
        TvConn xc = castOn(x);
        y.policy = Policy.HOLD;
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        session.switchTo(z.target());
        await("切到 Z", 4000, () -> session.status().phase == SessionStatus.Phase.CONNECTED
                && session.status().target.sameAddress(z.target()) && session.status().switching == null);
        await("X 收到 BYE", 2000, () -> xc.byeReason() != null);
        assertEquals(Protocol.BYE_SWITCHED, xc.byeReason());
        y.hold.countDown();
        Thread.sleep(1500);
        assertEquals(1, y.hellos.get());
        TvConn yc = y.accepted();
        assertTrue("Y 不应有被接受的连接残留", yc == null || yc.closedByPeer || yc.socket.isClosed());
        assertTrue(session.status().target.sameAddress(z.target()));
    }

    /** 检视 P6：切换握手期间接上声音 → 提交后 Y 收到 1 条 AUDIO_FORMAT 和声音，控制器 audioOn。 */
    @Test
    public void enableAudioDuringSwitch() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.HOLD;
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        env.audioPermission = true;
        env.nextCapture = new FakeCapture();
        session.enableAudio();
        await("X 收到声音", 3000, () -> xc.count(Protocol.AUDIO_DATA) > 0);
        y.hold.countDown();
        await("Y 收到声音", 3000, () -> y.accepted() != null && y.accepted().count(Protocol.AUDIO_DATA) > 0);
        assertEquals(1, y.accepted().count(Protocol.AUDIO_FORMAT));
        assertTrue(session.currentConnection().cc.audioOn());
    }

    /** 检视 P7 / m2：切换到 Y 的途中又选了当前电视 X → 按取消切换处理，不留停摆的切换。 */
    @Test
    public void switchToCurrentDuringSwitchCancels() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.NEED_CONFIRM;
        session.switchTo(y.target());
        await("Y 收到请求", 3000, () -> y.hellos.get() >= 2);
        session.switchTo(x.target());
        await("切换取消", 2000, () -> session.status().switching == null);
        assertTrue(session.notice().text, session.notice().text.equals("已取消切换，仍在投「X」"));
        int n = y.hellos.get();
        Thread.sleep(1500);
        assertTrue("取消后不再请求 Y: " + n + " -> " + y.hellos.get(), y.hellos.get() <= n + 1);
        assertEquals(SessionStatus.Phase.CONNECTED, session.status().phase);
        assertStillReceiving(xc, 300);
        assertNull(xc.byeReason());
    }

    /** 检视 m2：只剩 Y（X 已断）时选 X 不动这次切换，Y 照常尝试。 */
    @Test
    public void switchToGoneCurrentRetargetsToIt() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.NEED_CONFIRM;
        session.switchTo(y.target());
        await("Y 收到请求", 3000, () -> y.hellos.get() >= 1);
        xc.send(Message.kv(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_REPLACED)));
        await("只剩 Y", 3000, () -> session.status().onlyCandidateLeft());
        // m7 定论：只剩 Y 时再点已断开的 X = 改选目标：放弃 Y，重新连 X
        int xHellos = x.hellos.get();
        session.switchTo(x.target());
        await("X 收到新的请求", 3000, () -> x.hellos.get() > xHellos);
        await("接上 X", 4000, () -> session.status().phase == SessionStatus.Phase.CONNECTED
                && session.status().switching == null && session.status().target.sameAddress(x.target()));
        int n = y.hellos.get();
        Thread.sleep(1500);
        assertEquals("不再请求 Y", n, y.hellos.get());
        assertEquals(2, x.acceptedCount());
        assertTrue(session.notice().text, session.notice().text.equals("已重新连上「X」"));
    }

    /** 检视 P8：握手期间改填充 → Y 收到补发的 VIEW。 */
    @Test
    public void fitChangedDuringHandshakeIsResent() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        y.policy = Policy.HOLD;
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        session.setFit(Protocol.FIT_COVER);
        await("X 收到 VIEW", 2000, () -> xc.count(Protocol.VIEW) > 0);
        y.hold.countDown();
        await("Y 收到补发的 VIEW", 3000, () -> y.accepted() != null && y.accepted().count(Protocol.VIEW) > 0);
    }

    /**
     * 检视 m3：X 重连握手卡住时 Y 握手成功（置 xSuperseded），同一瞬间改投 Z（Z 拒绝）→ X 的重连仍被接回，
     * 不停在「重连中」。
     */
    @Test
    public void retargetWhileCommitQueuedKeepsOldReconnecting() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        FakeTv z = new FakeTv("Z");
        TvConn xc = castOn(x);
        y.policy = Policy.HOLD;
        z.policy = Policy.DENIED;
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        x.policy = Policy.STALL;
        xc.close();
        await("X 的重连握手卡住", 4000, () -> x.hellos.get() == 2);
        x.policy = Policy.ACCEPT;
        // Y 仍有效时已取到本次握手，关闭前改投 Z：doSwitchTo(Z) 排在 Y 的提交前。
        session.testAfterCandidateClaim = () -> session.switchTo(z.target());
        y.hold.countDown();
        await("Z 拒绝", 4000, () -> z.hellos.get() >= 1 && session.status().switching == null);
        await("X 重连上", 4000, () -> x.acceptedCount() == 2
                && session.status().phase == SessionStatus.Phase.CONNECTED);
        assertTrue(session.status().target.sameAddress(x.target()));
        TvConn yc = y.accepted();
        assertTrue("Y 的连接被关掉", yc == null || yc.closedByPeer || yc.socket.isClosed());
    }

    /** 检视 m14：HELLO_ACK 的 tvId 写进历史（普通连接按冲突规则更新，切换成功随记录写入）。 */
    @Test
    public void helloAckTvIdGoesToHistory() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        x.tvId = "tv-x";
        y.tvId = "tv-y";
        castOn(x);
        assertEquals("tv-x", session.targetTvId());
        assertTrue(env.learnedTvIds.toString(), env.learnedTvIds.contains("X=tv-x"));
        session.switchTo(y.target());
        await("切到 Y", 4000, () -> session.status().target.sameAddress(y.target())
                && session.status().switching == null);
        assertEquals("tv-y", session.targetTvId());
        assertTrue(env.rememberedTvIds.contains("tv-y"));
    }

    /** 检视 m6：轻提示按序号取、只取近几秒的。 */
    @Test
    public void noticesBySeqAndAge() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        castOn(x);
        session.switchTo(y.target());
        await("切到 Y", 4000, () -> session.status().target.sameAddress(y.target())
                && session.status().switching == null);
        List<MirrorSession.Notice> all = session.notices(0, 5000);
        assertEquals(1, all.size());
        assertTrue(all.get(0).text.equals("已切换到「Y」"));
        assertTrue(session.notices(session.lastNoticeSeq(), 5000).isEmpty());
        Thread.sleep(50);
        assertTrue("旧提示不再显示", session.notices(0, 10).isEmpty());
    }

    /** 检视 P4：X 的重连预算用完、Y 还在等，随后 Y 拒绝 → 结束原因「切换失败且旧电视已断」。约 35 秒。 */
    @Test
    public void oldBudgetExhaustedThenCandidateDenied() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        castOn(x);
        y.policy = Policy.NEED_CONFIRM;
        session.switchTo(y.target());
        await("Y 收到请求", 3000, () -> y.hellos.get() >= 1);
        x.close();
        await("只剩 Y", 40000, () -> session.status().onlyCandidateLeft());
        assertNull(cb.ended);
        y.policy = Policy.DENIED;
        assertTrue(cb.endLatch.await(5, TimeUnit.SECONDS));
        assertEquals(EndReason.Kind.SWITCH_FAILED_OLD_LOST, cb.ended.kind);
        session = null;
    }
    @Test
    public void vdLostEndsCurrentSessionWithWireReason() throws Exception {
        FakeTv x = new FakeTv("X");
        TvConn xc = castOn(x);
        session.onVdLost();
        await("电视收到 vd_lost", 3000, () -> xc.byeReason() != null);
        assertEquals(Protocol.BYE_VD_LOST, xc.byeReason());
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertEquals(EndReason.Kind.VD_LOST, cb.ended.kind);
        assertEquals(1, x.hellos.get());
    }

    @Test
    public void untrustedDisplaySleepWaitsForWakeAndReusesSources() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeVd vd = castVdOn(x);
        session.onVdDisplayPowerChanged(false);
        await("进入重连中", 3000, () -> session.phase() == SessionStatus.Phase.RECONNECTING);
        assertEquals(1, x.hellos.get());
        session.onVdDisplayPowerChanged(true);
        await("唤醒重新连上", 3000, () -> x.hellos.get() == 2
                && session.phase() == SessionStatus.Phase.CONNECTED);
        assertEquals(1, vd.count("vd.configure"));
        assertEquals(0, vd.count("vd.release(false)"));
        assertEquals(1, env.createAudioCalls.get());
    }

    /** 检视 m2：虚拟屏关着时暂停计时、不重连，「已等」不增长。 */
    @Test
    public void displayOffPausesReconnectClock() throws Exception {
        FakeTv x = new FakeTv("X");
        castVdOn(x);
        session.onVdDisplayPowerChanged(false);
        // 断开旧连接和暂停计时都在控制线程上做，中间有一小段「已进重连、还没暂停」：等计时停住再取值
        await("进入重连中并暂停计时", 3000, () -> session.phase() == SessionStatus.Phase.RECONNECTING
                && session.status().waitedMs == 0);
        long first = session.status().waitedMs;
        Thread.sleep(1500);
        assertEquals("关屏期间不累计等待", first, session.status().waitedMs);
        assertEquals("关屏期间不重连", 1, x.hellos.get());
    }

    /** 检视 m2：首次连上之前收到 OFF → 连上后按关屏处理（断开、进重连、计时暂停），ON 后重新连上。 */
    @Test
    public void displayOffBeforeFirstCastAppliesAfterConnect() throws Exception {
        FakeTv x = new FakeTv("X");
        x.policy = Policy.HOLD;
        startVdOn(x);
        await("X 收到 HELLO", 3000, () -> x.hellos.get() == 1);
        session.onVdDisplayPowerChanged(false);
        Thread.sleep(100);
        x.hold.countDown();
        await("连上后按关屏进重连", 5000, () -> x.acceptedCount() == 1
                && session.phase() == SessionStatus.Phase.RECONNECTING);
        long first = session.status().waitedMs;
        Thread.sleep(1200);
        assertEquals(first, session.status().waitedMs);
        assertEquals(1, x.hellos.get());
        session.onVdDisplayPowerChanged(true);
        await("唤醒后重新连上", 5000, () -> x.hellos.get() == 2
                && session.phase() == SessionStatus.Phase.CONNECTED);
    }

    // ---------------- 检视 M5：单独投 App 的会话级路径 ----------------

    private final List<String> vdOrder = new CopyOnWriteArrayList<>();

    /** 带单独投来源（和一个声音采集）开始投 X，等到 X 收到画面。 */
    private FakeVd castVdOn(FakeTv x) throws InterruptedException {
        FakeVd vd = startVdOn(x);
        await("X 接受", 5000, () -> x.accepted() != null);
        TvConn xc = x.accepted();
        await("X 收到画面", 5000, () -> xc.count(Protocol.VIDEO_DATA) > 3);
        await("状态变成已连接", 2000, () -> session.status().phase == SessionStatus.Phase.CONNECTED);
        return vd;
    }

    private FakeVd startVdOn(FakeTv x) {
        return startVdOn(x, true);
    }

    private FakeVd startVdOn(FakeTv x, boolean frames) {
        env = new FakeEnv();
        env.video.frames = frames;
        FakeVd vd = new FakeVd(vdOrder);
        env.vdSource = vd;
        env.video.order = vdOrder;
        FakeCapture cap = new FakeCapture();
        cap.order = vdOrder;
        env.audioPermission = true;
        env.nextCapture = cap;
        session = new MirrorSession(env, x.target(), Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080, true, cb);
        session.start();
        return vd;
    }

    private static int indexOf(List<String> order, String call) {
        int i = order.indexOf(call);
        assertTrue("应调用过 " + call + "：" + order, i >= 0);
        return i;
    }

    /** 停止投屏：先执行来源的 StopPlan（暂停、任务退到手机后台、释放虚拟屏），再停编码、最后放掉声音（不外放）。 */
    @Test
    public void vdStopReleasesSourceBeforeEncoderAndAudio() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeVd vd = castVdOn(x);
        session.stopByUser("测试");
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        int release = indexOf(vdOrder, "vd.release(false)");
        assertTrue("虚拟屏先于编码停止：" + vdOrder, release < indexOf(vdOrder, "video.stop"));
        assertTrue("虚拟屏先于声音停止：" + vdOrder, release < indexOf(vdOrder, "capture.end"));
        assertEquals(1, vd.count("vd.release(false)"));
        assertEquals(EndReason.CODE_VD_STOPPED, cb.ended.code);
        assertEquals("已停止投屏，「哔哩哔哩」已退到手机后台", SessionUi.localStopSnack(cb.ended));
        // 假电视在自己的线程上读，会话结束时它可能还没读到
        await("电视收到 BYE", 3_000, () -> x.accepted().byeReason() != null);
        assertEquals(Protocol.BYE_USER, x.accepted().byeReason());
        session = null;
    }

    /** V27（协调者定论）：App 在手机上时停止，轻提示说它留在手机上，不写「已关闭」。 */
    @Test
    public void vdStopWhileAppOnPhoneKeepsItOnPhone() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeVd vd = castVdOn(x);
        vd.location = Location.PHONE;
        session.stopByUser("测试");
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertEquals(EndReason.CODE_VD_STOPPED_ON_PHONE, cb.ended.code);
        assertEquals("已停止投屏，「哔哩哔哩」留在手机上", SessionUi.localStopSnack(cb.ended));
        assertEquals(1, vd.count("vd.release(false)"));
        session = null;
    }

    /** 移回手机：来源按 moveToPhone=true 收尾，电视收到 BYE user。 */
    @Test
    public void vdMoveToPhonePassesMoveFlag() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeVd vd = castVdOn(x);
        session.moveVdToPhone();
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertEquals(1, vd.count("vd.release(true)"));
        assertEquals(0, vd.count("vd.release(false)"));
        assertTrue(indexOf(vdOrder, "vd.release(true)") < indexOf(vdOrder, "video.stop"));
        assertEquals(EndReason.CODE_VD_MOVED, cb.ended.code);
        assertEquals("「哔哩哔哩」已移回手机，电视停止了投屏", SessionUi.localStopSnack(cb.ended));
        await("X 收到 BYE", 3000, () -> x.accepted().byeReason() != null);
        assertEquals(Protocol.BYE_USER, x.accepted().byeReason());
        session = null;
    }

    /** A20：换电视只换连接，单独投来源不释放、不重新开始、源尺寸只定一次。 */
    @Test
    public void vdSwitchKeepsSource() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        FakeVd vd = castVdOn(x);
        y.policy = Policy.HOLD;
        session.switchTo(y.target());
        await("Y 收到 HELLO", 3000, () -> y.hellos.get() == 1);
        assertEquals("提交前不动来源", 0, vd.count("vd.release(false)") + vd.count("vd.release(true)"));
        y.hold.countDown();
        await("X 收到 BYE switched", 3000, () -> Protocol.BYE_SWITCHED.equals(x.accepted().byeReason()));
        await("Y 收到画面", 3000, () -> y.accepted() != null && y.accepted().count(Protocol.VIDEO_DATA) > 3);
        assertEquals("提交后也不动来源", 0, vd.count("vd.release(false)") + vd.count("vd.release(true)"));
        assertEquals(1, vd.count("vd.start"));
        assertEquals(1, vd.count("vd.configure"));
        assertEquals(1, env.createVideoCalls.get());
        assertEquals(1, env.createAudioCalls.get());
    }

    /** 首帧前（电视已接受、还没收到画面）后台服务没了：电视收到 vd_lost，结果是 VD_LOST。 */
    @Test
    public void vdLostBeforeFirstFrameSendsWireReason() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeVd vd = startVdOn(x, false);
        await("X 接受", 5000, () -> x.accepted() != null);
        TvConn xc = x.accepted();
        session.onVdLost();
        await("电视收到 vd_lost", 3000, () -> xc.byeReason() != null);
        assertEquals(Protocol.BYE_VD_LOST, xc.byeReason());
        for (Message m : xc.in) {
            assertFalse("首帧前不应有关键帧", m.type == Protocol.VIDEO_DATA && m.hasFlag(Protocol.FLAG_KEY_FRAME));
        }
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertEquals(EndReason.Kind.VD_LOST, cb.ended.kind);
        assertEquals(1, vd.count("vd.release(false)"));
        session = null;
    }

    /** 还没连上（电视在等确认）时后台服务没了：撤回等确认请求，结果是 VD_LOST。 */
    @Test
    public void vdLostWhileWaitingConfirmWithdrawsRequest() throws Exception {
        FakeTv x = new FakeTv("X");
        x.policy = Policy.NEED_CONFIRM;
        FakeVd vd = startVdOn(x);
        await("首次连接等确认", 3000, () -> session.status().phase == SessionStatus.Phase.WAIT_CONFIRM);
        session.onVdLost();
        assertWithdrawal(x);
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertEquals(EndReason.Kind.VD_LOST, cb.ended.kind);
        assertEquals("没连上过也要收尾来源", 1, vd.count("vd.release(false)"));
        session = null;
    }

    // ---------------- 地址换了主人（第 70 节） ----------------

    private static final String TV_X = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";
    private static final String TV_Y = "b7c10000-0000-4000-8000-000000000002";

    /** 要投 X，那个地址上接话的却是记录里的 Y：一帧都不发，断开；X 在新地址出现后投过去。 */
    @Test
    public void addressTakenByAnotherTvIsNeverCastTo() throws Exception {
        FakeTv y = new FakeTv("Y");
        FakeTv x = new FakeTv("X");
        y.tvId = TV_Y;
        x.tvId = TV_X;
        env = new FakeEnv();
        env.anotherId = TV_Y;
        session = new MirrorSession(env, y.target().withId(TV_X), Protocol.MODE_LOW_LATENCY, Protocol.FIT_CONTAIN, 1080, true, cb);
        session.start();
        await("Y 那边断开", 3000, () -> y.accepted() != null && y.accepted().byeReason() != null);
        assertEquals("一帧都没给 Y", 0, y.accepted().count(Protocol.VIDEO_DATA));
        Thread.sleep(2_500);
        assertEquals("没再去连 Y", 1, y.hellos.get());
        assertEquals("照旧等着", SessionStatus.Phase.CONNECTING, session.status().phase);
        assertTrue(env.learnedTvIds.isEmpty() && env.remembered.isEmpty());
        env.foundAt = x.target().withId(TV_X);
        await("投到 X", 5000, () -> x.accepted() != null && x.accepted().count(Protocol.VIDEO_DATA) > 3);
        assertEquals(x.port(), session.status().target.port);
        assertEquals(1, y.hellos.get());
    }

    /** 正投着，路由器重启、地址对调：自动重连接到了 Y，也不能投过去。 */
    @Test
    public void reconnectNeverLandsOnAnotherTv() throws Exception {
        FakeTv x = new FakeTv("X");
        x.tvId = TV_X;
        TvConn xc = castOn(x);
        env.anotherId = TV_Y;
        x.tvId = TV_Y; // 同一个地址，换成 Y 在答
        xc.close();
        await("重连接到 Y，又断开", 6000, () -> x.acceptedCount() == 2 && x.accepted().byeReason() != null);
        assertEquals(0, x.accepted().count(Protocol.VIDEO_DATA));
        FakeTv moved = new FakeTv("X");
        moved.tvId = TV_X;
        env.foundAt = moved.target().withId(TV_X);
        await("接着投到搬了家的 X", 8000, () -> moved.accepted() != null && moved.accepted().count(Protocol.VIDEO_DATA) > 3);
        assertEquals(2, x.hellos.get());
    }

    /** 切换也一样；Y 正忙着要确认时，把请求撤掉，也不按「X 回绝了」记。 */
    @Test
    public void switchNeverLandsOnAnotherTv() throws Exception {
        FakeTv z = new FakeTv("Z");
        FakeTv y = new FakeTv("Y");
        FakeTv x = new FakeTv("X");
        TvConn zc = castOn(z);
        y.tvId = TV_Y;
        x.tvId = TV_X;
        y.policy = Policy.NEED_CONFIRM;
        env.anotherId = TV_Y;
        session.switchTo(y.target().withId(TV_X));
        await("撤掉 Y 上的询问", 4000, () -> !y.withdrawals.isEmpty());
        assertEquals(0, env.rejections.get());
        assertStillReceiving(zc, 2_500);
        assertEquals(1, y.hellos.get());
        assertNotNull("还在等 X", session.status().switching);
        env.foundAt = x.target().withId(TV_X);
        await("切到 X", 5000, () -> x.accepted() != null && x.accepted().count(Protocol.VIDEO_DATA) > 3);
        await("Z 收到结束", 3000, () -> zc.byeReason() != null);
        assertEquals(x.port(), session.status().target.port);
    }

    @Test
    public void switchAcceptedByAnotherTvIsDropped() throws Exception {
        FakeTv z = new FakeTv("Z");
        FakeTv y = new FakeTv("Y");
        TvConn zc = castOn(z);
        y.tvId = TV_Y;
        env.anotherId = TV_Y;
        session.switchTo(y.target().withId(TV_X));
        await("Y 接受后被断开", 4000, () -> y.accepted() != null && y.accepted().byeReason() != null);
        assertEquals(0, y.accepted().count(Protocol.VIDEO_DATA));
        assertStillReceiving(zc, 300);
        assertNull(zc.byeReason());
    }

    /** 第一次连就被 Y 拦下要确认（真电视上最常走的）：撤掉询问，不再碰它，照旧等 X。 */
    @Test
    public void firstConnectRejectedByAnotherTv() throws Exception {
        FakeTv y = new FakeTv("Y");
        FakeTv x = new FakeTv("X");
        y.tvId = TV_Y;
        x.tvId = TV_X;
        y.policy = Policy.NEED_CONFIRM;
        env = new FakeEnv();
        env.anotherId = TV_Y;
        session = new MirrorSession(env, y.target().withId(TV_X), Protocol.MODE_LOW_LATENCY, Protocol.FIT_CONTAIN, 1080, true, cb);
        session.start();
        await("撤掉 Y 上的询问", 4000, () -> !y.withdrawals.isEmpty());
        Thread.sleep(2_500);
        assertEquals("没再去连 Y", 1, y.hellos.get());
        assertEquals("不按 X 回绝了记", 0, env.rejections.get());
        assertEquals(SessionStatus.Phase.CONNECTING, session.status().phase);
        env.foundAt = x.target().withId(TV_X);
        await("投到 X", 5000, () -> x.accepted() != null && x.accepted().count(Protocol.VIDEO_DATA) > 3);
        assertEquals(1, y.hellos.get());
    }

    /** 投着的时候地址换给了 Y，重连时 Y 要确认。 */
    @Test
    public void reconnectRejectedByAnotherTv() throws Exception {
        FakeTv x = new FakeTv("X");
        x.tvId = TV_X;
        TvConn xc = castOn(x);
        env.anotherId = TV_Y;
        x.tvId = TV_Y;
        x.policy = Policy.NEED_CONFIRM;
        xc.close();
        await("撤掉 Y 上的询问", 6000, () -> !x.withdrawals.isEmpty());
        Thread.sleep(2_500);
        assertEquals("只碰了 Y 一次", 2, x.hellos.get());
        assertEquals(0, env.rejections.get());
        FakeTv moved = new FakeTv("X");
        moved.tvId = TV_X;
        env.foundAt = moved.target().withId(TV_X);
        await("接着投到搬了家的 X", 8000, () -> moved.accepted() != null && moved.accepted().count(Protocol.VIDEO_DATA) > 3);
    }

    /** 扫码、手填只知道地址：那里是谁就投谁，不断开；之后重连认的就是这一台。 */
    @Test
    public void addressOnlyTargetCastsToWhoeverIsThere() throws Exception {
        FakeTv y = new FakeTv("Y");
        y.tvId = TV_Y;
        env = new FakeEnv();
        env.anotherId = TV_Y;
        session = new MirrorSession(env, y.target(), Protocol.MODE_LOW_LATENCY, Protocol.FIT_CONTAIN, 1080, true, cb);
        session.start();
        await("投到 Y", 5000, () -> y.accepted() != null && y.accepted().count(Protocol.VIDEO_DATA) > 3);
        assertEquals(TV_Y, session.status().target.tvId);
        assertEquals(1, y.hellos.get());
        assertFalse(env.metAnother);
    }

    /** 报的编号没见过（重装过）：照投，记的时候要知道原来想投的是哪一条。 */
    @Test
    public void newIdIsCastAndRecordedAgainstTheWantedTv() throws Exception {
        FakeTv x = new FakeTv("X");
        x.tvId = "c8d20000-0000-4000-8000-000000000003";
        env = new FakeEnv();
        env.anotherId = TV_Y;
        session = new MirrorSession(env, x.target().withId(TV_X), Protocol.MODE_LOW_LATENCY, Protocol.FIT_CONTAIN, 1080, true, cb);
        session.start();
        await("投到 X", 5000, () -> x.accepted() != null && x.accepted().count(Protocol.VIDEO_DATA) > 3);
        assertEquals(Collections.singletonList(TV_X + ">" + x.tvId), env.wanted);
        assertEquals(x.tvId, session.status().target.tvId);
    }

    @Test public void displayOffEndsPendingConfirmationAndWakeStartsFresh() throws Exception {
        FakeTv x = new FakeTv("X");
        castVdOn(x);
        x.policy = Policy.NEED_CONFIRM;
        x.accepted().close();
        await("重连等确认", 5000, () -> session.status().failure == ConnectFailure.NEED_CONFIRM);
        session.onVdDisplayPowerChanged(false);
        await("暂停重连撤回确认", 3000, () -> x.withdrawals.size() == 1);
        session.onVdDisplayPowerChanged(true);
        await("唤醒后等确认", 3000, () -> session.status().failure == ConnectFailure.NEED_CONFIRM);
        assertEquals(1, x.withdrawals.size());
        session.stopByUser("测试");
        await("单独撤回本轮", 3000, () -> x.withdrawals.size() == 2);
    }

    /** 调用线程在首连判断后挂起，控制线程完成首连、掉线，重新发出 HELLO。 */
    private void delayedRetarget(FakeTv x, FakeTv y, Policy reconnect) throws Exception {
        x.policy = Policy.HOLD;
        y.policy = Policy.NEED_CONFIRM;
        startOn(x);
        await("首次握手", 3000, () -> x.hellos.get() == 1);
        session.testBeforeFirstRetarget = () -> {
            try {
                x.hold.countDown();
                await("首连完成", 3000, () -> session.phase() == SessionStatus.Phase.CONNECTED);
                x.hold = new CountDownLatch(1);
                x.policy = reconnect;
                x.accepted().close();
                await("新一轮已发 HELLO", 4000, () -> x.hellos.get() == 2);
                if (reconnect == Policy.NEED_CONFIRM || reconnect == Policy.BUSY) {
                    ConnectFailure expected = reconnect == Policy.BUSY ? ConnectFailure.BUSY : ConnectFailure.NEED_CONFIRM;
                    await("新一轮在等确认或排队", 3000, () -> session.status().failure == expected);
                }
            } catch (IOException | InterruptedException e) {
                throw new AssertionError(e);
            }
        };
        session.switchTo(y.target());
    }

    @Test public void delayedFirstRetargetDoesNotCloseReconnectSocket() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        delayedRetarget(x, y, Policy.HOLD);
        x.hold.countDown();
        await("X 的第二次握手仍能成功", 3000, () -> session.phase() == SessionStatus.Phase.CONNECTED);
        assertEquals(2, x.hellos.get());
    }

    @Test public void delayedFirstRetargetDoesNotWithdrawReconnectConfirmation() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        delayedRetarget(x, y, Policy.NEED_CONFIRM);
        await("切换候选与旧电视都在等确认", 4000, () -> y.hellos.get() > 0 && x.hellos.get() >= 3);
        assertTrue("首连的撤回不能清掉重连的请求", x.withdrawals.isEmpty());
        session.stopByUser("测试");
        assertWithdrawal(x);
        assertWithdrawal(y);
    }

    @Test public void busyReconnectSurvivesDelayedFirstRetarget() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        delayedRetarget(x, y, Policy.BUSY);
        await("重连排队且候选在等确认", 4000, () -> {
            SessionStatus status = session.status();
            return status.failure == ConnectFailure.BUSY && status.switching != null
                    && status.switching.phase == SessionStatus.Phase.WAIT_CONFIRM;
        });
        assertTrue(x.withdrawals.isEmpty());
        session.stopByUser("测试");
        assertWithdrawal(x);
        assertWithdrawal(y);
    }

    @Test public void busyFirstRetargetWithdrawsOnce() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        x.policy = Policy.BUSY;
        startOn(x);
        await("首连排队", 3000, () -> session.phase() == SessionStatus.Phase.BUSY);
        session.switchTo(y.target());
        assertWithdrawal(x);
        await("改投成功", 3000, () -> y.accepted() != null && y.accepted().count(Protocol.VIDEO_DATA) > 0);
        assertEquals(1, x.withdrawals.size());
        assertTrue(y.withdrawals.isEmpty());
    }

    @Test public void busyCandidateCancelWithdrawsOnceAndKeepsCasting() throws Exception {
        FakeTv x = new FakeTv("X");
        TvConn xc = castOn(x);
        FakeTv y = new FakeTv("Y");
        y.policy = Policy.BUSY;
        session.switchTo(y.target());
        await("候选排队", 3000, () -> {
            SessionStatus.Switching sw = session.status().switching;
            return sw != null && sw.phase == SessionStatus.Phase.BUSY;
        });
        session.cancelSwitch();
        session.cancelSwitch();
        assertWithdrawal(y);
        await("取消完成", 2000, () -> session.status().switching == null);
        assertStillReceiving(xc, 150);
        assertTrue(x.withdrawals.isEmpty());
        assertEquals(1, y.withdrawals.size());
    }

    @Test public void busyReconnectWithdrawsOnlyOnCommit() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        x.policy = Policy.BUSY;
        xc.close();
        await("重连排队", 4000, () -> session.status().failure == ConnectFailure.BUSY);
        y.policy = Policy.HOLD;
        session.switchTo(y.target());
        await("候选握手中", 2000, () -> y.hellos.get() == 1);
        assertTrue(x.withdrawals.isEmpty());
        y.hold.countDown();
        await("候选接上", 3000, () -> y.accepted() != null && y.accepted().count(Protocol.VIDEO_DATA) > 0);
        assertWithdrawal(x);
        assertTrue(y.withdrawals.isEmpty());
    }

    /** 收到了拒绝，但还没交给 RetryPolicy 就发生撤回。 */
    @Test public void busyFirstStopBeforeRegistration() throws Exception {
        FakeTv x = new FakeTv("X");
        x.policy = Policy.BUSY;
        FakeEnv fake = new FakeEnv();
        fake.onRejection = () -> session.stopByUser("取消首连");
        startOn(x, fake);
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertWithdrawal(x);
    }

    @Test public void busyReconnectStopBeforeRegistration() throws Exception {
        FakeTv x = new FakeTv("X");
        TvConn xc = castOn(x);
        x.policy = Policy.BUSY;
        env.onRejection = () -> session.stopByUser("取消重连");
        xc.close();
        assertTrue(cb.endLatch.await(4, TimeUnit.SECONDS));
        assertWithdrawal(x);
    }

    @Test public void busyCandidateCancelBeforeRegistration() throws Exception {
        FakeTv x = new FakeTv("X");
        castOn(x);
        FakeTv y = new FakeTv("Y");
        y.policy = Policy.BUSY;
        env.onRejection = () -> session.cancelSwitch();
        session.switchTo(y.target());
        assertWithdrawal(y);
        await("取消完成", 2000, () -> session.status().switching == null);
        assertTrue(x.withdrawals.isEmpty());
    }

    @Test public void busyThenConfirmCandidateRetargetWithdrawsOnce() throws Exception {
        FakeTv x = new FakeTv("X");
        castOn(x);
        FakeTv y = new FakeTv("Y");
        FakeTv z = new FakeTv("Z");
        y.script.add(Policy.BUSY);
        y.policy = Policy.NEED_CONFIRM;
        env.onRejection = () -> {
            if (env.rejections.get() == 2) session.switchTo(z.target());
        };
        session.switchTo(y.target());
        await("改投完成", 4000, () -> z.accepted() != null && z.accepted().count(Protocol.VIDEO_DATA) > 0);
        assertEquals(2, y.hellos.get());
        assertEquals(waitId(y, 0), waitId(y, 1));
        assertFalse(waitId(x, 0).equals(waitId(y, 0)));
        assertWithdrawal(y);
        assertTrue(x.withdrawals.isEmpty());
    }

    @Test public void busyThenConfirmFirstStopWithdrawsOnce() throws Exception {
        FakeTv x = new FakeTv("X");
        x.script.add(Policy.BUSY);
        x.policy = Policy.NEED_CONFIRM;
        startOn(x);
        await("首连排队后等确认", 4000, () -> session.phase() == SessionStatus.Phase.WAIT_CONFIRM);
        assertTrue(x.withdrawals.isEmpty());
        session.stopByUser("测试");
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertWithdrawal(x);
    }

    @Test public void busyReconnectSleepAndWakeHaveSeparateWithdrawals() throws Exception {
        FakeTv x = new FakeTv("X");
        castVdOn(x);
        x.policy = Policy.BUSY;
        x.accepted().close();
        await("重连排队", 4000, () -> session.status().failure == ConnectFailure.BUSY);
        session.onVdDisplayPowerChanged(false);
        assertWithdrawal(x);
        x.policy = Policy.NEED_CONFIRM;
        session.onVdDisplayPowerChanged(true);
        await("唤醒等确认", 3000, () -> session.status().failure == ConnectFailure.NEED_CONFIRM);
        assertEquals(1, x.withdrawals.size());
        session.stopByUser("测试");
        await("新一轮单独撤回", 3000, () -> x.withdrawals.size() == 2);
    }

    @Test public void droppedHandshakeIsNotARequestToWithdraw() throws Exception {
        FakeTv x = new FakeTv("X");
        x.policy = Policy.DROP;
        startOn(x);
        await("握手无应答", 3000, () -> session.status().failure == ConnectFailure.HANDSHAKE);
        session.stopByUser("测试");
        assertTrue(cb.endLatch.await(3, TimeUnit.SECONDS));
        assertEquals(0, env.rejections.get());
        assertTrue(x.withdrawals.isEmpty());
    }

    private static void awaitGate(CountDownLatch gate) {
        try {
            assertTrue(gate.await(8, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** Y 的提交已排队。直到 Z 也握手成功才允许控制线程处理 Y，此时丢弃 Y 不可清掉 Z 的打断标志。 */
    @Test public void staleCommitCannotReleaseNewCandidateClaim() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        FakeTv z = new FakeTv("Z");
        castVdOn(x);
        CountDownLatch claimedZ = new CountDownLatch(1);
        CountDownLatch releaseZ = new CountDownLatch(1);
        session.testAfterCandidateClaim = () -> {
            session.testAfterCandidateClaim = () -> {
                claimedZ.countDown();
                awaitGate(releaseZ);
            };
            session.switchTo(z.target());
        };
        cb.onChange = () -> {
            SessionStatus.Switching sw = session.status().switching;
            if (sw != null && sw.to.sameAddress(z.target())) awaitGate(claimedZ);
        };
        session.switchTo(y.target());
        try {
            assertTrue(claimedZ.await(3, TimeUnit.SECONDS));
            await("Y 的迟到提交已被丢弃", 2000, () -> y.accepted() != null && y.accepted().closedByPeer);
            session.onVdDisplayPowerChanged(false);
            session.onVdDisplayPowerChanged(true);
            // 唤醒任务会排一次立即重连。分两次过控制队列，确保连这次重连也已经处理。
            session.captureNotice("唤醒完成", false);
            await("处理唤醒", 2000, () -> session.notice() != null && "唤醒完成".equals(session.notice().text));
            session.captureNotice("重连完成", false);
            await("处理重连", 2000, () -> "重连完成".equals(session.notice().text));
            assertEquals("Z 正要提交，不应再握手 X", 1, x.hellos.get());
        } finally {
            releaseZ.countDown();
        }
        await("Z 恢复投屏", 3000, () -> z.accepted() != null && z.accepted().count(Protocol.VIDEO_DATA) > 0);
        assertEquals(1, z.hellos.get());
    }

    /** 改投排在 X 握手后面。即使还没换代，Y 也已取消，不得打断 X 来加速 Z。 */
    @Test public void retargetBeforeClaimLeavesBlockedHandshakeAlone() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        FakeTv z = new FakeTv("Z");
        TvConn xc = castOn(x);
        y.policy = Policy.HOLD;
        z.policy = Policy.DENIED;
        session.switchTo(y.target());
        await("Y 正在握手", 3000, () -> y.hellos.get() == 1);
        x.policy = Policy.HOLD;
        xc.close();
        await("X 第二次握手", 4000, () -> x.hellos.get() == 2);
        session.testBeforeCandidateAccepted = c -> session.switchTo(z.target());
        y.hold.countDown();
        await("失效的 Y 立即关闭", 2000, () -> y.accepted() != null && y.accepted().closedByPeer);
        assertEquals(Protocol.BYE_USER, y.accepted().byeReason());
        assertEquals(0, z.hellos.get());
        x.hold.countDown();
        await("X 恢复且 Z 拒绝", 3000, () -> z.hellos.get() == 1 && session.status().switching == null
                && session.phase() == SessionStatus.Phase.CONNECTED);
        assertEquals(2, x.hellos.get());
    }

    /** Y 已握手，取消完成后 X 才掉线。等 Y 收到 BYE 后才放行 X 的第二次握手。 */
    @Test public void cancelledCandidateCannotInterruptLaterReconnect() throws Exception {
        FakeTv x = new FakeTv("X");
        FakeTv y = new FakeTv("Y");
        TvConn xc = castOn(x);
        CountDownLatch accepted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        session.testBeforeCandidateAccepted = c -> {
            accepted.countDown();
            awaitGate(release);
        };
        session.switchTo(y.target());
        try {
            assertTrue(accepted.await(3, TimeUnit.SECONDS));
            session.cancelSwitch();
            await("取消 Y 完成", 2000, () -> session.status().switching == null);
            x.policy = Policy.HOLD;
            xc.close();
            await("X 的第二次握手", 4000, () -> x.hellos.get() == 2);
        } finally {
            release.countDown();
        }
        await("只关 Y", 2000, () -> y.accepted() != null && y.accepted().closedByPeer);
        assertEquals(Protocol.BYE_USER, y.accepted().byeReason());
        x.hold.countDown();
        await("X 恢复投屏", 2000, () -> x.accepted() != null && x.accepted() != xc
                && x.accepted().count(Protocol.VIDEO_DATA) > 0);
        assertEquals(2, x.hellos.get());
        assertEquals(1, env.createVideoCalls.get());
    }

    private static String waitId(FakeTv tv, int attempt) {
        String id = ProtocolFields.waitId(tv.conns.get(attempt).hello.kv());
        assertNotNull(id);
        return id;
    }

    /** 控制队列在旧端尚未处理撤回时仍能响应；只让唤醒重连等 EOF，最长一秒。 */
    private void sleepHandoff(boolean timeout) throws Exception {
        FakeTv x = new FakeTv("X");
        castVdOn(x);
        x.policy = Policy.BUSY;
        x.accepted().close();
        await("重连排队", 4000, () -> session.status().failure == ConnectFailure.BUSY);
        assertFalse(waitId(x, 0).equals(waitId(x, 1)));
        x.holdWithdrawal = new CountDownLatch(1);
        session.onVdDisplayPowerChanged(false);
        assertWithdrawal(x);
        int before = x.hellos.get();
        x.policy = Policy.NEED_CONFIRM;
        session.onVdDisplayPowerChanged(true);
        session.captureNotice("控制队列可用", false);
        await("撤回中仍响应", 700, () -> session.notice() != null && "控制队列可用".equals(session.notice().text));
        assertEquals("旧端未关连接，暂缓唤醒 HELLO", before, x.hellos.get());
        if (!timeout) x.holdWithdrawal.countDown();
        await("有界交接后重连", timeout ? 2500 : 700,
                () -> session.status().failure == ConnectFailure.NEED_CONFIRM);
        assertFalse(waitId(x, 1).equals(waitId(x, before)));
        x.holdWithdrawal.countDown();
        session.stopByUser("测试");
        await("新一轮仍可撤回", 2000, () -> x.withdrawals.size() == 2);
        assertEquals(waitId(x, before), ProtocolFields.waitId(x.withdrawals.get(1).kv()));
    }

    @Test public void sleepHandoffWaitsForLegacyClose() throws Exception { sleepHandoff(false); }

    @Test public void sleepHandoffTimesOutWithoutBlockingControl() throws Exception { sleepHandoff(true); }

    @Test public void waitIdFitsHandshakeLimitWithoutCuttingUnicodeOrIdentity() throws Exception {
        FakeTv x = new FakeTv("X");
        x.policy = Policy.BUSY;
        startOn(x, new FakeEnv() {
            @Override public KeyValues helloBase() {
                return super.helloBase().put("name", "客厅📺".repeat(700)).put("model", "测试机");
            }
        });
        await("长名称仍可握手", 3000, () -> session.phase() == SessionStatus.Phase.BUSY);
        Message hello = x.conns.get(0).hello;
        assertTrue(hello.length <= Protocol.MAX_HANDSHAKE_PAYLOAD);
        assertTrue(hello.length > Protocol.MAX_HANDSHAKE_PAYLOAD - 4);
        assertFalse(hello.kv().get("name", "").contains("�"));
        assertEquals("测试机", hello.kv().get("model", ""));
        assertEquals(env.helloBase().get("id", ""), hello.kv().get("id", ""));
        session.stopByUser("测试");
        assertWithdrawal(x);
    }
}
