package com.jinyule.mirror.receiver;

import android.util.Log;
import android.view.Surface;

import com.jinyule.mirror.proto.ClockSync;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;
import com.jinyule.mirror.proto.TrustProof;
import com.jinyule.mirror.proto.TvTip;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 一个手机连接。线程：
 * - 读线程：解析消息，视频/音频放进各自队列（不阻塞），控制消息就地处理，PING 立即回 PONG；
 * - 控制线程：PING（开头 5 次间隔 50ms，之后每秒）、RECV_REPORT（每 100ms，关键帧后立即）、
 *   KEYFRAME_REQUEST（节流 500ms）、MODE 请求、播放延迟自适应；
 * - 视频输入/输出线程、音频线程见 {@link VideoPipeline}、{@link AudioPipeline}。
 */
final class Session implements VideoPipeline.Host, AudioPipeline.Host {
    private static final String TAG = "MirrorSession";
    private static final int READ_TIMEOUT_MS = 10000;
    private static final long KEYFRAME_REQUEST_INTERVAL_US = 500000L;
    /** MediaCodec 路径最多稳定显示 30fps（海思解码 + SurfaceFlinger 30Hz），见 DESIGN.md 第 2 节。 */
    static final int MAX_FPS = 30;
    /** 编码分辨率上限。 */
    static final String MAX_SIZE = "1920x1080";
    /** 视频层管线（正式方案）：60Hz；两种模式都下发 1080 框，分辨率由用户在手机上选。 */
    static final int VO_MAX_FPS = 60;
    static final String VO_MAX_SIZE = "1920x1080";
    /** 海思解码器实测：固定攒约 4 帧才出帧（30fps 时约 140ms）。 */
    private static final double DEFAULT_DECODE_DEPTH = 4.0;

    private static int nextId = 1;
    private static final java.util.concurrent.atomic.AtomicLong HELLO_ORDER = new java.util.concurrent.atomic.AtomicLong();
    private long readOrder;

    final int id;
    private final Socket socket;
    private final String remote;
    /** 一开始就记下：Android 上 socket 关掉以后 getInetAddress() 返回 null。 */
    private final String remoteIp;
    private MessageReader reader;
    private DeadlineInputStream deadlineIn;
    private MessageWriter writer;

    final Stats stats = new Stats();
    final PlayoutClock clock = new PlayoutClock();
    /** 当前视频管线：默认视频层，出错时整体换成 MediaCodec（同一会话内不再换回）。 */
    volatile VideoSink video;
    final AudioPipeline audio;
    /** 视频层管线；null 表示走 MediaCodec（4.4 缺省、debug.mirror.vo=0 或已退回）。 */
    volatile HiVoVideoPipeline hiVo;
    private volatile boolean fellBack;
    private volatile String fallbackReason = "";
    private long maxBitrate;
    // 最近一次 VIDEO_FORMAT / CODEC_CONFIG，退回时交给新管线，不必等手机重建编码器
    private volatile KeyValues lastVideoFormat;
    private volatile Message lastCodecConfig;
    /** quality 下视频延后多少写给视频层（对齐音频），控制线程每秒调整。 */
    /** 屏幕上那一帧和同一时刻的声音差多少：这一秒的平均 / 最大（日志用）。 */
    private String avSame = "未知";
    private long llAvAllowUs = LL_AV_ALLOW_US;

    /** HELLO 里手机的持久随机标识（缺失时为空串，按"不同设备"处理）。 */
    volatile String deviceId = "";
    private int proto = -1;
    volatile String senderName = "";
    volatile String senderModel = "";
    /** A6 / P1：HELLO 里手机本轮已等 / 预算还剩的毫秒数（已钳范围）；没带为 {@link ProtocolFields#ABSENT}。 */
    volatile long waitMs = ProtocolFields.ABSENT;
    volatile long waitLeftMs = ProtocolFields.ABSENT;
    /** 第 51 节：HELLO 里的信任证明、是不是带着有效的扫码令牌。 */
    TrustProof.Proof trustProof = TrustProof.read(null);
    boolean scannedCode;
    private String scannedToken;
    /** 接受它的那次判定（{@link MirrorHub#admit}），没接受过时为 null。 */
    volatile TakeoverPolicy.Decision admission;
    /** 曾在 Hub 中成功启动。清理以后仍由显示它的播放页负责本代退出；只在 Hub 锁内读写。 */
    boolean activated;
    /** 接受它时电视上忘过几次手机（{@link MirrorHub#forgetPhone}、{@link MirrorHub#forgetPhones}）；之后又把它忘了，这次就什么都不记。 */
    int forgetGen;
    /** 要记住这台手机（第一次，或老手机升级后补密钥）；false = 已经记着，只更新时间。 */
    boolean trustNew;
    /** 随 HELLO_ACK 发给手机的新密钥；null = 不发（老手机、已经有了）。 */
    String trustKey;
    /** 第一次被这台电视记住（播放页提示「已记住这台手机」）。 */
    volatile boolean firstTrusted;
    /** 收到过手机握手之后的消息：它一定读到了 HELLO_ACK。 */
    volatile boolean phoneHeard;
    private volatile String mode = Protocol.MODE_LOW_LATENCY;
    volatile long connectedAtUs;
    private volatile long bytesRead;

    private final Object ctlLock = new Object();
    private boolean wantReport;
    private boolean wantKeyframe;
    private String wantMode;
    private boolean wantCaps;
    private String wantView;
    /** 画面填充方式（手机端是权威，HELLO 和 VIEW 确认里带）。 */
    private volatile String fit = Protocol.FIT_CONTAIN;
    private long lastKeyframeRequestUs;

