package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;

import org.junit.After;
import org.junit.Test;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** 到电视的二维码连接（DESIGN-qr-pairing §7.2、§7.3）：本机假电视（ServerSocket）。 */
public class AdbQrTvLinkTest {
    private static final String QR = "WIFI:T:ADB;S:example-session;P:Abc123def456;;";
    private ServerSocket server;

    /**
     * 假电视 accept / 读的上限（DAY2-review6：有一次客户端没连上，{@code accept()} 没有超时、整个测试挂了 20 分钟）。
     * 卡住时抛 {@link java.net.SocketTimeoutException}、这条用例失败，不再挂死；正常每一步都在 1 秒内。
     * 个别用例自己把读超时设得更短（2 / 3 秒）的照旧。
     */
    private static final int FAKE_TV_TIMEOUT_MS = 10_000;

    private static ServerSocket fakeTv() throws IOException {
        ServerSocket s = new ServerSocket(0);
        s.setSoTimeout(FAKE_TV_TIMEOUT_MS);
        return s;
    }

    /** 假电视的一条连接。 */
    private static final class Tv {
        final Socket s;
        final MessageReader r;
        final MessageWriter w;

        Tv(Socket s) throws IOException {
            this.s = s;
            s.setSoTimeout(FAKE_TV_TIMEOUT_MS);
            r = new MessageReader(new BufferedInputStream(s.getInputStream()));
            w = new MessageWriter(new BufferedOutputStream(s.getOutputStream()));
        }

        Message handshake() throws IOException {
            r.readPreamble();
            w.writePreamble();
            return r.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
        }
    }

    /** 记下回调。 */
    private static final class Rec implements QrDisplay.Events {
        final BlockingQueue<String> q = new LinkedBlockingQueue<>();

        @Override public void onShown(long ttlMs) { q.add("shown " + ttlMs); }
        @Override public void onRefused(String why) { q.add("refused " + why); }
        @Override public void onHidden(String why) { q.add("hidden " + why); }
        @Override public void onFailed(QrDisplay.Failure f) { q.add("failed " + f); }

        String next() throws InterruptedException {
            return q.poll(5, TimeUnit.SECONDS);
        }
    }

    @After public void tearDown() throws IOException {
        if (server != null) server.close();
    }

    private AdbQrTvLink link(int replyMs, long pingMs) throws IOException {
        server = fakeTv();
        return new AdbQrTvLink("127.0.0.1", server.getLocalPort(), 1_000, replyMs, pingMs);
    }

    @Test public void showThenShownThenHideFromPhone() throws Exception {
        AdbQrTvLink l = link(2_000, 60_000);
        Rec rec = new Rec();
        l.show("abcd1234efgh", "phone-1", "示例手机", QR.toCharArray(), 300_000L, rec);
        Tv tv = new Tv(server.accept());
        Message first = tv.handshake();
        assertEquals(Protocol.PAIR_QR, first.type);
        PairQr.Show show = PairQr.parseShow(first.kv());
        assertNotNull(show);
        assertEquals("abcd1234efgh", show.sid);
        assertEquals(QR, show.qr);
        assertEquals(300_000L, show.ttlMs);
        tv.w.write(PairQr.state("abcd1234efgh", Protocol.PAIR_QR_SHOWN, null, 300_000L));
        assertEquals("shown 300000", rec.next());
        l.hide(Protocol.PAIR_QR_WHY_PAIRED);
        Message hide = tv.r.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
        PairQr.Hide h = PairQr.parseHide(hide.kv());
        assertEquals(Protocol.PAIR_QR_WHY_PAIRED, h.why);
        tv.w.write(PairQr.state("abcd1234efgh", Protocol.PAIR_QR_HIDDEN, Protocol.PAIR_QR_WHY_PHONE, 0));
        assertNull("自己撤的不再回调", rec.q.poll(300, TimeUnit.MILLISECONDS));
        tv.s.close();
    }

    @Test public void refusedAndHiddenByTv() throws Exception {
        AdbQrTvLink l = link(2_000, 60_000);
        Rec rec = new Rec();
        l.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec);
        Tv tv = new Tv(server.accept());
        tv.handshake();
        tv.w.write(PairQr.state("abcd1234efgh", Protocol.PAIR_QR_REFUSED, Protocol.PAIR_QR_WHY_BUSY, 0));
        assertEquals("refused busy", rec.next());
        tv.s.close();

