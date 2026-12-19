package com.local.mirror.sender.adb;

import com.local.mirror.proto.Message;
import com.local.mirror.proto.MessageReader;
import com.local.mirror.proto.MessageWriter;
import com.local.mirror.proto.PairQr;
import com.local.mirror.proto.Protocol;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 到电视的二维码连接（DESIGN-qr-pairing §7.2、§7.3、§6 规则 1–4）：新开一条 TCP 连接，交换前导 {@code MIRROR01}，
 * 首条消息就是 {@code PAIR_QR op=show}（不发 HELLO）；读 {@code PAIR_QR_STATE}；镜投醒着时每 5 秒发一次 PING，
 * 连续 2 次没回 PONG 算电视没了。拼和解析一律用 common 的 {@link PairQr}，不手写键名。
 *
 * <p>线程：一个读线程（连接、发 show、读回包）+ 一个 PING 线程（显示后才开）。发 {@code hide} 在调用方线程上写
 * （消息很小，写不会阻塞；写失败当连接已断）。
 *
 * <p>冻结（§6 规则 4）：镜投被冻住时两个线程都不跑，TCP 连接由内核照常应答；解冻后 PING 线程发现自己睡过了头，
 * 这一轮不算「没回」，免得刚解冻就误判电视没了。
 *
 * <p>日志不记 {@code qr}（含密码），只记 sid 和状态。
 */
public final class AdbQrTvLink implements QrDisplay {
    private static final String TAG = "镜投.二维码";
    /** 连电视最多等（§5.2）。 */
    static final int CONNECT_MS = 3_000;
    /** 发了 show 以后等回包的总时限（§7.3）。 */
    static final int REPLY_MS = 5_000;
    /** 醒着时 PING 的间隔（§7.2）。 */
    static final long PING_MS = 5_000L;
    /** 连续这么多次 PING 没回 PONG 算电视没了。 */
    static final int MAX_MISSED = 2;
    /** 发了 hide 以后最多等 hidden 这么久就关（§7.2）。 */
    static final long HIDE_WAIT_MS = 2_000L;

    /** 正式工厂。 */
    public static final Factory FACTORY = new Factory() {
        @Override
        public QrDisplay open(String host, int port) {
            return new AdbQrTvLink(host, port, CONNECT_MS, REPLY_MS, PING_MS);
        }

        @Override
        public void hideOnce(String host, int port, String sid, String phoneId, String why) {
            AdbQrTvLink.hideOnce(host, port, sid, phoneId, why, CONNECT_MS, (int) HIDE_WAIT_MS);
        }
    };

    private final String host;
    private final int port;
    private final int connectMs;
    private final int replyMs;
    private final long pingMs;

    private final AtomicBoolean ended = new AtomicBoolean();
    private final Object lock = new Object();
    // —— 受 lock 保护 ——
    private Socket socket;
    private MessageWriter writer;
    private boolean closed;
    private boolean hiding;
    private int missed;

    private volatile String sid = "";
    /** hide 要带手机 id：show 时记下（不是秘密）。 */
    private volatile String phoneIdForHide = "";
    private volatile Events events;
    private volatile boolean shown;

    AdbQrTvLink(String host, int port, int connectMs, int replyMs, long pingMs) {
        this.host = host;
        this.port = port;
        this.connectMs = connectMs;
        this.replyMs = replyMs;
        this.pingMs = pingMs;
    }

    @Override
    public void show(String sid, String phoneId, String phoneName, String qr, long ttlMs, Events ev) {
        // 先拼好（参数不对当场抛，不连电视）；Message 里的 qr 只活到这次写完
        Message msg = PairQr.show(sid, phoneId, phoneName, qr, ttlMs);
        this.sid = sid;
        this.phoneIdForHide = phoneId;
        this.events = ev;
        Thread t = new Thread(() -> run(msg), "镜投-二维码电视");
        t.setDaemon(true);
        t.start();
    }

    private void run(Message showMsg) {
        Socket s = new Socket();
        boolean connected = false;
        boolean answered = false;
        try {
            synchronized (lock) {
                if (closed) return;
                socket = s;
            }
            s.connect(new InetSocketAddress(host, port), connectMs);
            connected = true;
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            s.setSoTimeout(replyMs);
            MessageWriter w = new MessageWriter(new BufferedOutputStream(s.getOutputStream()));
            MessageReader r = new MessageReader(new BufferedInputStream(s.getInputStream()));
            synchronized (lock) {
                if (closed) return;
                writer = w;
            }
            w.writePreamble();
            w.write(showMsg);
            AdbLog.i(TAG, "已请电视显示二维码（sid " + sid + "）");
            r.readPreamble();
            while (true) {
                Message m = r.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
                if (m == null) break; // EOF
                if (m.type == Protocol.PONG) {
                    synchronized (lock) {
                        missed = 0;
                    }
                    continue;
                }
                if (m.type != Protocol.PAIR_QR_STATE) continue;
                PairQr.State st = PairQr.parseState(m.kv());
                if (st == null) {
                    AdbLog.w(TAG, "电视回的二维码状态读不懂，忽略");
                    continue;
                }
                if (!st.sid.isEmpty() && !st.sid.equals(sid)) continue;
                answered = true;
                if (st.isShown()) {
                    if (shown) continue;
                    shown = true;
                    s.setSoTimeout(0); // 显示期内电视不发心跳；靠 EOF 和 PING
                    AdbLog.i(TAG, "电视已显示二维码（sid " + sid + "，显示期 " + st.ttlMs / 1000 + " 秒）");
                    startPing();
                    Events ev = events;
                    if (ev != null && !isHidingOrClosed()) ev.onShown(st.ttlMs);
                } else if (st.isRefused()) {
                    AdbLog.i(TAG, "电视不显示二维码：" + st.why + "（sid " + sid + "）");
                    if (end()) events.onRefused(st.why);
                    return;
                } else {
                    AdbLog.i(TAG, "电视撤掉了二维码：" + st.why + "（sid " + sid + "）");
                    if (end()) events.onHidden(st.why);
                    return;
                }
            }
            // 对方关了连接
            if (!answered) {
                AdbLog.i(TAG, "电视没回包就断开了（多半是旧版本的接收端）");
                if (end()) events.onFailed(Failure.UNSUPPORTED);
            } else {
                AdbLog.i(TAG, "二维码连接被电视关了（sid " + sid + "）");
                if (end()) events.onFailed(Failure.LOST);
            }
        } catch (SocketTimeoutException e) {
            AdbLog.i(TAG, connected ? "电视 " + replyMs / 1000 + " 秒没回包" : "连电视超时");
            if (end()) events.onFailed(shown ? Failure.LOST : Failure.UNREACHABLE);
        } catch (IOException | RuntimeException e) {
            if (isHidingOrClosed()) {
                end();
                return;
            }
            AdbLog.i(TAG, (connected ? "二维码连接出错：" : "连不上电视：") + e.getClass().getSimpleName());
            Failure f = !connected ? Failure.UNREACHABLE : answered || shown ? Failure.LOST : Failure.UNSUPPORTED;
            if (end()) events.onFailed(f);
        } finally {
            closeQuietly();
        }
    }