    private volatile boolean closed;
    private volatile EndReason endReason;
    /** 最近一次收到手机任何消息的时刻（A12 断流提示用）；会话开始时置为开始时刻。 */
    private volatile long lastRecvUs;
    /** 第 60 节：手机最近一次说「电视上是黑的」的时刻（Protocol.nowUs），0 = 没说或已经收起。播放页按节拍来看，不逐条通知。 */
    private volatile long blackTipUs;
    /** 第 60 节：从哪一刻起一直说黑着（中间没说过收起），算「最多写多久」用。先于 {@link #blackTipUs} 写，后于它读。 */
    private volatile long blackTipSinceUs;
    /** 电视发的 BYE 已经写出（没有异常）。 */
    private volatile boolean byeWritten;
    /** 首帧已显示（A11），每个会话只通知一次。 */
    private final java.util.concurrent.atomic.AtomicBoolean firstFrame = new java.util.concurrent.atomic.AtomicBoolean();
    /** 同一台手机断线重连成的新会话（A10 判定，MirrorHub.activate 在启动前设置）。 */
    volatile boolean reconnect;
    /** 收到过 AUDIO_FORMAT。 */
    private volatile boolean audioFormatSeen;
    /** A28 c：首帧之后才第一次收到 AUDIO_FORMAT——手机中途打开了声音（只是候选，真的出声才提示，检视 M3）。 */
    private volatile boolean audioJoinCandidate;
    /** A28 c：中途接上的声音真的开始播放的时刻（Protocol.nowUs），0 = 没有；播放页取走一次。 */
    private final java.util.concurrent.atomic.AtomicLong audioJoinedAtUs = new java.util.concurrent.atomic.AtomicLong();
    /** 关闭后管线全部停完（清理线程结束）时计数归零；替换会话时新会话等它（Q1）。 */
    private final CountDownLatch stopped = new CountDownLatch(1);
    private Thread readThread;
    private Thread controlThread;
    /** admit 时被这个新会话替换的旧会话（activate 时关掉它），只在握手线程里用。 */
    volatile Session replacing;
    /** 退回时最多先等旧视频层管线释放播放器多久，再让播放页换 SurfaceView（R3）。 */
    private static final long FALLBACK_OLD_STOP_WAIT_MS = 500;

    Session(Socket socket) {
        // 缺省按硬件能力选管线；debug.mirror.vo=0/1 强制。每个连接读一次
        this(socket, useVideoLayer(VideoPipeline.sysProp("debug.mirror.vo"), HiVoVideoPipeline.availableOnThisDevice()));
    }

    /** vo：这个连接用视频层管线（true）还是 MediaCodec 管线（false）。测试可以直接指定。 */
    Session(Socket socket, boolean vo) {
        synchronized (Session.class) {
            id = nextId++;
        }
        this.socket = socket;
        this.remoteIp = socket.getInetAddress().getHostAddress();
        this.remote = remoteIp + ":" + socket.getPort();
        try {
            String allow = VideoPipeline.sysProp("debug.mirror.av_ll_allow_ms").trim();
            if (!allow.isEmpty()) llAvAllowUs = Long.parseLong(allow) * 1000L;
        } catch (NumberFormatException ignored) {
        }
        if (vo) {
            boolean lowDelay = !"0".equals(VideoPipeline.sysProp("debug.mirror.vo_lowdelay").trim());
            hiVo = new HiVoVideoPipeline(this, stats, clock, lowDelay, llAvAllowUs);
            video = hiVo;
            Log.i(TAG, "#" + id + " 使用视频层管线 low delay=" + (lowDelay ? "开" : "关"));
        } else {
            hiVo = null;
            video = new VideoPipeline(this, stats, clock);
            Log.i(TAG, "#" + id + " 使用 MediaCodec 管线（sdk=" + android.os.Build.VERSION.SDK_INT
                    + " debug.mirror.vo=" + VideoPipeline.sysProp("debug.mirror.vo").trim() + "）");
        }
        this.audio = new AudioPipeline(this, stats, clock, MirrorHub.filesDir());
        stats.setFirstShownListener(new Runnable() {
            @Override
            public void run() {
                onFirstFrameShown();
            }
        });
    }

    /**
     * 这个连接用不用视频层管线。debug.mirror.vo=0 强制 MediaCodec，=1 强制视频层（诊断用），
     * 其余（缺省、空、别的值）看这台电视有没有海思视频层：没有就直接用 MediaCodec。
     * 不能先试再退：没有视频层的电视要等 5 秒才判定失败，每次投屏都会先黑 5 秒。
     */
    static boolean useVideoLayer(String voProp, boolean voAvailable) {
        String p = voProp == null ? "" : voProp.trim();
        if ("0".equals(p)) return false;
        if ("1".equals(p)) return true;
        return voAvailable;
    }

    /** 两条管线第一次真正显示一帧（MediaCodec：releaseOutputBuffer(render=true)；视频层：/proc/msp 显示帧计数首次增加）。 */
    private void onFirstFrameShown() {
        if (!firstFrame.compareAndSet(false, true)) return;
        Log.i(TAG, "#" + id + " 首帧已显示（连上后 " + (Protocol.nowUs() - connectedAtUs) / 1000 + "ms）");
        MirrorHub.onFirstFrame(this);
    }

    /** A28 c：取走「中途接上了声音」的时刻（Protocol.nowUs；没有时为 0，只返回一次）。 */
    long takeAudioJoinedUs() {
        return audioJoinedAtUs.getAndSet(0);
    }

    /** 第 60 节：见 {@link #blackTipUs}。 */
    long blackTipUs() {
        return blackTipUs;
    }

    /** 第 60 节：见 {@link #blackTipSinceUs}。 */
    long blackTipSinceUs() {
        return blackTipSinceUs;
    }

    boolean firstFrameShown() {
        return firstFrame.get();
    }

    /** 最近一次收到手机消息的时刻（Protocol.nowUs 时钟）。 */
    long lastRecvUs() {
        return lastRecvUs;
    }

