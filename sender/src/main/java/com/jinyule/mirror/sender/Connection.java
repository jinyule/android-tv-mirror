package com.jinyule.mirror.sender;


import com.jinyule.mirror.proto.ClockSync;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;
import com.jinyule.mirror.proto.TrustProof;
import com.jinyule.mirror.proto.TvTip;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;

/**
 * 与电视端的一条 TCP 连接。
 *
 * <p>线程模型：
 * <ul>
 *   <li>调用方线程：{@link #open} 里同步完成前导和 HELLO/HELLO_ACK 握手。</li>
 *   <li>读线程：处理 PING/RECV_REPORT/KEYFRAME_REQUEST/MODE/BYE。</li>
 *   <li>写线程：唯一写 socket 的线程。优先级：控制消息 &gt; 媒体；媒体里音频低延迟、视频不饿死（{@link MediaScheduler}：
 *       音频插到排队的视频前面，但视频排着时音频连续插队最多约 100ms，到了先发一条视频）；媒体队列有界，满了按拥塞规则丢弃。
 *       编码输出线程、音频线程只做非阻塞入队，绝不会被网络阻塞。</li>
 * </ul>
 *
 * <p>发送缓冲（DAY2 音画拥塞）：系统默认的 TCP 发送缓冲很大（实测 iQOO 默认 4MB、自动增长到 8MB），写 socket 从不阻塞，
 * 视频码率一冲高，积压全堆在内核里（实测 0.5～1.1MB），后写的音频只能排在这些视频后面，到电视晚 0.4～0.7 秒、被切掉。
 * 所以把发送缓冲限制到约 {@link #SEND_BUFFER_MS} 毫秒的码率（{@link #sendBufferBytes}），积压留在本进程的队列里，
 * 音频可以插到排队的视频前面。拥塞控制的积压时延从入队时刻算（{@link CongestionController#onSent}），和原来积压在内核里时一样。
 * 设了发送缓冲内核就不再自动扩大它，而发送窗口受它限制：高 RTT 链路上要装得下带宽时延积，否则吞吐被压到码率以下
 * （DAY2-review2 M3），所以同时不小于「目标码率 × 实测 RTT × 2」，RTT 还没测出来时按 {@link #ASSUMED_RTT_US} 算，
 * 上限 {@link #SEND_BUFFER_MAX}。每次设置后记下系统实际给的大小（日志、STATS 的 sndBufKB）。
 */
final class Connection {
    private static final String TAG = "镜投.连接";

    /** HELLO_ACK 的本地处理结果。只有有效新授权确实未保存时才提示检查手机存储。 */
    enum Acceptance {
        ACCEPTED, SAVE_FAILED, DELETED, INVALID_ACK;

        static Acceptance withoutStore(KeyValues ack) {
            if (TrustProof.key(ack) == null) return ACCEPTED;
            return ProtocolFields.tvId(ack) == null ? INVALID_ACK : SAVE_FAILED;
        }
    }

    interface Listener {
        /** 电视接受了（HELLO_ACK 在 {@link #helloAck}），读写线程还没启动：电视发的密钥要在发出下一条消息之前存好。 */
        default Acceptance onAccepted(Connection c) { return Acceptance.withoutStore(c.helloAck); }

        void onKeyFrameRequest(Connection c);

        void onModeRequest(Connection c, String mode);

        /** 电视端请求改画面填充方式（VIEW）。 */
        void onViewRequest(Connection c, String fit);

        /** 电视端能力变化（CAPS）。 */
        void onCaps(Connection c, KeyValues caps);

        void onRemoteBye(Connection c, String reason);

        void onLost(Connection c, Exception e);
    }

