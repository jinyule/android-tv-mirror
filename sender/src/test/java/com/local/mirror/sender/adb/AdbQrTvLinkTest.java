package com.local.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.local.mirror.proto.Message;
import com.local.mirror.proto.MessageReader;
import com.local.mirror.proto.MessageWriter;
import com.local.mirror.proto.PairQr;
import com.local.mirror.proto.Protocol;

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

    /** 假电视的一条连接。 */
    private static final class Tv {
        final Socket s;
        final MessageReader r;
        final MessageWriter w;

        Tv(Socket s) throws IOException {
            this.s = s;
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
        server = new ServerSocket(0);
        return new AdbQrTvLink("127.0.0.1", server.getLocalPort(), 1_000, replyMs, pingMs);
    }

    @Test public void showThenShownThenHideFromPhone() throws Exception {
        AdbQrTvLink l = link(2_000, 60_000);
        Rec rec = new Rec();
        l.show("abcd1234efgh", "phone-1", "示例手机", QR, 300_000L, rec);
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
        l.show("abcd1234efgh", "phone-1", "", QR, 300_000L, rec);
        Tv tv = new Tv(server.accept());
        tv.handshake();
        tv.w.write(PairQr.state("abcd1234efgh", Protocol.PAIR_QR_REFUSED, Protocol.PAIR_QR_WHY_BUSY, 0));
        assertEquals("refused busy", rec.next());
        tv.s.close();

        AdbQrTvLink l2 = new AdbQrTvLink("127.0.0.1", server.getLocalPort(), 1_000, 2_000, 60_000);
        Rec rec2 = new Rec();
        l2.show("abcd1234efgi", "phone-1", "", QR, 300_000L, rec2);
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
        l.show("abcd1234efgh", "phone-1", "", QR, 300_000L, rec);
        Tv tv = new Tv(server.accept());
        tv.handshake(); // 老电视：读到首条不是 HELLO，直接断开
        tv.s.close();
        assertEquals("failed UNSUPPORTED", rec.next());
    }

    @Test public void noReplyOrNoTvIsUnreachable() throws Exception {
        AdbQrTvLink l = link(300, 60_000);
        Rec rec = new Rec();
        l.show("abcd1234efgh", "phone-1", "", QR, 300_000L, rec);
        Tv tv = new Tv(server.accept());
        tv.handshake();
        assertEquals("failed UNREACHABLE", rec.next());
        tv.s.close();
        int port = server.getLocalPort();
        server.close();
        AdbQrTvLink gone = new AdbQrTvLink("127.0.0.1", port, 500, 300, 60_000);
        Rec rec2 = new Rec();
        gone.show("abcd1234efgh", "phone-1", "", QR, 300_000L, rec2);
        assertEquals("failed UNREACHABLE", rec2.next());
    }

    @Test public void lostAfterShownAndMissedPings() throws Exception {
        AdbQrTvLink l = link(2_000, 100);
        Rec rec = new Rec();
        l.show("abcd1234efgh", "phone-1", "", QR, 300_000L, rec);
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
        l2.show("abcd1234efgi", "phone-1", "", QR, 300_000L, rec2);
        Tv tv2 = new Tv(server.accept());
        tv2.handshake();
        tv2.w.write(PairQr.state("abcd1234efgi", Protocol.PAIR_QR_SHOWN, null, 300_000L));
        assertEquals("shown 300000", rec2.next());
        tv2.s.close(); // 电视断电 / 页面切走后关连接
        assertEquals("failed LOST", rec2.next());
    }

    @Test public void hideOnceUsesFreshConnection() throws Exception {
        server = new ServerSocket(0);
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
        link(1_000, 60_000).show("bad", "phone-1", "", QR, 300_000L, new Rec());
    }

    @Test public void closedLinkStaysQuiet() throws Exception {
        AdbQrTvLink l = link(2_000, 60_000);
        Rec rec = new Rec();
        l.show("abcd1234efgh", "phone-1", "", QR, 300_000L, rec);
        Tv tv = new Tv(server.accept());
        tv.handshake();
        l.close();
        assertNull(rec.q.poll(300, TimeUnit.MILLISECONDS));
        tv.s.close();
    }
}