    String remote() {
        return remote;
    }

    String remoteIp() {
        return remoteIp;
    }

    String mode() {
        return mode;
    }

    boolean isClosed() {
        return closed;
    }

    /** 握手阶段的输入缓冲（P8：回了 need_confirm / busy 后看手机是否已在同一连接上发来 BYE）。 */
    private BufferedInputStream bufferedIn;
    /** P8：这条连接的第一条消息是 BYE，是来取消换手机请求的（没有 HELLO）。 */
    private boolean cancelRequest;
    /** 独立 P8 取 BYE 上的值，同连接撤回沿用 HELLO 的值。 */
    String waitId;
    boolean invalidWaitId;

    /** P8：这条连接是来取消换手机请求的（第一条消息是 BYE）。 */
    boolean isCancelRequest() {
        return cancelRequest;
    }

    /** 二维码配对连接的首条消息（DESIGN-qr-pairing §7.2）；不是时为 null。 */
    private Message pairQrFirst;

    /** 这条连接是二维码配对连接（首条消息是 PAIR_QR，没有 HELLO），握手后交给 {@link QrPairHub}。 */
    boolean isPairQr() {
        return pairQrFirst != null;
    }

    /**
     * 把这条二维码配对连接（socket、读写、首条消息）交给新的 {@link QrPairChannel}。之后这个 Session 不再用，
     * 也不进 {@link MirrorHub#admit}。
     */
    QrPairChannel newPairQrChannel(QrPairHub hub) {
        Message first = pairQrFirst;
        pairQrFirst = null;
        return new QrPairChannel(hub, socket, reader, writer, deadlineIn, first, "#" + id);
    }

    /**
     * P8：回了不接受的 HELLO_ACK 之后，手机已经在同一条连接上发来了 BYE（它在等 HELLO_ACK 时取消了请求）。
     * 只看已经到达的数据，不等。
     */
    boolean byeAlreadySent() {
        try {
            if (bufferedIn == null || bufferedIn.available() <= 0) return false;
            Message m = reader.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
            if (m == null || m.type != Protocol.BYE) return false;
            // 同一连接已由 HELLO 定位。老式 BYE 可省略轮次，显式给出的轮次必须合法且一致。
            KeyValues bye = m.kv();
            return !bye.has(Protocol.KEY_WAIT_ID) || waitId != null && waitId.equals(ProtocolFields.waitId(bye));
        } catch (IOException e) {
            return false;
        }
    }

    /** 握手（前导 + HELLO）的绝对截止时间。 */
    static final int HANDSHAKE_DEADLINE_MS = 5000;

    /** 同 {@link #readHello(boolean)}，不接受二维码配对连接（首条 PAIR_QR 按协议错误，同老电视）。 */
    void readHello() throws IOException {
        readHello(false);
    }

    /**
     * 前导 + HELLO。在接入线程里调用；失败时抛异常，调用方关 socket。之后调 acceptHello 或 rejectHello。
     * acceptPairQr=true 时首条 PAIR_QR 记下来（{@link #isPairQr}），由调用方交给 {@link QrPairHub}；
     * false（这台电视不能显示二维码）时和老电视一样按「第一条不是 HELLO」抛协议错误（DESIGN-qr-pairing §7.5）。
     */
    void readHello(boolean acceptPairQr) throws IOException {
        socket.setTcpNoDelay(true);
        // 握手总时长按绝对截止时间算（不是单次 read 超时）；HELLO 负载上限 4KB
        deadlineIn = new DeadlineInputStream(socket, socket.getInputStream(),
                System.currentTimeMillis() + HANDSHAKE_DEADLINE_MS);
        bufferedIn = new BufferedInputStream(deadlineIn, 64 * 1024);
        reader = new MessageReader(bufferedIn);
        writer = new MessageWriter(new BufferedOutputStream(socket.getOutputStream(), 8 * 1024));
        writer.writePreamble();
        reader.readPreamble();
        Message hello = reader.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
        if (hello != null && hello.type == Protocol.BYE) {
            // P8「取消请求」：手机取消 / 停止换手机请求时新开一条连接，第一条就是 BYE（带和 HELLO 相同的 id）
            KeyValues kv = hello.kv();
            deviceId = TrustStore.idOrNone(kv.get("id", ""));
            waitId = ProtocolFields.waitId(kv);
            invalidWaitId = waitId == null && kv.has(Protocol.KEY_WAIT_ID);
            cancelRequest = true;
            Log.i(TAG, "#" + id + " 取消请求 BYE " + TrustProof.redact(kv));
            return;
        }
        if (acceptPairQr && hello != null && hello.type == Protocol.PAIR_QR) {
            // 二维码配对：单独一条连接、首条就是 PAIR_QR。负载里有配对密码，日志只能用 PairQr.redact（不能照抄上面 BYE 的写法）
            pairQrFirst = hello;
            Log.i(TAG, "#" + id + " 二维码配对连接 " + PairQr.redact(hello.kv()));
            return;
        }
        // Message.toString 只有类型名、flags、pts、长度，不含负载（首条 PAIR_QR 时不会把密码写进日志）
        if (hello == null || hello.type != Protocol.HELLO) {
            throw new MessageReader.ProtocolException("第一条消息不是 HELLO: " + hello);
        }
        KeyValues kv = hello.kv();
        // 读完 HELLO 后的本地顺序。随后查信任、等接管槽位时，其他握手线程可能先进入策略。
        readOrder = HELLO_ORDER.incrementAndGet();
        // 令牌和信任证明不能进日志
        Log.i(TAG, "#" + id + " HELLO " + TrustProof.redact(kv));
        deviceId = TrustStore.idOrNone(kv.get("id", ""));
        senderName = kv.get("name", "");
        senderModel = kv.get("model", "");
        String m = kv.get("mode", Protocol.MODE_LOW_LATENCY);
        mode = Protocol.MODE_QUALITY.equals(m) ? Protocol.MODE_QUALITY : Protocol.MODE_LOW_LATENCY;
        fit = normalizeFit(kv.get("fit", Protocol.FIT_CONTAIN));
        proto = kv.getInt("proto", -1);
        waitId = ProtocolFields.waitId(kv);
        waitMs = ProtocolFields.waitMs(kv);
        waitLeftMs = ProtocolFields.waitLeftMs(kv);
        trustProof = TrustProof.read(kv);
        // 扫码添加电视：带着有效令牌的不用在电视上确认；等待页提示「扫码添加了这台电视」
        scannedToken = com.jinyule.mirror.proto.DiscoveryQr.qrToken(kv);
        scannedCode = DiscoveryScans.get().onHello(scannedToken, senderName,
                android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis());
    }