    /** 对端拒绝（HELLO_ACK accepted=0，或握手时直接回 BYE）。reason 是电视端给的原因（如 need_confirm、denied）。 */
    static final class RejectedException extends IOException {
        final String reason;
        /** A26 / P4：denied 时电视给的「多久后再请求不会被直接拒绝」，没带时为 -1。 */
        final long retryAfterMs;
        /** A26 / P4：denied 时的 denyScope（busy / idle），没带时为 null。 */
        final String denyScope;
        /** 第 51 节：电视说这台手机是第一次来（要在电视上按确认，不是换手机）。 */
        final boolean firstVisit;
        /** 回绝的是哪台电视，没带时为 null。 */
        final String tvId;
        /** 第 51 节：busy 时电视说等下去也不会问，只能扫码。老电视不带，当作在排队。 */
        boolean scanOnly;
        /** 第 58 节：电视自带的播放功能卡住了，要重启电视。老电视不带。 */
        boolean mediaStuck;

        RejectedException(String reason) {
            this(reason, -1, null);
        }

        RejectedException(String reason, long retryAfterMs, String denyScope) {
            this(reason, retryAfterMs, denyScope, false, null);
        }

        RejectedException(String reason, long retryAfterMs, String denyScope, boolean firstVisit, String tvId) {
            super(reason);
            this.reason = reason;
            this.retryAfterMs = retryAfterMs;
            this.denyScope = denyScope;
            this.firstVisit = firstVisit;
            this.tvId = tvId;
        }

        /**
         * 从 HELLO_ACK 解析。denied 时按 P4 读 retryAfterMs / denyScope（{@link ProtocolFields#denial}：
         * 没带 = 老电视按 busy + 60 秒，未知 scope 按 busy，idle 不倒数）。
         */
        static RejectedException fromAck(KeyValues kv) {
            String reason = kv.get("reason", "对端拒绝");
            boolean first = TrustProof.isFirstVisit(kv);
            String tvId = ProtocolFields.tvId(kv);
            if (Protocol.REASON_DENIED.equals(reason)) {
                ProtocolFields.Denial d = ProtocolFields.denial(kv);
                return new RejectedException(reason, d.isIdle() ? 0 : d.retryAfterMs, d.scope, first, tvId);
            }
            RejectedException e = new RejectedException(reason, -1, null, first, tvId);
            e.scanOnly = TrustProof.isScanOnly(kv);
            e.mediaStuck = ProtocolFields.isMediaStuck(kv);
            return e;
        }
    }

    /** TCP 已连上、但握手阶段失败（cause 是原始异常）。 */
    static class HandshakeException extends IOException {
        HandshakeException(Throwable cause) {
            super("握手失败: " + cause, cause);
        }
    }

    /** 本机终止了握手，不进网络重试。 */
    static final class TrustException extends HandshakeException {
        final Acceptance result;

        TrustException(Acceptance result) {
            super(new IOException(result == Acceptance.DELETED ? "电视记录已删除" : "未能保存电视授权"));
            this.result = result;
        }
    }

    private static final int CONNECT_TIMEOUT_MS = 3000;
    static final int WITHDRAW_TIMEOUT_MS = 1000;
    private static final int READ_TIMEOUT_MS = 5000;
    private static final long LL_QUEUE_LIMIT_BYTES = 1L << 20;
    private static final long Q_QUEUE_LIMIT_BYTES = 8L << 20;
    /** 音频队列上限：约 1.3 秒（48k 立体声 16bit 每 10ms 1936 字节），再晚的声音拥塞控制也会丢。 */
    private static final long AUDIO_QUEUE_LIMIT_BYTES = 256L << 10;
    /** 发送缓冲按目标码率至少留多少毫秒（系统还会再翻倍记账），见类说明。 */
    static final long SEND_BUFFER_MS = 50;
    static final int SEND_BUFFER_MIN = 64 << 10;
    static final int SEND_BUFFER_MAX = 1 << 20;
    /** RTT 还没测出来时按这么多算（不把缓冲一开始就压得很小）。 */
    static final long ASSUMED_RTT_US = 100_000;

