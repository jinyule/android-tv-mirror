package com.jinyule.mirror.sender.adb;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;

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
 * <p>线程：一个读线程（连接、发 show、读回包）+ 一个 PING 线程（显示后才开）。发 {@code hide} 在单独的线程上写，
 * 调用方最多等 {@link #HIDE_SEND_WAIT_MS}（复检 m4：写卡住时不拖住拿着协调者锁的调用方）；从调用 {@code hide} 起
 * {@link #HIDE_WAIT_MS} 一定关连接（写卡住也关）。
 *
 * <p>判断电视没了（复检 m4）：从最后一次收到电视的消息（PONG、状态）起 {@code MAX_MISSED × PING_MS}（10 秒）还没
 * 收到任何东西就算没了，到点当场判，不再等下一轮 PING。
 *
 * <p>密码（复检 m6、O39）：传进来的 {@code qr} 是 {@code char[]}，{@link #show} 返回前就由 common 的
 * {@link PairQr#show(String, String, String, char[], long)} 直接拼进消息负载（中间不经过 String），这个数组不留、
 * 归调用方清零；负载和写出缓冲区写完就清零，不跟着读线程活到连接结束。
 *
 * <p>冻结（§6 规则 4）：镜投被冻住时两个线程都不跑；解冻后 PING 线程发现自己睡过了头，这一轮不算「没回」，免得刚解冻
 * 就误判电视没了。真机（第 29 轮 N1，OriginOS 6）：冻结时系统会把镜投的 TCP 连接重置，解冻后读线程报连接出错
 * （{@link Failure#LOST}），协调者用同一个 sid 重连（{@link #reattach}）。电视不再因为连接断开撤码，所以撤码一律发
 * {@code hide}：还没连上的重连连接、写不出去的 hide，都新开一条连接补发（{@link #hideOnce}）。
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
    /** 发了 hide 以后最多等 hidden 这么久就关（§7.2）。从调用 hide 算起，写卡住也一样。 */
    static final long HIDE_WAIT_MS = 2_000L;
    /** hide 的调用方最多等写出这么久（正常是当场写完：先 hide 再换通知的顺序靠它；写卡住就不等了）。 */
    static final long HIDE_SEND_WAIT_MS = 200L;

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
    private final long hideWaitMs;

    private final AtomicBoolean ended = new AtomicBoolean();
    private final Object lock = new Object();
    // —— 受 lock 保护 ——
    private Socket socket;
    private MessageWriter writer;
    private boolean closed;
    private boolean hiding;
    /** 最后一次收到电视消息的时刻（毫秒，单调钟）；显示后才用。 */
    private long lastHeard;
    /** show 消息的负载（含密码）：写完清零（复检 m6）。 */
    private byte[] showPayload;
    private WipingOutputStream out;

    private volatile String sid = "";
    /** hide 要带手机 id：show 时记下（不是秘密）。 */
    private volatile String phoneIdForHide = "";
    private volatile Events events;
    private volatile boolean shown;
    /** 这是断线后用同一个 sid 重连的连接（{@link #reattach}）：电视那边可能留着码，撤码不能只靠关连接。 */
    private volatile boolean tvMayHold;

    AdbQrTvLink(String host, int port, int connectMs, int replyMs, long pingMs) {
        this(host, port, connectMs, replyMs, pingMs, HIDE_WAIT_MS);
    }

    AdbQrTvLink(String host, int port, int connectMs, int replyMs, long pingMs, long hideWaitMs) {
        this.host = host;
        this.port = port;
        this.connectMs = connectMs;
        this.replyMs = replyMs;
        this.pingMs = pingMs;
        this.hideWaitMs = hideWaitMs;
    }

    /** 写出缓冲区能清零的 BufferedOutputStream（复检 m6：show 写完后缓冲区里还留着那几个字节）。 */
    static final class WipingOutputStream extends BufferedOutputStream {
        WipingOutputStream(java.io.OutputStream out) {
            super(out);
        }

        synchronized void wipe() {
            java.util.Arrays.fill(buf, (byte) 0);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            super.write(b, off, len);
            Runnable hook = afterBufferedWriteForTest;
            if (hook != null) hook.run();
        }

        synchronized boolean contains(byte[] needle) {
            return indexOf(buf, needle) >= 0;
        }
    }

    /** 单测：写出缓冲区收下一段之后跑（今晚夜检 minor 6：在帧头和负载之间插入清缓冲）。 */
    static volatile Runnable afterBufferedWriteForTest;
    /** 单测：show 写完、清缓冲之前跑。 */
    static volatile Runnable beforeShowWipeForTest;

    /** 单测用的输出流包装（模拟写卡住）；正式为原样。 */
    static volatile java.util.function.UnaryOperator<java.io.OutputStream> outWrap = o -> o;

    private static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    /** 清掉 show 的负载和写出缓冲区（复检 m6）。可以重复调。 */
    private void wipeShow() {
        byte[] p;
        WipingOutputStream o;
        MessageWriter w;
        synchronized (lock) {
            p = showPayload;
            o = out;
            w = writer;
        }
        if (p != null) java.util.Arrays.fill(p, (byte) 0);
        if (o == null) return;
        if (w == null) {
            o.wipe();
            return;
        }
        // 今晚夜检 minor 6：和写帧用同一把锁（MessageWriter 按自己写一整帧：帧头、负载、flush），不会清掉写到一半的 hide
        synchronized (w) {
            o.wipe();
        }
    }

    /** 单测用：内存里（show 的负载、写出缓冲区）还有没有这段字节（比如密码）。 */
    boolean holdsForTest(byte[] secret) {
        byte[] p;
        WipingOutputStream o;
        synchronized (lock) {
            p = showPayload;
            o = out;
        }
        return (p != null && indexOf(p, secret) >= 0) || (o != null && o.contains(secret));
    }

    static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }

    @Override
    public void show(String sid, String phoneId, String phoneName, char[] qr, long ttlMs, Events ev) {
        // 先拼好（参数不对当场抛，不连电视）；Message 里的 qr 只活到这次写完，传进来的数组不留（调用方清零）
        Message msg = PairQr.show(sid, phoneId, phoneName, qr, ttlMs);
        synchronized (lock) {
            showPayload = msg.payload;
        }
        this.sid = sid;
        this.phoneIdForHide = phoneId;
        this.events = ev;
        Thread t = new Thread(() -> run(msg), "镜投-二维码电视");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void reattach(String sid, String phoneId, String phoneName, char[] qr, long ttlMs, Events ev) {
        tvMayHold = true;
        show(sid, phoneId, phoneName, qr, ttlMs, ev);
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
            WipingOutputStream o = new WipingOutputStream(outWrap.apply(s.getOutputStream()));
            MessageWriter w = new MessageWriter(o);
            MessageReader r = new MessageReader(new BufferedInputStream(s.getInputStream()));
            synchronized (lock) {
                if (closed) return;
                writer = w;
                out = o;
            }
            w.writePreamble();
            w.write(showMsg);
            Runnable hook = beforeShowWipeForTest;
            if (hook != null) hook.run();
            wipeShow(); // 复检 m6：密码只活到这次写完
            AdbLog.i(TAG, "已请电视显示二维码（sid " + sid + "）");
            r.readPreamble();
            while (true) {
                Message m = r.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
                if (m == null) break; // EOF
                synchronized (lock) {
                    lastHeard = nowMs();
                }
                if (m.type == Protocol.PONG) continue;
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
            // 先关连接：别的线程卡在写上时（拿着写帧的锁）关掉就松开，清缓冲不会一直等
            closeQuietly();
            wipeShow();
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

    /**
     * 醒着时每 {@code pingMs} 发一次 PING；从最后一次收到电视消息起 {@code MAX_MISSED × pingMs} 什么都没收到，
     * 到点当场判电视没了（复检 m4：不再等下一轮 PING 才判，断电后 ≤ 10 秒）。睡过了头（被冻过）从醒来重新计。
     */
    private void pingLoop() {
        long lostMs = pingMs * MAX_MISSED;
        long nextPing = nowMs() + pingMs;
        while (true) {
            long now = nowMs();
            long due;
            synchronized (lock) {
                if (closed || hiding) return;
                due = Math.min(nextPing, lastHeard + lostMs);
            }
            if (due > now) {
                try {
                    Thread.sleep(due - now);
                } catch (InterruptedException e) {
                    return;
                }
                long woke = nowMs();
                if (woke - due > pingMs) {
                    // 被冻过：冻着的这段不算电视没回，从现在重新计，马上发一次
                    synchronized (lock) {
                        lastHeard = woke;
                    }
                    nextPing = woke;
                }
                continue;
            }
            boolean lost;
            MessageWriter w;
            synchronized (lock) {
                if (closed || hiding) return;
                lost = now - lastHeard >= lostMs;
                w = writer;
            }
            if (lost) {
                AdbLog.i(TAG, "电视 " + lostMs / 1000 + " 秒没回 PING（sid " + sid + "）");
                if (end()) events.onFailed(Failure.LOST);
                closeQuietly();
                return;
            }
            if (now < nextPing || w == null) continue;
            nextPing = now + pingMs;
            // 今晚夜检 minor 4：PING 在单独的线程上写，写卡住（发送缓冲满）也不拖住这里的失联计时；上一枚还没写完就不叠加
            if (!pingInFlight.compareAndSet(false, true)) continue;
            long ts = now;
            Thread pw = new Thread(() -> {
                try {
                    w.write(new Message(Protocol.PING, 0, ts * 1000L, null));
                } catch (IOException e) {
                    if (end()) events.onFailed(Failure.LOST);
                    closeQuietly();
                } finally {
                    pingInFlight.set(false);
                }
            }, "镜投-二维码心跳写");
            pw.setDaemon(true);
            pw.start();
        }
    }

    /** 有一枚 PING 正在写。 */
    private final AtomicBoolean pingInFlight = new AtomicBoolean();

    @Override
    public void hide(String why) {
        MessageWriter w;
        synchronized (lock) {
            if (closed || hiding) return;
            hiding = true;
            w = writer;
            // 还没连上：同一把锁里关掉，读线程不会再把 show 写出去（第 29 轮：电视不再因为连接断开撤码，不能让 show 漏出去）
            if (w == null) closed = true;
        }
        if (w == null) {
            closeQuietly();
            // 重连的连接：电视那边还留着这个会话的码，新开一条连接补发 hide
            if (tvMayHold) hideOnceAsync(why);
            return;
        }
        Message msg;
        try {
            msg = PairQr.hide(sid, phoneIdForHide, why);
        } catch (IllegalArgumentException e) {
            AdbLog.w(TAG, "撤码消息参数不对，直接关连接（电视上的码留到到点）：" + e.getMessage());
            close();
            return;
        }
        // 复检 m4：从现在起 hideWaitMs 一定关（写卡住也关）
        Thread closer = new Thread(() -> {
            try {
                Thread.sleep(hideWaitMs);
            } catch (InterruptedException ignored) {
                // 照样关
            }
            close();
        }, "镜投-二维码撤码");
        closer.setDaemon(true);
        closer.start();
        java.util.concurrent.CountDownLatch sent = new java.util.concurrent.CountDownLatch(1);
        Thread writerThread = new Thread(() -> {
            try {
                w.write(msg);
                AdbLog.i(TAG, "请电视撤码：" + why + "（sid " + sid + "）");
            } catch (IOException | RuntimeException e) {
                // 第 29 轮：电视不再因为连接断开撤码（等同一会话重连），新开一条连接补发
                AdbLog.i(TAG, "撤码消息没发出去（连接已断），新开连接补发：" + e.getClass().getSimpleName());
                close();
                sent.countDown();
                hideOnce(host, port, sid, phoneIdForHide, why, connectMs, (int) hideWaitMs);
            } finally {
                sent.countDown();
            }
        }, "镜投-二维码撤码写");
        writerThread.setDaemon(true);
        writerThread.start();
        try {
            // 正常当场写完（先 hide 再换通知）；写卡住就不等了，不拖住调用方
            if (!sent.await(HIDE_SEND_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                AdbLog.i(TAG, "撤码消息 " + HIDE_SEND_WAIT_MS + " ms 还没写出去，不等了（" + hideWaitMs + " ms 后关连接）");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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

    private void hideOnceAsync(String why) {
        String sidNow = sid;
        String idNow = phoneIdForHide;
        Thread t = new Thread(() -> hideOnce(host, port, sidNow, idNow, why, connectMs, (int) hideWaitMs), "镜投-二维码补发撤码");
        t.setDaemon(true);
        t.start();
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
            AdbLog.i(TAG, "补发撤码没成（电视多半不在线，码会留到到点）：" + e.getClass().getSimpleName());
        }
    }
}