    /** 换手机判定用的请求（A6：带 HELLO 的 waitMs / waitLeftMs）。 */
    /** 扫过这台电视的码，而且这一刻还算数（读完 HELLO 以后电视上可能按了「忘掉」）。 */
    boolean scannedCodeStillValid() {
        return scannedCode && DiscoveryScans.get().valid(scannedToken, android.os.SystemClock.elapsedRealtime(),
                System.currentTimeMillis());
    }

    TakeoverPolicy.Request takeoverRequest() {
        return new TakeoverPolicy.Request(deviceId, senderName, remoteIp(), waitMs, waitLeftMs, waitId, readOrder);
    }

    /** HELLO 里的协议版本。 */
    int proto() {
        return proto;
    }

    /** HELLO_ACK 的公共字段：能力（含 P3 pipeline）、电视名（A33 不带前缀）、P6 tvId（可选）、P10 pairQr（能显示二维码时）、tvTip（第 60 节）。 */
    KeyValues ackFields(TvIdentity tv) {
        KeyValues kv = capabilities(hiVo != null)
                .put("proto", Protocol.VERSION)
                .put("name", tv.name)
                .put("screen", tv.screen)
                .put("decoders", tv.decoders);
        if (tv.pairQr) ProtocolFields.putPairQr(kv);
        TvTip.putSupport(kv);
        return ProtocolFields.putTvId(kv, tv.tvId);
    }

    /** 回 HELLO_ACK accepted=1，进入会话（读超时改成会话的 10 秒）。 */
    void acceptHello(TvIdentity tv, long maxBitrate) throws IOException {
        this.maxBitrate = maxBitrate;
        writer.write(Message.kv(Protocol.HELLO_ACK, TrustProof.putKey(ackFields(tv).put("accepted", 1), trustKey)));
        deadlineIn.disarm(READ_TIMEOUT_MS);
        connectedAtUs = Protocol.nowUs();
        lastRecvUs = connectedAtUs;
    }

    /** 回 HELLO_ACK accepted=0 reason=...（调用方随后关 socket）。 */
    void rejectHello(TvIdentity tv, long maxBitrate, String reason) throws IOException {
        this.maxBitrate = maxBitrate;
        writer.write(Message.kv(Protocol.HELLO_ACK, ackFields(tv).put("accepted", 0).put("reason", reason)));
    }

    /** 电视的播放功能卡住了，不接（第 58 节）。老手机原样显示那句话，新手机认 rejectCode。 */
    void rejectMediaStuck(TvIdentity tv, long maxBitrate) throws IOException {
        this.maxBitrate = maxBitrate;
        writer.write(Message.kv(Protocol.HELLO_ACK,
                ProtocolFields.putMediaStuck(ackFields(tv), TvText.TV_MEDIA_STUCK_REASON)));
    }

    /**
     * 按换手机判定结果回 HELLO_ACK accepted=0（调用方随后关 socket）。A26 / P4：每一个 denied 都带
     * denyScope + retryAfterMs。写出没有异常即视为送达（A15 据此清「空闲时也拒绝」标记）。
     */
    void rejectHello(TvIdentity tv, long maxBitrate, TakeoverPolicy.Decision d) throws IOException {
        this.maxBitrate = maxBitrate;
        KeyValues kv = ackFields(tv).put("accepted", 0).put("reason", d.reason);
        if (d.denied()) ProtocolFields.putDeny(kv, d.denyScope, d.retryAfterMs);
        if (d.firstVisit) TrustProof.putFirstVisit(kv, Protocol.REASON_BUSY.equals(d.reason), d.scanOnly);
        writer.write(Message.kv(Protocol.HELLO_ACK, kv));
    }

