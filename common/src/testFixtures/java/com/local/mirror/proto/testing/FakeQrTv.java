package com.local.mirror.proto.testing;

import com.local.mirror.proto.ClockSync;
import com.local.mirror.proto.Discovery;
import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Message;
import com.local.mirror.proto.MessageReader;
import com.local.mirror.proto.MessageWriter;
import com.local.mirror.proto.PairQr;
import com.local.mirror.proto.Protocol;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * 假电视（二维码配对那一半，DESIGN-qr-pairing §7、§12.3 C3）：在回环上监听，按 §7.2 / §7.3 回 {@code PAIR_QR_STATE}，
 * 给手机端 JVM 单测和 tools 用，不进 APK。行为可以按测试需要切换：
 * <ul>
 *   <li>{@link Mode#SHOW}（默认）：{@code show} 过 {@link #shownDelayMs} 回 {@code shown ttlMs=钳过的显示期}，连接保持；
 *       {@code hide} 对上当前 sid 回 {@code hidden phone}，对不上回 {@code hidden gone}，然后关连接；
 *       同一台手机（id）的新 {@code show} 替换：旧连接收 {@code hidden replaced}；别的 id 回 {@code refused busy}；</li>
 *   <li>{@link Mode#REFUSE}：{@code show} 一律回 {@code refused why=refuseWhy} 并关；</li>
 *   <li>{@link Mode#OLD_TV}：老电视——交换前导后读到首条不是 HELLO 就直接关，什么都不回（§7.5）；</li>
 *   <li>{@link Mode#SILENT}：收了不回（测手机等 shown 的 5 秒时限）。</li>
 * </ul>
 * 电视这边主动撤码用 {@link #hideFromTv}（遥控器返回 user、到点 ttl、被切走 left、换手机提示 busy），断开用 {@link #dropAll}。
 * 收到的每条 PAIR_QR 都记在 {@link #received()}（含 qr，测试自己别打印）。
 */
public final class FakeQrTv implements Closeable {
    public enum Mode { SHOW, REFUSE, OLD_TV, SILENT }

    private final ServerSocket server;
    private final Thread acceptor;
    private final List<KeyValues> received = new ArrayList<KeyValues>();
    private final List<Socket> sockets = new ArrayList<Socket>();
    private volatile Mode mode = Mode.SHOW;
    private volatile String refuseWhy = Protocol.PAIR_QR_WHY_BUSY;
    private volatile long shownDelayMs;
    private volatile int pings;
    // 当前显示的码
    private String curSid;
    private String curId;
    private Conn curConn;

    private FakeQrTv(ServerSocket server) {
        this.server = server;
        acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "FakeQrTv-accept");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    /** 在 127.0.0.1 的随机端口上起一台假电视。 */
    public static FakeQrTv start() throws IOException {
        return new FakeQrTv(new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")));
    }

    public int port() {
        return server.getLocalPort();
    }

    public String host() {
        return "127.0.0.1";
    }

    public FakeQrTv mode(Mode m) {
        mode = m;
        return this;
    }

    /** {@link Mode#REFUSE} 时回的 why（busy / prompt / rate / bad / version / error）。 */
    public FakeQrTv refuse(String why) {
        mode = Mode.REFUSE;
        refuseWhy = why;
        return this;
    }

    /** 模拟拉起页面的耗时（真机约 0.3–0.8 秒）。 */
    public FakeQrTv shownDelayMs(long ms) {
        shownDelayMs = ms;
        return this;
    }

    /** 收到过的 PAIR_QR（按顺序）。 */
    public synchronized List<KeyValues> received() {
        return new ArrayList<KeyValues>(received);
    }

    /** 最近一次收到的 show（解析后）；没有时 null。 */
    public synchronized PairQr.Show lastShow() {
        for (int i = received.size() - 1; i >= 0; i--) {
            PairQr.Show s = PairQr.parseShow(received.get(i));
            if (s != null) return s;
        }
        return null;
    }

    /** 最近一次收到的 hide；没有时 null。 */
    public synchronized PairQr.Hide lastHide() {
        for (int i = received.size() - 1; i >= 0; i--) {
            PairQr.Hide h = PairQr.parseHide(received.get(i));
            if (h != null) return h;
        }
        return null;
    }

    /** 当前显示的 sid；没有时 null。 */
    public synchronized String currentSid() {
        return curSid;
    }

    public int pings() {
        return pings;
    }

    /** 等收到至少 n 条 PAIR_QR，最多 ms 毫秒。 */
    public boolean awaitReceived(int n, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        synchronized (this) {
            while (received.size() < n) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) return false;
                wait(left);
            }
            return true;
        }
    }

    /** 电视这边撤码（user / ttl / left / busy / error…）：给当前码的连接回 hidden why 后关。没有码时什么都不做。 */
    public void hideFromTv(String why) {
        Conn c;
        String sid;
        synchronized (this) {
            c = curConn;
            sid = curSid;
            clearLocked();
        }
        if (c != null) {
            c.send(PairQr.state(sid, Protocol.PAIR_QR_HIDDEN, why, 0));
            c.close();
        }
    }

    /** 电视断电 / 断网：所有连接直接关，不发任何东西。 */
    public void dropAll() {
        List<Socket> all;
        synchronized (this) {
            all = new ArrayList<Socket>(sockets);
            clearLocked();
        }
        for (Socket s : all) closeQuietly(s);
    }

    /** 这台假电视的发现应答（带不带 pairQr）。 */
    public static byte[] discoveryResponse(String name, int port, boolean pairQr) {
        return Discovery.buildResponse(name, port, "fake-tv-1", pairQr);
    }

    @Override
    public void close() {
        closeQuietly(server);
        dropAll();
    }

    // ---------------- 内部 ----------------

    private void clearLocked() {
        curSid = null;
        curId = null;
        curConn = null;
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            final Socket s;
            try {
                s = server.accept();
            } catch (IOException e) {
                return;
            }
            synchronized (this) {
                sockets.add(s);
            }
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    serve(s);
                }
            }, "FakeQrTv-conn");
            t.setDaemon(true);
            t.start();
        }
    }

    private final class Conn {
        final Socket s;
        final MessageWriter w;

        Conn(Socket s) throws IOException {
            this.s = s;
            this.w = new MessageWriter(s.getOutputStream());
        }

        void send(Message m) {
            try {
                w.write(m);
            } catch (IOException ignored) {
                // 连接已断
            }
        }

        void close() {
            closeQuietly(s);
        }
    }

    private void serve(Socket s) {
        Conn c = null;
        try {
            c = new Conn(s);
            MessageReader r = new MessageReader(s.getInputStream());
            c.w.writePreamble();
            r.readPreamble();
            while (true) {
                Message m = r.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
                if (m == null) break;
                if (m.type == Protocol.PAIR_QR) {
                    KeyValues kv = m.kv();
                    synchronized (this) {
                        received.add(kv);
                        notifyAll();
                    }
                    if (mode == Mode.OLD_TV) break; // 老电视：第一条不是 HELLO，直接关
                    if (!onPairQr(c, kv)) break;
                } else if (m.type == Protocol.PING) {
                    pings++;
                    c.send(ClockSync.makePong(m.ptsUs, Protocol.nowUs(), Protocol.nowUs()));
                } else if (m.type == Protocol.BYE) {
                    break;
                } else if (mode == Mode.OLD_TV) {
                    break;
                }
            }
        } catch (IOException e) {
            // 断开
        } finally {
            synchronized (this) {
                if (curConn == c) clearLocked();
                sockets.remove(s);
            }
            closeQuietly(s);
        }
    }

    /** 处理一条 PAIR_QR；返回 false 表示回完就关连接。 */
    private boolean onPairQr(Conn c, KeyValues kv) {
        String sid = kv.get(PairQr.KEY_SID, "").trim();
        if (!PairQr.isSupportedVersion(kv)) {
            c.send(PairQr.state(sid, Protocol.PAIR_QR_REFUSED, Protocol.PAIR_QR_WHY_VERSION, 0));
            return false;
        }
        if (PairQr.op(kv) == Protocol.PAIR_QR_OP_HIDE) {
            PairQr.Hide h = PairQr.parseHide(kv);
            if (h == null) {
                c.send(PairQr.state(sid, Protocol.PAIR_QR_REFUSED, Protocol.PAIR_QR_WHY_BAD, 0));
                return false;
            }
            Conn owner = null;
            boolean match;
            synchronized (this) {
                match = h.sid.equals(curSid) && h.id.equals(curId);
                if (match) {
                    owner = curConn;
                    clearLocked();
                }
            }
            c.send(PairQr.state(h.sid, Protocol.PAIR_QR_HIDDEN,
                    match ? Protocol.PAIR_QR_WHY_PHONE : Protocol.PAIR_QR_WHY_GONE, 0));
            if (owner != null && owner != c) {
                owner.send(PairQr.state(h.sid, Protocol.PAIR_QR_HIDDEN, Protocol.PAIR_QR_WHY_PHONE, 0));
                owner.close();
            }
            return false;
        }
        PairQr.Show show = PairQr.parseShow(kv);
        if (show == null) {
            c.send(PairQr.state(sid, Protocol.PAIR_QR_REFUSED, Protocol.PAIR_QR_WHY_BAD, 0));
            return false;
        }
        if (mode == Mode.SILENT) return true;
        if (mode == Mode.REFUSE) {
            c.send(PairQr.state(show.sid, Protocol.PAIR_QR_REFUSED, refuseWhy, 0));
            return false;
        }
        Conn old = null;
        String oldSid = null;
        synchronized (this) {
            if (curSid != null && !show.id.equals(curId)) {
                c.send(PairQr.state(show.sid, Protocol.PAIR_QR_REFUSED, Protocol.PAIR_QR_WHY_BUSY, 0));
                return false;
            }
            if (curSid != null) {
                old = curConn;
                oldSid = curSid;
            }
            curSid = show.sid;
            curId = show.id;
            curConn = c;
        }
        if (old != null) {
            old.send(PairQr.state(oldSid, Protocol.PAIR_QR_HIDDEN, Protocol.PAIR_QR_WHY_REPLACED, 0));
            if (old != c) old.close();
        }
        long d = shownDelayMs;
        if (d > 0) {
            try {
                Thread.sleep(d);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        c.send(PairQr.state(show.sid, Protocol.PAIR_QR_SHOWN, null, PairQr.clampTtl(show.ttlMs)));
        return true;
    }

    private static void closeQuietly(Closeable c) {
        try {
            if (c != null) c.close();
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            if (s != null) s.close();
        } catch (IOException ignored) {
        }
    }
}
