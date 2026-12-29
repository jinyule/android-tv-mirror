package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;

import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Connection 不依赖 Android 的部分：在 127.0.0.1 上用假电视测握手、打断、失败分类和控制消息。 */
public class ConnectionLoopbackTest {
    private final ServerSocket server;
    private Connection conn;

    public ConnectionLoopbackTest() throws IOException {
        server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
    }

    @After
    public void tearDown() throws IOException {
        if (conn != null) conn.close(null, 0);
        server.close();
    }

    private int port() {
        return server.getLocalPort();
    }

    private static final CongestionController.Actions NO_ACTIONS = new CongestionController.Actions() {
        @Override
        public void setVideoBitrate(int bps) {
        }

        @Override
        public void requestKeyFrame() {
        }

        @Override
        public void onEvent(String msg) {
        }
    };

    /** 记录回调的监听器。 */
    private static final class Events implements Connection.Listener {
        final BlockingQueue<String> q = new LinkedBlockingQueue<>();

        @Override
        public void onKeyFrameRequest(Connection c) {
            q.add("keyframe");
        }

        @Override
        public void onModeRequest(Connection c, String mode) {
            q.add("mode:" + mode);
        }

        @Override
        public void onViewRequest(Connection c, String fit) {
            q.add("view:" + fit);
        }

        @Override
        public void onCaps(Connection c, KeyValues caps) {
            q.add("caps:" + caps.get("maxFps", ""));
        }

        @Override
        public void onRemoteBye(Connection c, String reason) {
            q.add("bye:" + reason);
        }

        @Override
        public void onLost(Connection c, Exception e) {
            q.add("lost");
        }

        String next() throws InterruptedException {
            String s = q.poll(3, TimeUnit.SECONDS);
            assertNotNull("3 秒内没有收到回调", s);
            return s;
        }
    }

    private Connection open(Socket s, Events ev) throws IOException {
        KeyValues hello = new KeyValues().put("proto", Protocol.VERSION).put("name", "测试手机").put("mode",
                Protocol.MODE_LOW_LATENCY);
        return Connection.open(s, "127.0.0.1", port(), hello, Protocol.MODE_LOW_LATENCY, 1080, false, NO_ACTIONS, ev);
    }

    /** 假电视：接受一个连接，读前导和 HELLO，然后交给 body。 */
    private Thread fakeTv(AtomicReference<Message> helloOut, TvBody body) {
        Thread t = new Thread(() -> {
            try (Socket s = server.accept()) {
                MessageReader r = new MessageReader(s.getInputStream());
                MessageWriter w = new MessageWriter(s.getOutputStream());
                r.readPreamble();
                Message hello = r.read();
                if (helloOut != null) helloOut.set(hello);
                body.run(s, r, w);
            } catch (IOException | InterruptedException ignored) {
            }
        }, "假电视");
        t.setDaemon(true);
        t.start();
        return t;
    }

    interface TvBody {
        void run(Socket s, MessageReader r, MessageWriter w) throws IOException, InterruptedException;
    }

    /** 假电视主动回一个 PONG，让手机测出约 rttUs 的 RTT（t1 取现在往前 rttUs）。 */
    private static Message fakePong(long rttUs) {
        long t1 = Protocol.nowUs() - rttUs;
        return com.jinyule.mirror.proto.ClockSync.makePong(t1, t1 + rttUs / 2, t1 + rttUs / 2);
    }

    private static KeyValues ack() {
        return new KeyValues().put("proto", Protocol.VERSION).put("accepted", 1).put("maxFps", 60)
                .put("maxSize", "1920x1080").put("maxBitrate", 20_000_000);
    }