    /** 第一个终结事件；我们自己 hide / close 过的不再回调。返回要不要回调。 */
    private boolean end() {
        if (!ended.compareAndSet(false, true)) return false;
        return !isHidingOrClosed() && events != null;
    }

    private boolean isHidingOrClosed() {
        synchronized (lock) {
            return hiding || closed;
        }
    }

    private void startPing() {
        Thread t = new Thread(this::pingLoop, "镜投-二维码心跳");
        t.setDaemon(true);
        t.start();
    }

    private void pingLoop() {
        long last = System.nanoTime() / 1_000_000L;
        while (true) {
            try {
                Thread.sleep(pingMs);
            } catch (InterruptedException e) {
                return;
            }
            long now = System.nanoTime() / 1_000_000L;
            boolean overslept = now - last > pingMs * 2; // 被冻过：这一轮不算没回
            last = now;
            MessageWriter w;
            synchronized (lock) {
                if (closed || hiding) return;
                if (overslept) missed = 0;
                if (missed >= MAX_MISSED) {
                    w = null;
                } else {
                    missed++;
                    w = writer;
                }
            }
            if (w == null) {
                AdbLog.i(TAG, "连续 " + MAX_MISSED + " 次 PING 电视没回（sid " + sid + "）");
                if (end()) events.onFailed(Failure.LOST);
                closeQuietly();
                return;
            }
            try {
                w.write(new Message(Protocol.PING, 0, now * 1000L, null));
            } catch (IOException e) {
                if (end()) events.onFailed(Failure.LOST);
                closeQuietly();
                return;
            }
        }
    }

    @Override
    public void hide(String why) {
        MessageWriter w;
        synchronized (lock) {
            if (closed || hiding) return;
            hiding = true;
            w = writer;
        }
        if (w == null) {
            // 还没连上：直接关（电视那边连接一断立即撤码，§6 规则 1）
            close();
            return;
        }
        try {
            w.write(PairQr.hide(sid, phoneIdForHide, why));
            AdbLog.i(TAG, "请电视撤码：" + why + "（sid " + sid + "）");
        } catch (IOException | RuntimeException e) {
            AdbLog.i(TAG, "撤码消息没发出去（连接已断，电视那边会因 EOF 撤码）：" + e.getClass().getSimpleName());
            close();
            return;
        }
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(HIDE_WAIT_MS);
            } catch (InterruptedException ignored) {
                // 照样关
            }
            close();
        }, "镜投-二维码撤码");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void close() {
        synchronized (lock) {
            closed = true;
        }
        closeQuietly();
    }

    private void closeQuietly() {
        Socket s;
        synchronized (lock) {
            s = socket;
        }
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
            // 已关
        }
    }

    /** 新开一条连接只发一条 hide（§7.2 末）。阻塞。 */
    static void hideOnce(String host, int port, String sid, String phoneId, String why, int connectMs, int waitMs) {
        Message msg;
        try {
            msg = PairQr.hide(sid, phoneId, why);
        } catch (IllegalArgumentException e) {
            AdbLog.w(TAG, "补发撤码：参数不对，不发");
            return;
        }
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), connectMs);
            s.setSoTimeout(waitMs);
            MessageWriter w = new MessageWriter(new BufferedOutputStream(s.getOutputStream()));
            w.writePreamble();
            w.write(msg);
            MessageReader r = new MessageReader(new BufferedInputStream(s.getInputStream()));
            r.readPreamble();
            Message m = r.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
            PairQr.State st = m != null && m.type == Protocol.PAIR_QR_STATE ? PairQr.parseState(m.kv()) : null;
            AdbLog.i(TAG, "补发撤码（sid " + sid + "，" + why + "）：电视回 " + (st == null ? "无" : st.state + "/" + st.why));
        } catch (IOException | RuntimeException e) {
            AdbLog.i(TAG, "补发撤码没成（电视多半已经因为连接断开撤了）：" + e.getClass().getSimpleName());
        }
    }
}