    /**
     * 发送缓冲大小：目标码率（视频 + 音频）下 max（{@link #SEND_BUFFER_MS} 毫秒，2 × RTT）的量，限制在 64KB～1MB。
     *
     * @param rttUs 实测的路径 RTT（窗口内最小值）；&lt;= 0 表示还没测出来，按 {@link #ASSUMED_RTT_US}
     */
    static int sendBufferBytes(long videoBps, long rttUs) {
        // 仅视频的 50ms 就已到顶时直接返回；乘 RTT 前先按上限反算，避免极值绕回。
        if (videoBps >= SEND_BUFFER_MAX * 8000L / SEND_BUFFER_MS) return SEND_BUFFER_MAX;
        long bytesPerSec = (Math.max(0, videoBps) + CongestionController.AUDIO_BPS) / 8;
        long rtt = rttUs > 0 ? rttUs : ASSUMED_RTT_US;
        if (rtt > SEND_BUFFER_MAX * 500_000L / bytesPerSec) return SEND_BUFFER_MAX;
        long b = Math.max(bytesPerSec * SEND_BUFFER_MS / 1000, bytesPerSec * rtt / 500_000);
        return (int) Math.max(SEND_BUFFER_MIN, Math.min(SEND_BUFFER_MAX, b));
    }

    /** 媒体队列里的一项。 */
    private static final class MediaItem {
        final Message msg;
        final boolean video;
        final boolean mustSend;
        final long enqueueUs;

        MediaItem(Message msg, boolean video, boolean mustSend, long enqueueUs) {
            this.msg = msg;
            this.video = video;
            this.mustSend = mustSend;
            this.enqueueUs = enqueueUs;
        }
    }

    /** 控制消息在写出时才生成（PONG 的 t3 要取真正写出的时刻）。 */
    private interface ControlItem {
        Message build();
    }

    final String host;
    final int port;
    final KeyValues helloAck;
    final CongestionController cc;

    private final Socket socket;
    private final MessageReader reader;
    private final MessageWriter writer;
    private final Listener listener;
    private final ClockSync clock = new ClockSync();

    private final Object lock = new Object();
    private final ArrayDeque<ControlItem> control = new ArrayDeque<>();
    /** 音频（含 AUDIO_FORMAT）和视频（含 VIDEO_FORMAT）各一个队列，各自保持顺序；写线程先写音频。 */
    private final ArrayDeque<MediaItem> audioQ = new ArrayDeque<>();
    private final ArrayDeque<MediaItem> videoQ = new ArrayDeque<>();
    private long audioQueuedBytes;
    private long videoQueuedBytes;
    /** 当前设置的发送缓冲（写线程维护）。 */
    private int sendBuffer;
    /** 系统实际给的发送缓冲（getSendBufferSize，Linux 一般是设置值的 2 倍；未知时 -1）。 */
    private volatile int sendBufferActual = -1;
    /** 读线程收到第一个 RTT 样本后置位，写线程看到就立刻按实测 RTT 重设发送缓冲（不等每秒一次）。 */
    private volatile boolean firstRttPending;
    private boolean rttSeen;
    /** 音频 / 视频之间的调度（写线程，持锁时用）。 */
    private final MediaScheduler scheduler = new MediaScheduler();
    private boolean closing;
    private volatile boolean closed;
    /** 对端发来 BYE 时的 reason（A20 候选连接判断「Y 结束了这次投屏」）。 */
    private volatile String remoteByeReason;
    /** 连接因异常断开时的原因。 */
    private volatile Exception lostCause;
    /** 最近一次收到的 CAPS（候选连接提交前收到的也不会丢，提交时补用）。 */
    private volatile KeyValues lastCaps;
    private Thread readThread;
    private Thread writeThread;