    @Test
    public void handshakeAndControlMessages() throws Exception {
        AtomicReference<Message> hello = new AtomicReference<>();
        BlockingQueue<Message> fromPhone = new LinkedBlockingQueue<>();
        CountDownLatch closeTv = new CountDownLatch(1);
        fakeTv(hello, (s, r, w) -> {
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO_ACK, ack()));
            w.write(Message.empty(Protocol.KEYFRAME_REQUEST));
            w.write(Message.kv(Protocol.MODE, new KeyValues().put("mode", Protocol.MODE_QUALITY)));
            w.write(Message.kv(Protocol.VIEW, new KeyValues().put("fit", Protocol.FIT_COVER)));
            w.write(Message.kv(Protocol.CAPS, new KeyValues().put("maxFps", 30)));
            Thread reader = new Thread(() -> {
                try {
                    Message m;
                    while ((m = r.read()) != null) fromPhone.add(m);
                } catch (IOException ignored) {
                }
            });
            reader.setDaemon(true);
            reader.start();
            closeTv.await(5, TimeUnit.SECONDS);
        });
        Events ev = new Events();
        conn = open(new Socket(), ev);
        assertEquals(Protocol.HELLO, hello.get().type);
        assertEquals("测试手机", hello.get().kv().get("name", ""));
        assertEquals(60, conn.helloAck.getInt("maxFps", 0));
        assertEquals("keyframe", ev.next());
        assertEquals("mode:" + Protocol.MODE_QUALITY, ev.next());
        assertEquals("view:" + Protocol.FIT_COVER, ev.next());
        assertEquals("caps:30", ev.next());

        conn.sendMode(Protocol.MODE_QUALITY);
        conn.sendView(Protocol.FIT_COVER);
        boolean gotMode = false, gotView = false;
        long deadline = System.currentTimeMillis() + 3000;
        while ((!gotMode || !gotView) && System.currentTimeMillis() < deadline) {
            Message m = fromPhone.poll(200, TimeUnit.MILLISECONDS);
            if (m == null) continue;
            if (m.type == Protocol.MODE) gotMode = Protocol.MODE_QUALITY.equals(m.kv().get("mode", ""));
            if (m.type == Protocol.VIEW) gotView = Protocol.FIT_COVER.equals(m.kv().get("fit", ""));
        }
        assertTrue("电视端没收到 MODE 确认", gotMode);
        assertTrue("电视端没收到 VIEW 确认", gotView);

        // 电视端断开 → onLost
        closeTv.countDown();
        assertEquals("lost", ev.next());
    }

    /**
     * DAY2 音画拥塞：网络卡住、视频排了好几帧时，后来的音频插到排队的视频前面（修前单一媒体队列，音频排在全部视频之后；
     * 发送缓冲也没限制，积压全在内核里）。假电视先不读，等手机写满发送缓冲再读，看音频在第几帧视频之前到。
     */
    @Test
    public void audioOvertakesQueuedVideoWhenLinkIsBlocked() throws Exception {
        final int frames = 8;
        final int frameBytes = 200 * 1024;
        server.setReceiveBufferSize(64 * 1024);
        CountDownLatch startReading = new CountDownLatch(1);
        BlockingQueue<Message> fromPhone = new LinkedBlockingQueue<>();
        fakeTv(null, (s, r, w) -> {
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO_ACK, ack()));
            // 让手机先测出 RTT（约 5ms）：发送缓冲按实测 RTT 设，不按没测出时的 100ms（DAY2-review2 M3）
            w.write(fakePong(5_000));
            startReading.await(5, TimeUnit.SECONDS);
            Message m;
            while ((m = r.read()) != null) {
                if (m.type == Protocol.VIDEO_DATA || m.type == Protocol.AUDIO_DATA) fromPhone.add(m);
            }
        });
        Thread.sleep(100); // 读线程处理完 PONG
        KeyValues hello = new KeyValues().put("proto", Protocol.VERSION).put("name", "测试手机").put("mode",
                Protocol.MODE_QUALITY);
        conn = Connection.open(new Socket(), "127.0.0.1", port(), hello, Protocol.MODE_QUALITY, 1080, true,
                NO_ACTIONS, new Events());
        for (int i = 0; i < frames; i++) {
            conn.sendVideo(new byte[frameBytes], i == 0 ? Protocol.FLAG_KEY_FRAME : 0, i);
        }
        Thread.sleep(300); // 写线程写满发送缓冲、卡在某一帧上
        conn.sendAudio(new byte[1920], 1000);
        Thread.sleep(50);
        startReading.countDown();
        int videosBeforeAudio = -1;
        int videos = 0;
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && (videosBeforeAudio < 0 || videos < frames)) {
            Message m = fromPhone.poll(200, TimeUnit.MILLISECONDS);
            if (m == null) continue;
            if (m.type == Protocol.AUDIO_DATA) videosBeforeAudio = videos;
            else videos++;
        }
        assertTrue("没收到音频", videosBeforeAudio >= 0);
        assertEquals("视频帧不该丢", frames, videos);
        assertTrue("音频应插到排队的视频前面，实际在第 " + videosBeforeAudio + " 帧视频之后才到",
                videosBeforeAudio <= frames / 2);
    }

    @Test
    public void sendBufferFollowsBitrateWithinBounds() {
        // RTT 很小（本机实测 5ms）时按码率 50ms：和 DAY2 音画拥塞时一样
        long rtt5 = 5_000;
        assertEquals(Connection.SEND_BUFFER_MIN, Connection.sendBufferBytes(0, rtt5));
        assertEquals(Connection.SEND_BUFFER_MIN, Connection.sendBufferBytes(4_000_000, rtt5));
        int mid = Connection.sendBufferBytes(18_000_000, rtt5);
        assertEquals((18_000_000 + CongestionController.AUDIO_BPS) / 8 * 50 / 1000, mid);
        assertEquals(Connection.SEND_BUFFER_MAX, Connection.sendBufferBytes(500_000_000, rtt5));
    }

    /**
     * DAY2-review2 M3：设了发送缓冲内核就不再自动扩大，发送窗口受它限制。高 RTT 时要装得下 2 × 带宽时延积，
     * 否则吞吐被压到码率以下（修前固定 64～192KB：47Mbps、100ms 要约 1.2MB 却只给 192KB）。
     */
    @Test
    public void sendBufferCoversBandwidthDelayProduct() {
        long bps = 47_000_000;
        long bytesPerSec = (bps + CongestionController.AUDIO_BPS) / 8;
        // 5ms：按 50ms（RTT 很小时不放大，音频照样能插队）
        assertEquals(bytesPerSec * 50 / 1000, Connection.sendBufferBytes(bps, 5_000));
        // 50ms：2 × RTT = 100ms 的量
        assertEquals(bytesPerSec * 100 / 1000, Connection.sendBufferBytes(bps, 50_000));
        // 100ms、300ms：超过 1MB 上限，按上限
        assertEquals(Connection.SEND_BUFFER_MAX, Connection.sendBufferBytes(bps, 100_000));
        assertEquals(Connection.SEND_BUFFER_MAX, Connection.sendBufferBytes(bps, 300_000));
        for (long rtt : new long[] {5_000, 50_000, 100_000, 300_000}) {
            int b = Connection.sendBufferBytes(bps, rtt);
            long need = Math.min(Connection.SEND_BUFFER_MAX, bytesPerSec * rtt / 1_000_000);
            assertTrue("RTT " + rtt / 1000 + "ms：缓冲 " + b + " 至少一个带宽时延积 " + need, b >= need);
        }
        // 低码率 + 高 RTT：4Mbps、300ms → 2 × 0.3s × 约 0.69MB/s
        long low = (4_000_000 + CongestionController.AUDIO_BPS) / 8;
        assertEquals(low * 600 / 1000, Connection.sendBufferBytes(4_000_000, 300_000));
    }

    /** 码率升降时跟着变；RTT 还没测出来时按 100ms 算，不一开始就压得很小。 */
    @Test
    public void sendBufferTracksBitrateAndUnknownRtt() {
        int up = Connection.sendBufferBytes(30_000_000, 50_000);
        int down = Connection.sendBufferBytes(10_000_000, 50_000);
        assertTrue("码率降了缓冲跟着降：" + up + " → " + down, down < up);
        assertTrue(Connection.sendBufferBytes(40_000_000, 50_000) > up);
        assertEquals(Connection.sendBufferBytes(18_000_000, Connection.ASSUMED_RTT_US),
                Connection.sendBufferBytes(18_000_000, -1));
        assertTrue("没测出 RTT 时不小于 18Mbps × 200ms", Connection.sendBufferBytes(18_000_000, -1)
                >= (18_000_000 + CongestionController.AUDIO_BPS) / 8 / 5);
    }

    /**
     * 真 socket 上设置后系统实际给的大小（Linux / Android 一般翻倍，macOS 原样）：至少是设的值，并进了 STATS 的 sndBufKB。
     */
    @Test
    public void actualSendBufferIsReportedInStats() throws Exception {
        BlockingQueue<Message> stats = new LinkedBlockingQueue<>();
        fakeTv(null, (s, r, w) -> {
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO_ACK, ack()));
            Message m;
            while ((m = r.read()) != null) {
                if (m.type == Protocol.STATS) stats.add(m);
            }
        });
        conn = open(new Socket(), new Events());
        Message m = stats.poll(3, TimeUnit.SECONDS);
        assertNotNull("1 秒内应收到 STATS", m);
        long kb = m.kv().getLong("sndBufKB", -2);
        assertTrue("STATS 带系统实际给的发送缓冲：" + kb, kb >= Connection.SEND_BUFFER_MIN / 1024);
    }

    /**
     * DAY2-review2 M1 / m3：网络卡住、音频视频都排着时，视频队列里的 VIDEO_FORMAT、codec config、关键帧、普通帧
     * 照原来的顺序到，音频也照原来的顺序到（两个队列各自 FIFO，调度只决定交错）。
     */
    @Test
    public void videoConfigKeyFrameOrderSurvivesAudioInterleaving() throws Exception {
        server.setReceiveBufferSize(32 * 1024);
        CountDownLatch startReading = new CountDownLatch(1);
        BlockingQueue<Message> fromPhone = new LinkedBlockingQueue<>();
        fakeTv(null, (s, r, w) -> {
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO_ACK, ack()));
            startReading.await(5, TimeUnit.SECONDS);
            Message m;
            while ((m = r.read()) != null) {
                if (m.type == Protocol.VIDEO_DATA || m.type == Protocol.AUDIO_DATA || m.type == Protocol.VIDEO_FORMAT) {
                    fromPhone.add(m);
                }
            }
        });
        KeyValues hello = new KeyValues().put("proto", Protocol.VERSION).put("name", "测试手机").put("mode",
                Protocol.MODE_QUALITY);
        conn = Connection.open(new Socket(), "127.0.0.1", port(), hello, Protocol.MODE_QUALITY, 1080, true,
                NO_ACTIONS, new Events());
        // 先用一个大关键帧把发送缓冲塞满，后面的都排在进程队列里
        conn.sendVideo(new byte[400 * 1024], Protocol.FLAG_KEY_FRAME, 0);
        Thread.sleep(200);
        conn.sendVideoFormat(new KeyValues().put("width", 720));
        conn.sendVideo(new byte[64], Protocol.FLAG_CODEC_CONFIG, 1);
        conn.sendAudio(new byte[1920], 100);
        conn.sendVideo(new byte[30 * 1024], Protocol.FLAG_KEY_FRAME, 2);
        conn.sendAudio(new byte[1920], 110);
        for (int i = 3; i < 6; i++) conn.sendVideo(new byte[8 * 1024], 0, i);
        conn.sendAudio(new byte[1920], 120);
        Thread.sleep(50);
        startReading.countDown();
        StringBuilder video = new StringBuilder();
        StringBuilder audio = new StringBuilder();
        int videos = 0;
        int audios = 0;
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline && (videos < 7 || audios < 3)) {
            Message m = fromPhone.poll(200, TimeUnit.MILLISECONDS);
            if (m == null) continue;
            if (m.type == Protocol.AUDIO_DATA) audios++;
            else videos++;
            if (m.type == Protocol.AUDIO_DATA) audio.append(m.ptsUs).append(',');
            else if (m.type == Protocol.VIDEO_FORMAT) video.append("F,");
            else video.append(m.hasFlag(Protocol.FLAG_CODEC_CONFIG) ? "C" : m.hasFlag(Protocol.FLAG_KEY_FRAME) ? "K" : "P")
                    .append(m.ptsUs).append(',');
        }
        assertEquals("K0,F,C1,K2,P3,P4,P5,", video.toString());
        assertEquals("100,110,120,", audio.toString());
    }

    @Test
    public void stopDuringHandshakeInterruptsImmediately() throws Exception {
        // 假电视接受连接、读了 HELLO 却一直不回 HELLO_ACK（例如接收端卡住）
        CountDownLatch release = new CountDownLatch(1);
        fakeTv(null, (s, r, w) -> release.await(10, TimeUnit.SECONDS));
        Socket sock = new Socket();
        AtomicReference<Throwable> err = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Thread t = new Thread(() -> {
            try {
                open(sock, new Events());
            } catch (Throwable e) {
                err.set(e);
            } finally {
                done.countDown();
            }
        });
        t.start();
        Thread.sleep(300);
        assertEquals("握手应该还在等 HELLO_ACK", 1, done.getCount());
        long t0 = System.nanoTime();
        sock.close(); // MirrorSession.stop() 做的就是这个
        assertTrue("关闭 Socket 后 1 秒内没有返回（读超时是 5 秒）", done.await(1, TimeUnit.SECONDS));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("打断耗时 " + ms + "ms", ms < 1000);
        assertTrue("应是握手失败: " + err.get(), err.get() instanceof Connection.HandshakeException);
        release.countDown();
    }

    @Test
    public void handshakeTimeoutWhenTvNeverAnswers() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        fakeTv(null, (s, r, w) -> release.await(10, TimeUnit.SECONDS));
        long t0 = System.nanoTime();
        try {
            open(new Socket(), new Events());
            fail("不应握手成功");
        } catch (Connection.HandshakeException e) {
            assertEquals(ConnectFailure.HANDSHAKE, ConnectFailure.classify(e));
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("读超时应约 5 秒，实际 " + ms + "ms", ms >= 4500 && ms < 7000);
        release.countDown();
    }

    @Test
    public void peerClosesImmediatelyIsHandshakeFailure() throws Exception {
        fakeTv(null, (s, r, w) -> { });
        try {
            open(new Socket(), new Events());
            fail("不应握手成功");
        } catch (IOException e) {
            assertTrue(e.toString(), e instanceof Connection.HandshakeException);
            assertEquals(ConnectFailure.HANDSHAKE, ConnectFailure.classify(e));
        }
    }

    @Test
    public void refusedIsReceiverNotRunning() throws Exception {
        int p = port();
        server.close(); // 端口上没人监听
        try {
            Connection.open(new Socket(), "127.0.0.1", p, new KeyValues(), Protocol.MODE_LOW_LATENCY, 1080, false,
                    NO_ACTIONS, new Events());
            fail("不应连上");
        } catch (IOException e) {
            assertTrue(e.toString(), e instanceof ConnectException);
            assertEquals(ConnectFailure.RECEIVER_NOT_RUNNING, ConnectFailure.classify(e));
        }
    }

    @Test
    public void rejectedByTv() throws Exception {
        fakeTv(null, (s, r, w) -> {
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO_ACK, ack().put("accepted", 0).put("reason", "busy")));
        });
        try {
            open(new Socket(), new Events());
            fail("不应握手成功");
        } catch (Connection.RejectedException e) {
            assertEquals("busy", e.getMessage());
        }
    }

    @Test
    public void needConfirmCarriesReason() throws Exception {
        fakeTv(null, (s, r, w) -> {
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO_ACK, ack().put("accepted", 0).put("reason", Protocol.REASON_NEED_CONFIRM)));
        });
        try {
            open(new Socket(), new Events());
            fail("不应握手成功");
        } catch (Connection.RejectedException e) {
            assertEquals(Protocol.REASON_NEED_CONFIRM, e.reason);
            assertEquals(ConnectFailure.NEED_CONFIRM, ConnectFailure.classify(e));
        }
    }

    @Test
    public void busyCarriesReasonAndIsRetryable() throws Exception {
        fakeTv(null, (s, r, w) -> {
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO_ACK, ack().put("accepted", 0).put("reason", Protocol.REASON_BUSY)));
        });
        try {
            open(new Socket(), new Events());
            fail("不应握手成功");
        } catch (Connection.RejectedException e) {
            assertEquals(Protocol.REASON_BUSY, e.reason);
            assertEquals(ConnectFailure.BUSY, ConnectFailure.classify(e));
        }
    }

    @Test
    public void byeReplacedEndsWithoutLost() throws Exception {
        CountDownLatch sent = new CountDownLatch(1);
        fakeTv(null, (s, r, w) -> {
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO_ACK, ack()));
            Thread.sleep(100);
            w.write(Message.kv(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_REPLACED)));
            sent.countDown();
            Thread.sleep(300);
        });
        Events ev = new Events();
        conn = open(new Socket(), ev);
        assertEquals("bye:" + Protocol.BYE_REPLACED, ev.next());
        // 收到 BYE 后读线程退出，电视随后关闭连接也不能再报 onLost（否则 MirrorSession 会去重连）
        assertNull("BYE 之后不应再有回调", ev.q.poll(800, TimeUnit.MILLISECONDS));
    }

    @Test public void oversizedHandshakeFailsBeforeBody() throws Exception {
        fakeTv(null, (s, r, w) -> {
            w.writePreamble();
            byte[] header = new byte[Protocol.HEADER_SIZE];
            header[0] = Protocol.HELLO_ACK;
            header[6] = 16;
            header[7] = 1; // 4097，故意不发正文
            s.getOutputStream().write(header);
        });
        try {
            conn = open(new Socket(), new Events());
            fail();
        } catch (Connection.HandshakeException e) {
            assertTrue(e.toString(), e.getCause() instanceof MessageReader.ProtocolException);
            assertTrue(e.toString(), e.getMessage().contains("4096"));
        }
    }

    @Test public void bufferExtremesProperty() {
        com.jinyule.mirror.proto.testing.Prop.forAll("send buffer", 100, r -> {
            long rate = r.nextLong(0, 60_000_000);
            assertEquals(Connection.SEND_BUFFER_MAX, Connection.sendBufferBytes(rate, Long.MAX_VALUE));
            assertEquals(Connection.SEND_BUFFER_MAX, Connection.sendBufferBytes(Long.MAX_VALUE, 1));
            long rtt = r.nextLong(1, 10_000_000);
            long wanted = ((rate + CongestionController.AUDIO_BPS) / 8) * Math.max(50_000, 2 * rtt) / 1_000_000;
            assertEquals(Math.max(65536, Math.min(1048576, wanted)), Connection.sendBufferBytes(rate, rtt));
        });
    }

    @Test public void futureAckCannotConsumeNextWriteProperty() {
        com.jinyule.mirror.proto.testing.Prop.forAll("ack", 100, r -> {
            CongestionController c = new CongestionController(NO_ACTIONS, Protocol.MODE_QUALITY, 0, true, 10, 0);
            long sent = 10, ack = 0;
            for (int i = 1; i <= 60; i++) {
                int n = r.nextInt(1, 200000);
                sent += n;
                c.onSent(n, i * 100000L);
                long report = r.nextBoolean() ? Long.MAX_VALUE : r.nextLong(-10, sent);
                ack = Math.max(ack, Math.min(report, sent));
                c.onReport(report, i * 100000L);
                assertEquals(sent - ack, c.snapshot().inflightBytes);
            }
        });
    }

    @Test public void largeRatesProperty() {
        com.jinyule.mirror.proto.testing.Prop.forAll("rate", 200, r -> {
            long n = r.nextLong(2_000_000_000_000L, Long.MAX_VALUE);
            long dt = r.nextLong(300_000, 2_000_000);
            CongestionController c = new CongestionController(NO_ACTIONS, Protocol.MODE_QUALITY, 0, false, n, 0);
            c.onReport(0, 0);
            c.onReport(n, dt);
            java.math.BigInteger max = java.math.BigInteger.valueOf(Long.MAX_VALUE);
            assertEquals(java.math.BigInteger.valueOf(n).multiply(java.math.BigInteger.valueOf(8000000))
                    .divide(java.math.BigInteger.valueOf(dt)).min(max).longValue(), c.snapshot().recvBps);
        });
    }
}