    /**
     * 启动管线和读/控制线程。和 {@link #close} 互斥：已关闭的会话不再启动（返回 false），
     * 启动过程中到来的 close 等启动完成后再清理，不会漏停。
     */
    synchronized boolean start(Surface surface) {
        if (endReason != null) return false;
        lastRecvUs = Protocol.nowUs();
        video.setSurface(surface);
        video.start();
        audio.start();
        readThread = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop();
            }
        }, "镜投-读#" + id);
        controlThread = new Thread(new Runnable() {
            @Override
            public void run() {
                controlLoop();
            }
        }, "镜投-控制#" + id);
        readThread.start();
        controlThread.start();
        return true;
    }

    /** 等关闭后的清理（停管线）完成，最多 ms 毫秒；返回是否已停完。 */
    boolean awaitStopped(long ms) {
        try {
            return stopped.await(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // ---------------- Host 回调 ----------------

    /** 音频管线第一次真正写出声音（播放线程）。中途接上的声音这时才提示（A28 c，T38）。 */
    @Override
    public void onAudioPlaying() {
        if (!audioJoinCandidate || closed) return;
        Log.i(TAG, "#" + id + " 会话中途接上了手机的声音");
        audioJoinedAtUs.set(Protocol.nowUs());
        MirrorHub.notifyChanged();
    }

    @Override
    public boolean isQualityMode() {
        return Protocol.MODE_QUALITY.equals(mode);
    }

    /**
     * 能力字段（HELLO_ACK / CAPS 共用）：maxFps/maxSize（兼容旧发送端）+ 分模式的 maxFps.&lt;mode&gt;/maxSize.&lt;mode&gt;。
     * 视频层管线两种模式都是 60fps/1920x1080；MediaCodec 管线都是 30fps/1920x1080。另带 pipeline=vo|codec（P3）。
     */
    private KeyValues capabilities(boolean videoLayer) {
        int fps = videoLayer ? VO_MAX_FPS : MAX_FPS;
        String size = videoLayer ? VO_MAX_SIZE : MAX_SIZE;
        KeyValues kv = new KeyValues()
                .put("maxBitrate", maxBitrate)
                .put("maxFps", fps)
                .put("maxSize", size)
                .put("maxFps." + Protocol.MODE_LOW_LATENCY, fps)
                .put("maxSize." + Protocol.MODE_LOW_LATENCY, size)
                .put("maxFps." + Protocol.MODE_QUALITY, fps)
                .put("maxSize." + Protocol.MODE_QUALITY, size);
        // A13 / P3：显式写当前管线，手机据此判断「电视改用了兼容播放」
        return ProtocolFields.putPipeline(kv, videoLayer ? Protocol.PIPELINE_VO : Protocol.PIPELINE_CODEC);
    }

    @Override
    public boolean audioIsMasterClock() {
        return hiVo == null && isQualityMode();
    }

    boolean fellBack() {
        return fellBack;
    }

    String fallbackReason() {
        return fallbackReason;
    }

    /**
     * 视频层管线报告失败：整体换成 MediaCodec 管线，发 CAPS（30fps/1920x1080）让手机重建编码器。
     * 同一会话只退一次，之后保持到会话结束。可在任意线程调用。
     */
    @Override
    public void onVideoLayerFailed(final String reason) {
        synchronized (this) {
            if (fellBack || closed || hiVo == null) return;
            fellBack = true;
            fallbackReason = reason;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                doFallback(reason);
            }
        }, "镜投-退回#" + id).start();
    }

    private void doFallback(String reason) {
        Log.w(TAG, "#" + id + " 视频层管线失败（" + reason + "），退回 MediaCodec 管线并发 CAPS");
        final HiVoVideoPipeline old = hiVo;
        VideoPipeline mc = new VideoPipeline(this, stats, clock);
        mc.start();
        // 先用当前码流接上（手机重建编码器前也能出画面），再切换引用
        KeyValues f = lastVideoFormat;
        Message csd = lastCodecConfig;
        if (f != null) mc.onFormat(f);
        if (csd != null) mc.enqueue(csd);
        // R1：和 close() 互斥地换引用。会话已在关闭时，清理线程拿到的是旧管线，新管线只能由这里停
        boolean closedMeanwhile;
        synchronized (this) {
            closedMeanwhile = endReason != null;
            if (!closedMeanwhile) {
                video = mc;
                hiVo = null;
            }
        }
        if (closedMeanwhile) {
            Log.i(TAG, "#" + id + " 退回过程中会话已关闭，停掉刚建的 MediaCodec 管线");
            mc.stop();
            return;
        }
        stats.voFallbacks.incrementAndGet();
        synchronized (ctlLock) {
            wantCaps = true;
            ctlLock.notifyAll();
        }
        requestKeyframe("退回 MediaCodec");
        // R3：旧管线释放 MediaPlayer 可能挂住（mediaserver），不能等它停完才换 Surface。
        // 正常情况下释放约 0.3 秒，先等它最多 0.5 秒（避免旧播放器还绑着时 Surface 被销毁），然后不管停没停完都让播放页换 SurfaceView
        Thread stopper = new Thread(new Runnable() {
            @Override
            public void run() {
                old.stop();
            }
        }, "镜投-停旧管线#" + id);
        stopper.start();
        try {
            stopper.join(FALLBACK_OLD_STOP_WAIT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (stopper.isAlive()) Log.w(TAG, "#" + id + " 旧视频层管线 " + FALLBACK_OLD_STOP_WAIT_MS + "ms 内没停完，先换 Surface");
        MirrorHub.recreateSurface(this);
        MirrorHub.notifyChanged();
    }

    @Override
    public void requestKeyframe(String why) {
        synchronized (ctlLock) {
            long now = Protocol.nowUs();
            if (wantKeyframe || now - lastKeyframeRequestUs < KEYFRAME_REQUEST_INTERVAL_US) return;
            wantKeyframe = true;
            lastKeyframeRequestUs = now;
            Log.i(TAG, "#" + id + " 请求关键帧：" + why);
            ctlLock.notifyAll();
        }
    }

    @Override
    public void onVideoSize(int width, int height) {
        MirrorHub.onVideoSize(this, width, height);
    }

    @Override
    public void onNewPlayer() {
        MirrorHub.onNewPlayer(this);
    }

    /** 视频层的播放器还在用（没开始释放）；没走视频层时是 false。 */
    boolean videoLayerInUse() {
        VideoSink v = video;
        return v instanceof HiVoVideoPipeline && ((HiVoVideoPipeline) v).playerInUse();
    }

    /** 遥控器请求切换模式（目标由播放页按 A9 规则算出）：只发请求，等手机回 MODE 才真正切换。 */
    void requestMode(String target) {
        synchronized (ctlLock) {
            wantMode = target;
            ctlLock.notifyAll();
        }
        Log.i(TAG, "#" + id + " 请求切换模式 → " + target);
    }

    String fit() {
        return fit;
    }

    private static String normalizeFit(String f) {
        if (Protocol.FIT_COVER.equals(f) || Protocol.FIT_STRETCH.equals(f)) return f;
        return Protocol.FIT_CONTAIN;
    }

    /** 遥控器左右键请求画面填充方式（目标由播放页按 A8 规则算出）：只发请求，等手机回 VIEW 才算生效。 */
    void requestView(String target) {
        String f = normalizeFit(target);
        synchronized (ctlLock) {
            wantView = f;
            ctlLock.notifyAll();
        }
        Log.i(TAG, "#" + id + " 请求画面填充方式 → " + f);
    }

    // ---------------- 读线程 ----------------

    private void readLoop() {
        EndReason reason = EndReason.connectionError("对端断开");
        try {
            while (!closed) {
                Message m = reader.read();
                long now = Protocol.nowUs();
                bytesRead = reader.bytesRead();
                if (m == null) break;
                lastRecvUs = now;
                if (!phoneHeard) {
                    phoneHeard = true;
                    MirrorHub.onPhoneHeard(this);
                }
                switch (m.type) {
                    case Protocol.VIDEO_FORMAT:
                        lastVideoFormat = m.kv();
                        video.onFormat(lastVideoFormat);
                        break;
                    case Protocol.VIDEO_DATA:
                        if (m.hasFlag(Protocol.FLAG_CODEC_CONFIG)) lastCodecConfig = m;
                        if (!m.hasFlag(Protocol.FLAG_CODEC_CONFIG)) {
                            stats.videoFrames.incrementAndGet();
                            stats.lastVideoPts = m.ptsUs;
                            clock.onVideoArrival(m.ptsUs, now);
                            stats.onVideoArrival(now);
                        }
                        stats.videoBytes.addAndGet(m.length);
                        if (m.hasFlag(Protocol.FLAG_KEY_FRAME)) {
                            stats.keyFrames.incrementAndGet();
                            synchronized (ctlLock) {
                                wantReport = true;
                                ctlLock.notifyAll();
                            }
                        }
                        video.enqueue(m);
                        break;
                    case Protocol.AUDIO_FORMAT:
                        audio.onFormat(m.kv());
                        if (!audioFormatSeen) {
                            audioFormatSeen = true;
                            // A28 c：会话已经出过画面才收到第一份音频格式 = 手机中途打开了声音；
                            // 只记候选，电视真的放出第一块声音时才提示（检视 M3：手机挂接采集失败、电视建轨失败都不该提示）
                            if (firstFrameShown()) {
                                Log.i(TAG, "#" + id + " 会话中途收到音频格式，等第一块声音播放");
                                audioJoinCandidate = true;
                            }
                        }
                        break;
                    case Protocol.AUDIO_DATA:
                        audio.enqueue(m);
                        break;
                    case Protocol.PING:
                        writer.write(ClockSync.makePong(m.ptsUs, now, Protocol.nowUs()));
                        break;
                    case Protocol.PONG: {
                        long[] t = ClockSync.parsePong(m);
                        clock.addPong(m.ptsUs, t[0], t[1], now);
                        break;
                    }
                    case Protocol.MODE: {
                        String newMode = m.kv().get("mode", "");
                        if (Protocol.MODE_QUALITY.equals(newMode) || Protocol.MODE_LOW_LATENCY.equals(newMode)) {
                            if (!newMode.equals(mode)) Log.i(TAG, "#" + id + " 模式切换为 " + newMode);
                            mode = newMode;
                            MirrorHub.onModeConfirmed(this, newMode);
                            MirrorHub.notifyChanged();
                        }
                        break;
                    }
                    case Protocol.VIEW: {
                        String f = normalizeFit(m.kv().get("fit", ""));
                        Log.i(TAG, "#" + id + " 手机确认画面填充方式 " + f);
                        fit = f;
                        MirrorHub.onViewConfirmed(this, f);
                        break;
                    }
                    case Protocol.TV_TIP:
                        boolean black = TvTip.code(m) == TvTip.BLACK;
                        if (black && blackTipUs == 0) blackTipSinceUs = now;
                        blackTipUs = black ? now : 0;
                        break;
                    case Protocol.STATS:
                        stats.senderStats = m.kv();
                        break;
                    case Protocol.BYE:
                        reason = EndReason.peerBye(m.kv().get("reason", ""));
                        closed = true;
                        break;
                    default:
                        // HELLO 重复、未知类型：忽略
                        break;
                }
            }
        } catch (SocketTimeoutException e) {
            reason = EndReason.timeout(READ_TIMEOUT_MS / 1000);
        } catch (IOException e) {
            if (!closed) reason = EndReason.connectionError("连接出错：" + e.getMessage());
        } catch (RuntimeException e) {
            Log.e(TAG, "#" + id + " 读线程异常", e);
            reason = EndReason.internal("内部错误：" + e);
        } catch (OutOfMemoryError e) {
            // 只关这一条连接，不让进程崩溃（DESIGN 第 7 节）
            reason = EndReason.internal("内存不足");
        }
        close(reason, false);
    }

    // ---------------- 控制线程 ----------------

    private void controlLoop() {
        long nextPingUs = 0;
        int initialPings = 0;
        long nextReportUs = 0;
        int rateTicks = 0;
        try {
            while (!closed) {
                long now = Protocol.nowUs();
                boolean sendReport;
                boolean sendKey;
                String sendMode;
                boolean sendCaps;
                String sendView;
                synchronized (ctlLock) {
                    long waitUs = Math.min(nextPingUs, nextReportUs) - now;
                    if (waitUs > 0 && !wantReport && !wantKeyframe && wantMode == null && !wantCaps && wantView == null) {
                        ctlLock.wait(Math.max(1, waitUs / 1000L));
                        now = Protocol.nowUs();
                    }
                    sendReport = wantReport || now >= nextReportUs;
                    sendKey = wantKeyframe;
                    sendMode = wantMode;
                    sendCaps = wantCaps;
                    wantCaps = false;
                    sendView = wantView;
                    wantView = null;
                    wantReport = false;
                    wantKeyframe = false;
                    wantMode = null;
                }
                if (closed) break;
                if (now >= nextPingUs) {
                    writer.write(new Message(Protocol.PING, 0, Protocol.nowUs(), null));
                    initialPings++;
                    nextPingUs = now + (initialPings < 5 ? 50000L : 1000000L);
                }
                if (sendView != null) {
                    writer.write(Message.kv(Protocol.VIEW, new KeyValues().put("fit", sendView)));
                }
                if (sendCaps) {
                    KeyValues caps = capabilities(false);
                    Log.i(TAG, "#" + id + " 发 CAPS " + caps);
                    writer.write(Message.kv(Protocol.CAPS, caps));
                }
                if (sendKey) {
                    stats.keyframeRequests.incrementAndGet();
                    writer.write(Message.empty(Protocol.KEYFRAME_REQUEST));
                }
                if (sendMode != null) {
                    writer.write(Message.kv(Protocol.MODE, new KeyValues().put("mode", sendMode)));
                }
                if (sendReport) {
                    if (stats.updateRates(now)) {
                        adaptAvSync();
                        if (hiVo != null || ++rateTicks % 5 == 0) logStats();
                    }
                    clock.adapt(now, estimateDecodeUs());
                    writer.write(buildReport(now));
                    // 固定节拍，保证间隔不超过 100ms（落后太多时从现在重新起算）
                    nextReportUs = Math.max(nextReportUs + 100000L, now + 20000L);
                    if (nextReportUs > now + 100000L) nextReportUs = now + 100000L;
                }
            }
        } catch (InterruptedException ignored) {
        } catch (IOException e) {
            close(EndReason.connectionError("发送失败：" + e.getMessage()), false);
        } catch (RuntimeException e) {
            Log.e(TAG, "#" + id + " 控制线程异常", e);
            close(EndReason.internal("内部错误：" + e), false);
        } catch (OutOfMemoryError e) {
            close(EndReason.internal("内存不足"), false);
        }
    }

    /**
     * 解码耗时估计 = 管线深度（帧）× 当前输入帧间隔 + 15ms。
     * 海思的耗时按帧数而不是时间计：输入 30fps 约 140ms，输入降到 10fps 时可达 250–400ms。
     * 深度只在 low_latency 下能测准，没测过时按 4 帧；帧间隔上限 250ms（更低的帧率按丢帧/晚显示处理）。
     */
    private long estimateDecodeUs() {
        double depth = stats.decodeDepth > 0 ? stats.decodeDepth : DEFAULT_DECODE_DEPTH;
        long interval = Math.max(16000L, Math.min(stats.inputIntervalUs, 250000L));
        return (long) (depth * interval) + 15000L;
    }

    /** quality 下音画偏差超过这么多时视频延后一步跟上（平常每秒只跟一半，免得来回摆）。 */
    private static final long AV_FAST_FOLLOW_US = 100000L;

    /** low_latency 下允许音频比画面晚的量：超过才延后视频（视频延迟优先，偏差只压到这个值）。 */
    private static final long LL_AV_ALLOW_US = 60000L;

    /**
     * 音画对齐（每秒一次，视频层管线）：视频层 low delay 约 100ms，而音频受 AudioTrack 最小缓冲和 85ms HAL 周期限制，
     * 要 200ms 左右才不欠载。把视频延后写给播放器（{@link AvFollow}），让视频延迟跟上音频：
     * quality 目标偏差 0（实测控制在 ±15ms 内）；low_latency 只把偏差压到 {@link #LL_AV_ALLOW_US}（视频多等约 40ms），
     * 可用 debug.mirror.av_ll_allow_ms 调整（0 = 也完全对齐；很大 = 视频不延后）。
     */
    private void adaptAvSync() {
        HiVoVideoPipeline v = hiVo;
        if (v == null) {
            // MediaCodec 管线：音频是主时钟（quality）或视频尽快显示（low_latency），这里只记偏差
            stats.avOffsetMs = stats.latencyMs >= 0 && stats.audioLatencyMs > 0 ? stats.audioLatencyMs - (int) stats.latencyMs : Stats.AV_OFFSET_UNKNOWN;
            return;
        }
        if (stats.latencyMs < 0 || stats.audioLatencyMs <= 0) {
            stats.avOffsetMs = Stats.AV_OFFSET_UNKNOWN;
            return;
        }
        // 用音频目标延迟（稳定）而不是瞬时值；视频用 /proc/msp 测到的显示延迟（已含延后量）
        long audioUs = (audio.targetUs() + stats.audioErrMs * 1000L);
        long diff = audioUs - stats.latencyMs * 1000L; // >0：音频比画面晚
        avSame = v.follow().adapt(Protocol.nowUs(), audio.latencyForVideoUs(stats.audioErrMs * 1000L), stats.latencyMs * 1000L,
                isQualityMode());
        stats.avOffsetMs = (int) (diff / 1000L);
    }

    /**
     * 视频层管线下一次想要的视频延后量（还没套 {@link AvFollowCap} 的上限）：每秒跟上一半误差；quality 下偏差大
     * （声音晚到后慢慢追回期间，音频延迟一下高了几百毫秒）时一步跟上，不然要几秒才对齐。
     */
    static long nextAvPaceUs(long paceUs, long errUs, boolean quality) {
        long step = quality && Math.abs(errUs) > AV_FAST_FOLLOW_US ? errUs : errUs / 2;
        return paceUs + step;
    }

    /** 每 5 秒打一行统计日志，便于用 logcat 验证。 */
    private void logStats() {
        String audioLine = String.format(java.util.Locale.US,
                "音频块%d 整块丢%d（积压%d次） 微调删%d 插%d 跳变%d 重对齐%d 音频延迟%dms 目标%dms（加深%d） 偏差%dms 音画偏差%s 同刻%s 视频延后%dms"
                        + " 延后到顶%d次共%dms%s",
                stats.audioChunks.get(), stats.audioDropped.get(), stats.audioBacklogDrops.get(),
                stats.audioFramesDropped.get(), stats.audioFramesInserted.get(), stats.audioJumps.get(),
                stats.audioResyncs.get(),
                stats.audioLatencyMs, stats.audioTargetMs, stats.audioDeepMs, stats.audioErrMs,
                stats.avOffsetMs == Stats.AV_OFFSET_UNKNOWN ? "未知" : stats.avOffsetMs + "ms", avSame, hiVo == null ? 0 : hiVo.follow().paceUs() / 1000,
                stats.avCapEnters.get(), stats.avCapMs.get(), stats.avCapped ? "（正在顶）" : "");
        HiVoVideoPipeline v = hiVo;
        if (v != null) {
            Log.i(TAG, String.format(java.util.Locale.US,
                    "#%d 统计 模式=%s %dx%d 收%.1f 写出%.1f 显示%.1f fps 码率%.2fMbps 延迟%dms 输入间隔%dms RTT%.1fms 累计收%d 显%d 丢%d 队列%d "
                            + "关键帧请求%d | %s | %s",
                    id, mode, stats.videoWidth, stats.videoHeight, stats.recvFps, stats.decodeFps, stats.renderFps,
                    stats.recvBitrate / 1e6, stats.latencyMs, stats.inputIntervalUs / 1000, clock.bestRttUs() / 1000.0,
                    stats.videoFrames.get(), stats.rendered.get(), stats.dropped.get(), video.queueSize(),
                    stats.keyframeRequests.get(), audioLine, v.describe()));
            return;
        }
        Log.i(TAG, String.format(java.util.Locale.US,
                "#%d 统计 模式=%s %dx%d 收%.1f 解%.1f 显%.1f fps 码率%.2fMbps 延迟%dms 解码耗时%dms 深度%.1f帧 输入间隔%dms 缓冲%dms RTT%.1fms "
                        + "累计收%d 显%d 丢%d 队列%d+%d 关键帧请求%d 解码器重建%d | %s%s",
                id, mode, stats.videoWidth, stats.videoHeight, stats.recvFps, stats.decodeFps, stats.renderFps,
                stats.recvBitrate / 1e6, stats.latencyMs, stats.decodeDelayMs, stats.decodeDepth,
                stats.inputIntervalUs / 1000, clock.playoutDelayUs() / 1000,
                clock.bestRttUs() / 1000.0, stats.videoFrames.get(), stats.rendered.get(), stats.dropped.get(),
                video.queueSize(), video.inDecoder(),
                stats.keyframeRequests.get(), stats.decoderResets.get(), audioLine,
                fellBack ? " | 已退回 MediaCodec：" + fallbackReason : ""));
    }

    private Message buildReport(long now) {
        KeyValues kv = new KeyValues()
                .put("bytes", bytesRead)
                .put("lastVideoPts", stats.lastRenderedPts)
                .put("rendered", stats.rendered.get())
                .put("dropped", stats.dropped.get())
                .put("latencyMs", stats.latencyMs)
                .put("queue", video.queueSize() + video.inDecoder());
        return new Message(Protocol.RECV_REPORT, 0, now, kv.encode());
    }

    // ---------------- 结束 ----------------

    /** 电视主动关闭连接：reason 是 BYE reason（user / tv_exit / replaced / 其他文字）。可重复调用。 */
    void close(String reason, boolean sendBye) {
        close(EndReason.tvClose(reason), sendBye);
    }

    /** 关闭连接。sendBye 为 true 时先发 BYE（如被新连接替换、用户按返回）。可重复调用，以第一次的原因为准。 */
    void close(EndReason reason, boolean sendBye) {
        synchronized (this) {
            if (endReason != null) return;
            endReason = reason;
            closed = true;
        }
        Log.i(TAG, "#" + id + " 关闭：" + reason);
        if (sendBye && writer != null) {
            final String r = reason.byeReason != null ? reason.byeReason : reason.detail;
            // 在独立线程里发 BYE，避免调用方（可能是 UI 线程）被网络阻塞
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        writer.write(Message.kv(Protocol.BYE, new KeyValues().put("reason", r)));
                        byeWritten = true;
                    } catch (IOException ignored) {
                    }
                    closeSocket();
                }
            }, "镜投-BYE#" + id);
            t.start();
            try {
                t.join(300);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        closeSocket();
        synchronized (ctlLock) {
            ctlLock.notifyAll();
        }
        // 停管线放到后台，避免在 UI 线程上等解码器
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    video.stop();
                    audio.stop();
                } finally {
                    stopped.countDown();
                }
                MirrorHub.onSessionEnded(Session.this, endReason);
            }
        }, "镜投-清理#" + id).start();
    }

    /** 电视发的 BYE 是否已经写出（close 返回时最多等了 300ms）。 */
    boolean byeWritten() {
        return byeWritten;
    }

    /** HELLO 带了 waitMs / waitLeftMs（新手机，A6 / P1）。 */
    boolean hasWaitFields() {
        return waitMs != ProtocolFields.ABSENT || waitLeftMs != ProtocolFields.ABSENT;
    }

    /** 日志用的结束原因原文；还没结束时为 null。 */
    String closeReason() {
        EndReason r = endReason;
        return r == null ? null : r.detail;
    }

    /** 结构化的结束原因；还没结束时为 null。 */
    EndReason endReason() {
        return endReason;
    }

    private void closeSocket() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
