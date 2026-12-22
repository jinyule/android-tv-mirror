package com.jinyule.mirror.receiver;

import android.util.Log;

import com.jinyule.mirror.proto.ClockSync;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;

import java.io.IOException;
import java.net.Socket;

/**
 * 一条二维码配对连接（DESIGN-qr-pairing §7.2）：首条消息是 {@code PAIR_QR}，握手线程认出后交给这里，
 * 握手槽位随即释放。单独一个读线程，处理 {@code PAIR_QR}（show / hide / 同 id 的新 show）、{@code PING}（回 PONG）、
 * {@code BYE}（撤它的码、关），其余类型忽略；回 {@code PAIR_QR_STATE}。
 *
 * <p>读超时：显示期 + 拉起时限 + 5 秒，不要求心跳（冻住的手机发不出东西，但连接还在，§6 原则 4）；SO_KEEPALIVE 打开。
 * 连接 EOF / 读出错 / 读超时 → {@link QrPairHub#onPeerClosed}：第 29 轮起码不撤，留到到点、等同一会话的手机重连
 * （首条是带同一 sid 的 show）。
 *
 * <p>日志里的 KV 一律用 {@link PairQr#redact}，不打 qr。
 */
final class QrPairChannel implements QrPairHub.Peer, Runnable {
    private static final String TAG = "QrPairChannel";
    /** 还没有被接受的 show 时的读超时（只等 hide 的回包这类短交互）。 */
    static final int IDLE_READ_TIMEOUT_MS = 10_000;

    private final QrPairHub hub;
    private final Socket socket;
    private final MessageReader reader;
    private final MessageWriter writer;
    private final DeadlineInputStream deadlineIn;
    private Message first;
    private final String tag;
    private volatile boolean closed;

    /**
     * @param deadlineIn 握手阶段的截止流（{@link Session#readHello} 建的），这里取消截止；单测里可以为 null
     * @param first      握手线程读到的首条消息（PAIR_QR）
     */
    QrPairChannel(QrPairHub hub, Socket socket, MessageReader reader, MessageWriter writer,
                  DeadlineInputStream deadlineIn, Message first, String tag) {
        this.hub = hub;
        this.socket = socket;
        this.reader = reader;
        this.writer = writer;
        this.deadlineIn = deadlineIn;
        this.first = first;
        this.tag = tag;
    }

    /** 起读线程。 */
    void start() {
        new Thread(this, "镜投-二维码" + tag).start();
    }

    @Override
    public void run() {
        try {
            if (deadlineIn != null) deadlineIn.disarm(IDLE_READ_TIMEOUT_MS);
            else socket.setSoTimeout(IDLE_READ_TIMEOUT_MS);
            socket.setKeepAlive(true);
            Message m = first;
            first = null;
            while (m != null && !closed) {
                handle(m);
                if (closed) break;
                m = reader.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
            }
        } catch (IOException e) {
            if (!closed) Log.i(TAG, tag + " 连接结束：" + e);
        } catch (RuntimeException e) {
            Log.e(TAG, tag + " 处理出错", e);
        } catch (OutOfMemoryError e) {
            Log.e(TAG, tag + " 内存不足");
        } finally {
            close();
            hub.onPeerClosed(this);
        }
    }

    private void handle(Message m) throws IOException {
        switch (m.type) {
            case Protocol.PAIR_QR:
                handlePairQr(m.kv());
                break;
            case Protocol.PING:
                send(ClockSync.makePong(m.ptsUs, Protocol.nowUs(), Protocol.nowUs()));
                break;
            case Protocol.BYE:
                Log.i(TAG, tag + " 手机发了 BYE");
                hub.onBye(this); // 手机明说要走：撤它的码（只有异常断开才留码，第 29 轮）
                close();
                break;
            default:
                // 其余类型忽略
                break;
        }
    }

    private void handlePairQr(KeyValues kv) throws IOException {
        Log.i(TAG, tag + " PAIR_QR " + PairQr.redact(kv));
        String sid = kv.get(PairQr.KEY_SID, "").trim();
        if (!PairQr.isSupportedVersion(kv)) {
            refuse(sid, Protocol.PAIR_QR_WHY_VERSION);
            return;
        }
        String op = PairQr.op(kv);
        if (op == Protocol.PAIR_QR_OP_SHOW) {
            PairQr.Show s = PairQr.parseShow(kv);
            QrMatrix matrix = s == null ? null : QrMatrix.encode(s.qr, QrPairPolicy.MAX_QR_VERSION);
            if (matrix == null) {
                refuse(sid, Protocol.PAIR_QR_WHY_BAD);
                return;
            }
            socket.setSoTimeout(readTimeoutMs(s.ttlMs));
            hub.onShow(this, s, matrix);
        } else if (op == Protocol.PAIR_QR_OP_HIDE) {
            PairQr.Hide h = PairQr.parseHide(kv);
            if (h == null) {
                refuse(sid, Protocol.PAIR_QR_WHY_BAD);
                return;
            }
            hub.onHide(this, h);
        } else {
            refuse(sid, Protocol.PAIR_QR_WHY_BAD);
        }
    }

    /** 读超时 = 钳过的显示期 + 拉起时限 + 5 秒。 */
    static int readTimeoutMs(long ttlMs) {
        return (int) (PairQr.clampTtl(ttlMs) + QrPairHub.SHOWN_WAIT_MS + QrPairHub.READ_SLACK_MS);
    }

    private void refuse(String sid, String why) {
        Log.i(TAG, tag + " 拒绝：" + why);
        QrPairHub.refuse(this, sid, why).run();
    }

    @Override
    public void send(Message m) {
        if (closed) return;
        try {
            writer.write(m);
        } catch (IOException e) {
            Log.i(TAG, tag + " 写不出去：" + e);
            close();
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    boolean isClosed() {
        return closed;
    }

    @Override
    public String toString() {
        return "QrPairChannel" + tag;
    }
}