        AdbQrTvLink l2 = new AdbQrTvLink("127.0.0.1", server.getLocalPort(), 1_000, 2_000, 60_000);
        Rec rec2 = new Rec();
        l2.show("abcd1234efgi", "phone-1", "", QR.toCharArray(), 300_000L, rec2);
        Tv tv2 = new Tv(server.accept());
        tv2.handshake();
        tv2.w.write(PairQr.state("abcd1234efgi", Protocol.PAIR_QR_SHOWN, null, 300_000L));
        assertEquals("shown 300000", rec2.next());
        // 别的 sid 的状态不理
        tv2.w.write(PairQr.state("zzzz1234efgi", Protocol.PAIR_QR_HIDDEN, Protocol.PAIR_QR_WHY_USER, 0));
        tv2.w.write(PairQr.state("abcd1234efgi", Protocol.PAIR_QR_HIDDEN, Protocol.PAIR_QR_WHY_LEFT, 0));
        assertEquals("hidden left", rec2.next());
        tv2.s.close();
    }

    @Test public void oldTvClosesWithoutReply() throws Exception {
        AdbQrTvLink l = link(2_000, 60_000);
        Rec rec = new Rec();
        l.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec);
        Tv tv = new Tv(server.accept());
        tv.handshake(); // 老电视：读到首条不是 HELLO，直接断开
        tv.s.close();
        assertEquals("failed UNSUPPORTED", rec.next());
    }

    @Test public void noReplyOrNoTvIsUnreachable() throws Exception {
        AdbQrTvLink l = link(300, 60_000);
        Rec rec = new Rec();
        l.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec);
        Tv tv = new Tv(server.accept());
        tv.handshake();
        assertEquals("failed UNREACHABLE", rec.next());
        tv.s.close();
        int port = server.getLocalPort();
        server.close();
        AdbQrTvLink gone = new AdbQrTvLink("127.0.0.1", port, 500, 300, 60_000);
        Rec rec2 = new Rec();
        gone.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec2);
        assertEquals("failed UNREACHABLE", rec2.next());
    }

    @Test public void lostAfterShownAndMissedPings() throws Exception {
        AdbQrTvLink l = link(2_000, 100);
        Rec rec = new Rec();
        l.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec);
        Tv tv = new Tv(server.accept());
        tv.handshake();
        tv.w.write(PairQr.state("abcd1234efgh", Protocol.PAIR_QR_SHOWN, null, 300_000L));
        assertEquals("shown 300000", rec.next());
        // 电视收 PING 不回 PONG：连续 2 次没回算没了
        Message ping = tv.r.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
        assertEquals(Protocol.PING, ping.type);
        assertEquals("failed LOST", rec.next());
        tv.s.close();

        AdbQrTvLink l2 = new AdbQrTvLink("127.0.0.1", server.getLocalPort(), 1_000, 2_000, 60_000);
        Rec rec2 = new Rec();
        l2.show("abcd1234efgi", "phone-1", "", QR.toCharArray(), 300_000L, rec2);
        Tv tv2 = new Tv(server.accept());
        tv2.handshake();
        tv2.w.write(PairQr.state("abcd1234efgi", Protocol.PAIR_QR_SHOWN, null, 300_000L));
        assertEquals("shown 300000", rec2.next());
        tv2.s.close(); // 电视断电 / 页面切走后关连接
        assertEquals("failed LOST", rec2.next());
    }

    @Test public void hideOnceUsesFreshConnection() throws Exception {
        server = fakeTv();
        Thread t = new Thread(() -> AdbQrTvLink.hideOnce("127.0.0.1", server.getLocalPort(), "abcd1234efgh", "phone-1",
                Protocol.PAIR_QR_WHY_FAILED, 1_000, 1_000));
        t.start();
        Tv tv = new Tv(server.accept());
        Message m = tv.handshake();
        PairQr.Hide h = PairQr.parseHide(m.kv());
        assertEquals("abcd1234efgh", h.sid);
        assertEquals(Protocol.PAIR_QR_WHY_FAILED, h.why);
        tv.w.write(PairQr.state("abcd1234efgh", Protocol.PAIR_QR_HIDDEN, Protocol.PAIR_QR_WHY_GONE, 0));
        t.join(3_000);
        assertFalse(t.isAlive());
        tv.s.close();
    }

    @Test(expected = IllegalArgumentException.class)
    public void badArgumentsThrowBeforeConnecting() throws Exception {
        link(1_000, 60_000).show("bad", "phone-1", "", QR.toCharArray(), 300_000L, new Rec());
    }

    @Test public void closedLinkStaysQuiet() throws Exception {
        AdbQrTvLink l = link(2_000, 60_000);
        Rec rec = new Rec();
        l.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec);
        Tv tv = new Tv(server.accept());
        tv.handshake();
        l.close();
        assertNull(rec.q.poll(300, TimeUnit.MILLISECONDS));
        tv.s.close();
    }

    // —— 复检 REVIEW-tonight-engine m4、m6 ——

    /** m4：显示后电视一声不吭（不回 PONG）：从最后一次收到电视消息起 2 × PING 间隔当场判没了，不再多等一轮。 */
    @Test public void silentTvIsLostWithinTwoPingIntervals() throws Exception {
        long pingMs = 300;
        AdbQrTvLink l = link(2_000, pingMs);
        Rec rec = new Rec();
        l.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec);
        Tv tv = new Tv(server.accept());
        tv.handshake();
        tv.w.write(PairQr.state("abcd1234efgh", Protocol.PAIR_QR_SHOWN, null, 300_000L));
        assertEquals("shown 300000", rec.next());
        long shownAt = System.nanoTime();
        assertEquals("failed LOST", rec.next());
        long tookMs = (System.nanoTime() - shownAt) / 1_000_000L;
        // 修之前：第 1、2 次 PING 各占一轮，第 3 轮才判（约 3 × 300 ms）
        assertTrue("判定用了 " + tookMs + " ms", tookMs < 2 * pingMs + 200);
        assertTrue("判定用了 " + tookMs + " ms", tookMs >= 2 * pingMs - 100);
        tv.s.close();
    }

    /** m4：电视一直回 PONG 就一直不算没了。 */
    @Test public void answeringTvStaysAlive() throws Exception {
        AdbQrTvLink l = link(2_000, 100);
        Rec rec = new Rec();
        l.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec);
        Tv tv = new Tv(server.accept());
        tv.handshake();
        tv.w.write(PairQr.state("abcd1234efgh", Protocol.PAIR_QR_SHOWN, null, 300_000L));
        assertEquals("shown 300000", rec.next());
        Thread pong = new Thread(() -> {
            try {
                for (Message m; (m = tv.r.read(Protocol.MAX_HANDSHAKE_PAYLOAD)) != null; ) {
                    if (m.type == Protocol.PING) tv.w.write(new Message(Protocol.PONG, 0, m.ptsUs, null));
                }
            } catch (IOException ignored) {
                // 关了
            }
        });
        pong.start();
        assertNull("回着 PONG 不算没了", rec.q.poll(800, TimeUnit.MILLISECONDS));
        l.close();
        tv.s.close();
        pong.join(2_000);
    }

    /** m4：撤码时写卡住：hide 不拖住调用方，从调用 hide 起 hideWaitMs 一定关连接（电视因 EOF 撤码）。 */
    @Test public void hideDoesNotBlockOnStuckWriteAndStillClosesOnTime() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean stuck = new java.util.concurrent.atomic.AtomicBoolean();
        AdbQrTvLink.outWrap = o -> new java.io.FilterOutputStream(o) {
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (stuck.get()) {
                    try {
                        Thread.sleep(3_000); // 模拟发送缓冲满了、写卡住
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                out.write(b, off, len);
            }
        };
        try {
            server = fakeTv();
            AdbQrTvLink l = new AdbQrTvLink("127.0.0.1", server.getLocalPort(), 1_000, 2_000, 60_000, 300);
            Rec rec = new Rec();
            l.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec);
            Tv tv = new Tv(server.accept());
            tv.handshake();
            tv.w.write(PairQr.state("abcd1234efgh", Protocol.PAIR_QR_SHOWN, null, 300_000L));
            assertEquals("shown 300000", rec.next());
            stuck.set(true);
            long a = System.nanoTime();
            l.hide(Protocol.PAIR_QR_WHY_PAIRED);
            long hideMs = (System.nanoTime() - a) / 1_000_000L;
            assertTrue("hide 等了 " + hideMs + " ms", hideMs < AdbQrTvLink.HIDE_SEND_WAIT_MS + 300);
            tv.s.setSoTimeout(2_000);
            assertNull("写卡住，电视收到的是连接关掉", tv.r.read(Protocol.MAX_HANDSHAKE_PAYLOAD));
            long closedMs = (System.nanoTime() - a) / 1_000_000L;
            assertTrue("关连接用了 " + closedMs + " ms", closedMs < 1_500);
            tv.s.close();
        } finally {
            AdbQrTvLink.outWrap = o -> o;
        }
    }

    /** m6：show 写出去以后，消息负载和写出缓冲区里都不再有密码。 */
    @Test public void showPayloadAndBufferAreWipedAfterWrite() throws Exception {
        AdbQrTvLink l = link(2_000, 60_000);
        Rec rec = new Rec();
        byte[] pw = "Abc123def456".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        l.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec);
        Tv tv = new Tv(server.accept());
        Message first = tv.handshake();
        assertEquals(QR, PairQr.parseShow(first.kv()).qr);
        tv.w.write(PairQr.state("abcd1234efgh", Protocol.PAIR_QR_SHOWN, null, 300_000L));
        assertEquals("shown 300000", rec.next());
        assertFalse("写完就清零", l.holdsForTest(pw));
        l.close();
        tv.s.close();
    }

    /** m6：电视连不上（show 没写出去）也清零。 */
    @Test public void showPayloadIsWipedWhenTvUnreachable() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        AdbQrTvLink l = new AdbQrTvLink("127.0.0.1", port, 500, 500, 60_000);
        Rec rec = new Rec();
        byte[] pw = "Abc123def456".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        l.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec);
        assertEquals("failed UNREACHABLE", rec.next());
        for (int i = 0; i < 50 && l.holdsForTest(pw); i++) Thread.sleep(20);
        assertFalse(l.holdsForTest(pw));
    }

    // —— 今晚夜检 REVIEW-night-engine minor 4、minor 6 ——

    /**
     * minor 4：显示后第一枚 PING 的写卡住（发送缓冲满），电视连着但一声不吭：照样在 2 × PING 间隔判没了。
     * 修之前失联计时和 PING 写在同一个线程，要等写返回（这里 3 秒）。
     */
    @Test public void stuckPingWriteDoesNotDelayLostDetection() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean stuck = new java.util.concurrent.atomic.AtomicBoolean();
        AdbQrTvLink.outWrap = o -> new java.io.FilterOutputStream(o) {
            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (stuck.getAndSet(false)) {
                    try {
                        Thread.sleep(3_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                out.write(b, off, len);
            }
        };
        try {
            long pingMs = 300;
            AdbQrTvLink l = link(2_000, pingMs);
            Rec rec = new Rec();
            l.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec);
            Tv tv = new Tv(server.accept());
            tv.handshake();
            stuck.set(true); // 下一次真正写出去的就是第一枚 PING
            tv.w.write(PairQr.state("abcd1234efgh", Protocol.PAIR_QR_SHOWN, null, 300_000L));
            assertEquals("shown 300000", rec.next());
            long shownAt = System.nanoTime();
            assertEquals("failed LOST", rec.next());
            long tookMs = (System.nanoTime() - shownAt) / 1_000_000L;
            assertTrue("判定用了 " + tookMs + " ms", tookMs < 2 * pingMs + 400);
            tv.s.close();
        } finally {
            AdbQrTvLink.outWrap = o -> o;
        }
    }

    /**
     * minor 6：show 写完、清缓冲时另一个线程正在写 hide（帧头已进缓冲、负载还没写）：不清掉写到一半的帧，电视收到完整的 hide。
     * 修之前清缓冲只拿缓冲区自己的锁，和写帧的锁不同，帧头被清成 0。
     */
    @Test public void wipeDoesNotCorruptHideFrameInProgress() throws Exception {
        server = fakeTv();
        AdbQrTvLink l = new AdbQrTvLink("127.0.0.1", server.getLocalPort(), 1_000, 2_000, 60_000, 2_000);
        java.util.concurrent.CountDownLatch headerIn = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        AdbQrTvLink.afterBufferedWriteForTest = () -> {
            if (armed.get() && Thread.currentThread().getName().equals("镜投-二维码撤码写") && headerIn.getCount() > 0) {
                headerIn.countDown();
                try {
                    Thread.sleep(300); // 帧头在缓冲里，负载还没写
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        AdbQrTvLink.beforeShowWipeForTest = () -> {
            armed.set(true);
            new Thread(() -> l.hide(Protocol.PAIR_QR_WHY_PAIRED)).start();
            try {
                headerIn.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            Rec rec = new Rec();
            l.show("abcd1234efgh", "phone-1", "", QR.toCharArray(), 300_000L, rec);
            Tv tv = new Tv(server.accept());
            Message show = tv.handshake();
            assertEquals(Protocol.PAIR_QR, show.type);
            tv.s.setSoTimeout(3_000);
            Message hide = tv.r.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
            assertNotNull(hide);
            assertEquals("收到完整的 hide", Protocol.PAIR_QR, hide.type);
            assertEquals(Protocol.PAIR_QR_WHY_PAIRED, PairQr.parseHide(hide.kv()).why);
            tv.s.close();
        } finally {
            AdbQrTvLink.afterBufferedWriteForTest = null;
            AdbQrTvLink.beforeShowWipeForTest = null;
        }
    }
}