    /** 音频在手机上等了多久（写线程维护），每秒超过 {@link #AUDIO_WAIT_LOG_US} 时记一行，便于看拥塞时声音卡在哪。 */
    private long audioWaitMaxUs;
    private long audioWriteMaxUs;
    private static final long AUDIO_WAIT_LOG_US = LateSends.LATE_US;
    /** 声音晚发了几次，判断「网络有点慢」用（BEHAVIOR-SPEC 第 53 节）。 */
    private final LateSends lateSends = new LateSends();

    // 统计（写线程维护）
    private volatile long sendBps;
    private volatile StatsSource statsSource;

    /** 供 STATS 消息附带编码端统计。 */
    interface StatsSource {
        void fill(KeyValues kv);
    }

    private Connection(String host, int port, Socket socket, MessageReader reader, MessageWriter writer,
                       KeyValues helloAck, CongestionController cc, Listener listener) {
        this.host = host;
        this.port = port;
        this.socket = socket;
        this.reader = reader;
        this.writer = writer;
        this.helloAck = helloAck;
        this.cc = cc;
        this.listener = listener;
    }

    /**
     * 连接并完成握手，成功后读写线程已启动。TCP 连接阶段的异常原样抛出（被拒、超时、不可达），
     * 握手阶段的异常包成 {@link HandshakeException}，电视端明确拒绝抛 {@link RejectedException}。
     *
     * @param s   调用方新建、尚未连接的 Socket：用户点"停止"时调用方关闭它，可以立刻打断正在进行的连接/握手
     * @param res 用户选的清晰度（1080/720），和电视能力一起决定默认码率 */
    static Connection open(Socket s, String host, int port, KeyValues hello, String mode, int res, boolean audioOn,
                           CongestionController.Actions actions, Listener listener) throws IOException {
        try {
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        } catch (IOException | RuntimeException e) {
            closeQuietly(s);
            throw e;
        }
        // TCP 已连上：之后的错误（对端立即关闭、协议错误、读超时）都算握手失败，见 ConnectFailure
        try {
            s.setSoTimeout(READ_TIMEOUT_MS);
            MessageWriter w = new MessageWriter(new BufferedOutputStream(s.getOutputStream(), 64 * 1024));
            MessageReader r = new MessageReader(new BufferedInputStream(s.getInputStream(), 64 * 1024));
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO, hello));
            r.readPreamble();
            Message ack = r.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
            if (ack == null) throw new IOException("握手时对端关闭连接");
            if (ack.type == Protocol.BYE) throw new RejectedException(ack.kv().get("reason", "对端结束"));
            if (ack.type != Protocol.HELLO_ACK) throw new IOException("期望 HELLO_ACK，收到 " + ack);
            KeyValues kv = ack.kv();
            if (kv.getInt("accepted", 1) == 0) throw RejectedException.fromAck(kv);
            if (kv.getInt("proto", Protocol.VERSION) != Protocol.VERSION) {
                throw new RejectedException("协议版本不一致: " + kv.get("proto", "?"));
            }
            long maxBitrate = kv.getLong("maxBitrate", 0);
            // 默认码率按各模式的编码上限（maxFps.<mode>/maxSize.<mode>）换算
            int[] bps = Caps.defaultBitrates(kv, res);
            CongestionController cc = new CongestionController(actions, mode, maxBitrate, bps[0], bps[1],
                    audioOn, w.bytesWritten(), Protocol.nowUs());
            Connection c = new Connection(host, port, s, r, w, kv, cc, listener);
            // 握手后的任意消息（包括 PING、BYE）都会让电视确认授权。失败只能断开。
            Acceptance result = listener.onAccepted(c);
            if (s.isClosed()) throw new IOException("握手已取消");
            if (result == Acceptance.INVALID_ACK) throw new IOException("电视授权缺少有效电视编号");
            if (result != Acceptance.ACCEPTED) throw new TrustException(result);
            c.start();
            return c;
        } catch (RejectedException | TrustException e) {
            closeQuietly(s);
            throw e;
        } catch (IOException | RuntimeException e) {
            closeQuietly(s);
            throw new HandshakeException(e);
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    /** P8：另开短连接，第一条消息直接撤回。关屏时兼容只按 id 撤回的旧电视，等它处理后关连接。 */
    static void withdrawConfirmation(Socket socket, Target target, String senderId, String waitId, boolean awaitClose)
            throws IOException {
        try (Socket s = socket) {
            if (senderId == null || senderId.isEmpty()) return;
            s.connect(new InetSocketAddress(target.host, target.port), WITHDRAW_TIMEOUT_MS);
            MessageWriter writer = new MessageWriter(new BufferedOutputStream(s.getOutputStream()));
            writer.writePreamble();
            writer.write(Message.kv(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_USER)
                    .put("id", senderId).put(Protocol.KEY_WAIT_ID, waitId)));
            if (awaitClose) {
                // 旧 MirrorService 先发前导，再处理撤回并关闭。EOF 不是协议回执，超时由调用方放行。
                s.setSoTimeout(WITHDRAW_TIMEOUT_MS);
                new MessageReader(s.getInputStream()).readPreamble();
                if (s.getInputStream().read() != -1) throw new IOException("撤回连接返回了额外数据");
            }
        }
    }

    private void start() {
        readThread = new Thread(this::readLoop, "镜投-读");
        writeThread = new Thread(this::writeLoop, "镜投-写");
        writeThread.setPriority(Thread.MAX_PRIORITY - 1);
        readThread.start();
        writeThread.start();
    }

    void setStatsSource(StatsSource s) {
        statsSource = s;
    }

    long lateSends() {
        return lateSends.count();
    }

    long sendBps() {
        return sendBps;
    }

    /** 连接是否已关闭（本端关闭、对端 BYE、异常断开）。 */
    boolean isClosed() {
        return closed;
    }

    /** 对端 BYE 的 reason，没有收到 BYE 时为 null。 */
    String remoteByeReason() {
        return remoteByeReason;
    }

    /** 异常断开的原因，没有时为 null。 */
    Exception lostCause() {
        return lostCause;
    }

    /** 最近一次收到的 CAPS，没有时为 null。 */
    KeyValues lastCaps() {
        return lastCaps;
    }

    long bestRttMs() {
        synchronized (clock) {
            long r = clock.bestRttUs();
            return r < 0 ? -1 : r / 1000;
        }
    }

    // ---------------- 入队（任意线程，非阻塞） ----------------

    void sendVideoFormat(KeyValues kv) {
        enqueueMedia(Message.kv(Protocol.VIDEO_FORMAT, kv), true, true);
    }

    void sendAudioFormat(KeyValues kv) {
        enqueueMedia(Message.kv(Protocol.AUDIO_FORMAT, kv), false, true);
    }

    void sendVideo(byte[] data, int flags, long ptsUs) {
        boolean config = (flags & Protocol.FLAG_CODEC_CONFIG) != 0;
        enqueueMedia(new Message(Protocol.VIDEO_DATA, flags, ptsUs, data), true, config);
    }

    void sendAudio(byte[] pcm, long ptsUs) {
        enqueueMedia(new Message(Protocol.AUDIO_DATA, 0, ptsUs, pcm), false, false);
    }

    void sendMode(String mode) {
        final Message m = Message.kv(Protocol.MODE, new KeyValues().put("mode", mode));
        enqueueControl(() -> m);
    }

    void sendView(String fit) {
        final Message m = Message.kv(Protocol.VIEW, new KeyValues().put("fit", fit));
        enqueueControl(() -> m);
    }

    /** 让电视写 / 收起一段说明（第 60 节），只能是 {@link TvTip} 的代号。 */
    void sendTvTip(String code) {
        final Message m = TvTip.message(code);
        enqueueControl(() -> m);
    }

    private void enqueueMedia(Message m, boolean video, boolean mustSend) {
        synchronized (lock) {
            if (closing) return;
            long limit = !video ? AUDIO_QUEUE_LIMIT_BYTES
                    : Protocol.MODE_QUALITY.equals(cc.mode()) ? Q_QUEUE_LIMIT_BYTES : LL_QUEUE_LIMIT_BYTES;
            long queued = video ? videoQueuedBytes : audioQueuedBytes;
            if (!mustSend && queued + m.wireSize() > limit) {
                if (video) {
                    cc.onLocalVideoDrop();
                } else {
                    cc.onLocalAudioDrop();
                }
                return;
            }
            MediaItem item = new MediaItem(m, video, mustSend, Protocol.nowUs());
            if (video) {
                videoQ.addLast(item);
                videoQueuedBytes += m.wireSize();
            } else {
                audioQ.addLast(item);
                audioQueuedBytes += m.wireSize();
            }
            lock.notifyAll();
        }
    }

    private void enqueueControl(ControlItem item) {
        synchronized (lock) {
            if (closing) return;
            control.addLast(item);
            lock.notifyAll();
        }
    }

    // ---------------- 写线程 ----------------

    private void writeLoop() {
        adjustSendBuffer();
        long nextPingUs = Protocol.nowUs() + 200_000;
        long nextStatsUs = Protocol.nowUs() + 1_000_000;
        long rateWindowStartUs = Protocol.nowUs();
        long rateWindowBytes = 0;
        boolean byeSent = false;
        try {
            while (true) {
                ControlItem ctl = null;
                MediaItem item = null;
                boolean exitAfter = false;
                synchronized (lock) {
                    while (control.isEmpty() && audioQ.isEmpty() && videoQ.isEmpty() && !closing && !firstRttPending) {
                        long now = Protocol.nowUs();
                        long wait = Math.min(nextPingUs, nextStatsUs) - now;
                        if (wait <= 0) break;
                        lock.wait(Math.max(1, Math.min(50, wait / 1000)));
                        cc.tick(Protocol.nowUs());
                    }
                    if (!control.isEmpty()) {
                        ctl = control.pollFirst();
                    } else if (closing) {
                        exitAfter = true;
                    } else if (!audioQ.isEmpty() || !videoQ.isEmpty()) {
                        if (scheduler.pickAudio(!audioQ.isEmpty(), !videoQ.isEmpty(), Protocol.nowUs())) {
                            item = audioQ.pollFirst();
                            audioQueuedBytes -= item.msg.wireSize();
                            scheduler.onAudioTaken(item.msg.wireSize());
                        } else {
                            item = videoQ.pollFirst();
                            videoQueuedBytes -= item.msg.wireSize();
                        }
                    }
                }
                if (exitAfter) break;

                long now = Protocol.nowUs();
                cc.tick(now);
                Message out = null;
                if (ctl != null) {
                    out = ctl.build();
                    if (out.type == Protocol.BYE) byeSent = true;
                } else if (item != null) {
                    if (item.mustSend) {
                        out = item.msg;
                    } else if (item.video) {
                        boolean key = item.msg.hasFlag(Protocol.FLAG_KEY_FRAME);
                        if (cc.shouldSendVideo(key, false, item.enqueueUs, now)) out = item.msg;
                    } else if (cc.shouldSendAudio(item.enqueueUs, now)) {
                        out = item.msg;
                    }
                }
                if (out != null) {
                    long t = Protocol.nowUs();
                    writer.write(out);
                    // 媒体从入队算起：积压现在留在本进程队列里，排队的时间也是积压（见类说明）
                    cc.onSent(out.wireSize(), item != null ? Math.min(t, item.enqueueUs) : t);
                    rateWindowBytes += out.wireSize();
                    if (item != null && !item.video) {
                        audioWaitMaxUs = Math.max(audioWaitMaxUs, t - item.enqueueUs);
                        audioWriteMaxUs = Math.max(audioWriteMaxUs, Protocol.nowUs() - t);
                    }
                }
                // 丢掉的也算：都等到要丢了，电视那边一样是断的。没开声音时看画面
                if (item != null && !item.mustSend && item.video != cc.audioOn()) {
                    lateSends.sent(item.enqueueUs, Protocol.nowUs());
                }
                if (byeSent) break;
                if (firstRttPending) {
                    firstRttPending = false;
                    adjustSendBuffer();
                }

                now = Protocol.nowUs();
                if (now >= nextPingUs) {
                    nextPingUs = now + 1_000_000;
                    long t1 = Protocol.nowUs();
                    Message ping = new Message(Protocol.PING, 0, t1, null);
                    writer.write(ping);
                    cc.onSent(ping.wireSize(), t1);
                }
                if (now >= nextStatsUs) {
                    if (audioWaitMaxUs + audioWriteMaxUs > AUDIO_WAIT_LOG_US) {
                        Log.i(TAG, "近 1 秒音频在手机上最多排队 " + audioWaitMaxUs / 1000 + "ms、写出 " + audioWriteMaxUs / 1000
                                + "ms（网络积压 " + cc.netDelayMs() + "ms）");
                    }
                    audioWaitMaxUs = 0;
                    audioWriteMaxUs = 0;
                    adjustSendBuffer();
                    nextStatsUs = now + 1_000_000;
                    long dt = now - rateWindowStartUs;
                    sendBps = dt > 0 ? rateWindowBytes * 8L * 1_000_000L / dt : 0;
                    rateWindowStartUs = now;
                    rateWindowBytes = 0;
                    Message stats = Message.kv(Protocol.STATS, buildStats());
                    writer.write(stats);
                    cc.onSent(stats.wireSize(), Protocol.nowUs());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            failed(e);
            return;
        }
        closeSocket();
    }

    /** 按当前码率和实测 RTT 调整发送缓冲（写线程，启动时和每秒一次；差得不多不动）。 */
    private void adjustSendBuffer() {
        long bitrate = cc.bitrate();
        long rttUs;
        synchronized (clock) {
            rttUs = clock.bestRttUs();
        }
        int want = sendBufferBytes(bitrate, rttUs);
        if (sendBuffer > 0 && Math.abs(want - sendBuffer) < sendBuffer / 4) return;
        try {
            socket.setSendBufferSize(want);
            sendBuffer = want;
            sendBufferActual = socket.getSendBufferSize();
            Log.i(TAG, "发送缓冲设为 " + want / 1024 + "KB（码率 " + bitrate / 1000 + "kbps、RTT "
                    + (rttUs > 0 ? String.format(java.util.Locale.US, "%.1fms", rttUs / 1000.0) : "未测出、按 "
                    + ASSUMED_RTT_US / 1000 + "ms") + "），系统实际给 " + sendBufferActual / 1024 + "KB");
        } catch (IOException | RuntimeException e) {
            // 设不了就按系统默认，只是拥塞时音频可能排在视频后面
            sendBuffer = want;
            Log.w(TAG, "设置发送缓冲失败: " + e);
        }
    }

    private KeyValues buildStats() {
        CongestionController.Snapshot s = cc.snapshot();
        KeyValues kv = new KeyValues()
                .put("mode", s.mode)
                .put("bitrate", s.bitrate)
                .put("sendBps", sendBps)
                .put("sentBytes", s.sentBytes)
                .put("inflightBytes", s.inflightBytes)
                .put("netDelayMs", s.netDelayMs)
                .put("rttMs", bestRttMs())
                .put("congested", s.congested ? 1 : 0)
                .put("encDropped", s.droppedVideo)
                .put("audioDropped", s.droppedAudio)
                .put("congestionEvents", s.congestionEvents)
                .put("sndBufKB", sendBufferActual < 0 ? -1 : sendBufferActual / 1024);
        StatsSource src = statsSource;
        if (src != null) src.fill(kv);
        return kv;
    }

    // ---------------- 读线程 ----------------

    private void readLoop() {
        try {
            while (!closed) {
                Message m;
                try {
                    m = reader.read();
                } catch (SocketTimeoutException e) {
                    throw new IOException(READ_TIMEOUT_MS / 1000 + " 秒没有收到电视端任何消息", e);
                }
                if (m == null) throw new IOException("电视端关闭了连接");
                long now = Protocol.nowUs();
                switch (m.type) {
                    case Protocol.PING: {
                        final long t1 = m.ptsUs;
                        final long t2 = now;
                        enqueueControl(() -> ClockSync.makePong(t1, t2, Protocol.nowUs()));
                        break;
                    }
                    case Protocol.PONG: {
                        long[] t = ClockSync.parsePong(m);
                        long rtt;
                        synchronized (clock) {
                            rtt = clock.addSample(m.ptsUs, t[0], t[1], now);
                        }
                        if (rtt > 0) cc.onRttSample(Math.max(rtt, 1000));
                        if (rtt > 0 && !rttSeen) {
                            rttSeen = true;
                            firstRttPending = true;
                            synchronized (lock) {
                                lock.notifyAll();
                            }
                        }
                        break;
                    }
                    case Protocol.RECV_REPORT:
                        cc.onReport(m.kv().getLong("bytes", 0), now);
                        break;
                    case Protocol.KEYFRAME_REQUEST:
                        listener.onKeyFrameRequest(this);
                        break;
                    case Protocol.MODE:
                        listener.onModeRequest(this, m.kv().get("mode", ""));
                        break;
                    case Protocol.VIEW:
                        listener.onViewRequest(this, m.kv().get("fit", ""));
                        break;
                    case Protocol.CAPS:
                        lastCaps = m.kv();
                        listener.onCaps(this, m.kv());
                        break;
                    case Protocol.BYE:
                        remoteByeReason = m.kv().get("reason", "");
                        synchronized (lock) {
                            closed = true;
                            closing = true;
                            lock.notifyAll();
                        }
                        closeSocket();
                        listener.onRemoteBye(this, m.kv().get("reason", ""));
                        return;
                    default:
                        // 未知/不关心的消息忽略
                        break;
                }
            }
        } catch (IOException | RuntimeException e) {
            failed(e);
        }
    }

    private void failed(Exception e) {
        boolean notify;
        synchronized (lock) {
            notify = !closed && !closing;
            if (notify) lostCause = e;
            closed = true;
            closing = true;
            lock.notifyAll();
        }
        closeSocket();
        if (notify) {
            Log.w(TAG, "连接断开: " + e);
            listener.onLost(this, e);
        }
    }

    // ---------------- 关闭 ----------------

    /** 发送 BYE 后关闭（最多等 waitMs 让 BYE 写出去）。reason 为 null 时直接关闭。 */
    void close(String byeReason, long waitMs) {
        synchronized (lock) {
            if (closed) return;
            if (byeReason != null && !closing) {
                final Message bye = Message.kv(Protocol.BYE, new KeyValues().put("reason", byeReason));
                control.addLast(() -> bye);
            }
            closing = true;
            audioQ.clear();
            videoQ.clear();
            audioQueuedBytes = 0;
            videoQueuedBytes = 0;
            lock.notifyAll();
        }
        if (byeReason != null && writeThread != null && Thread.currentThread() != writeThread) {
            try {
                writeThread.join(waitMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        closed = true;
        closeSocket();
    }

    /** 同 {@link #close}，但放到后台线程执行，不阻塞调用方（控制线程不等 BYE 写完，A20.5）。 */
    void closeAsync(String byeReason, long waitMs) {
        Thread t = new Thread(() -> close(byeReason, waitMs), "镜投-关闭");
        t.setDaemon(true);
        t.start();
    }

    private void closeSocket() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
