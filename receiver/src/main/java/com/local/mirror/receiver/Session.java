package com.local.mirror.receiver;

import android.util.Log;
import android.view.Surface;

import com.local.mirror.proto.ClockSync;
import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Message;
import com.local.mirror.proto.MessageReader;
import com.local.mirror.proto.MessageWriter;
import com.local.mirror.proto.Protocol;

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

    final int id;
    private final Socket socket;
    private final String remote;
    private MessageReader reader;
    private DeadlineInputStream deadlineIn;
    private MessageWriter writer;

    final Stats stats = new Stats();
    final PlayoutClock clock = new PlayoutClock();
    /** 当前视频管线：默认视频层，出错时整体换成 MediaCodec（同一会话内不再换回）。 */
    volatile VideoSink video;
    final AudioPipeline audio;
    /** 视频层管线；null 表示走 MediaCodec（debug.mirror.vo=0 或已退回）。 */
    volatile HiVoVideoPipeline hiVo;
    private volatile boolean fellBack;
    private volatile String fallbackReason = "";
    private long maxBitrate;
    // 最近一次 VIDEO_FORMAT / CODEC_CONFIG，退回时交给新管线，不必等手机重建编码器
    private volatile KeyValues lastVideoFormat;
    private volatile Message lastCodecConfig;
    /** quality 下视频延后多少写给视频层（对齐音频），控制线程每秒调整。 */
    private long avPaceUs;
    private long llAvAllowUs = LL_AV_ALLOW_US;

    /** HELLO 里手机的持久随机标识（缺失时为空串，按"不同设备"处理）。 */
    volatile String deviceId = "";
    private int proto = -1;
    volatile String senderName = "";
    volatile String senderModel = "";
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
    private volatile String closeReason;
    /** 关闭后管线全部停完（清理线程结束）时计数归零；替换会话时新会话等它（Q1）。 */
    private final CountDownLatch stopped = new CountDownLatch(1);
    private Thread readThread;
    private Thread controlThread;
    /** admit 时被这个新会话替换的旧会话（activate 时关掉它），只在握手线程里用。 */
    volatile Session replacing;
    /** 退回时最多先等旧视频层管线释放播放器多久，再让播放页换 SurfaceView（R3）。 */
    private static final long FALLBACK_OLD_STOP_WAIT_MS = 500;

    Session(Socket socket) {
        synchronized (Session.class) {
            id = nextId++;
        }
        this.socket = socket;
        this.remote = socket.getInetAddress().getHostAddress() + ":" + socket.getPort();
        // debug.mirror.vo=0：诊断用，强制走 MediaCodec；其余（缺省）走视频层管线。每个连接读一次
        boolean vo = !"0".equals(VideoPipeline.sysProp("debug.mirror.vo").trim());
        try {
            String allow = VideoPipeline.sysProp("debug.mirror.av_ll_allow_ms").trim();
            if (!allow.isEmpty()) llAvAllowUs = Long.parseLong(allow) * 1000L;
        } catch (NumberFormatException ignored) {
        }
        if (vo) {
            boolean lowDelay = !"0".equals(VideoPipeline.sysProp("debug.mirror.vo_lowdelay").trim());
            hiVo = new HiVoVideoPipeline(this, stats, clock, lowDelay);
            video = hiVo;
            Log.i(TAG, "#" + id + " 使用视频层管线 low delay=" + (lowDelay ? "开" : "关"));
        } else {
            hiVo = null;
            video = new VideoPipeline(this, stats, clock);
            Log.i(TAG, "#" + id + " debug.mirror.vo=0：使用 MediaCodec 管线");
        }
        this.audio = new AudioPipeline(this, stats, clock, MirrorHub.filesDir());
    }

    String remote() {
        return remote;
    }

    String remoteIp() {
        return socket.getInetAddress().getHostAddress();
    }

    String mode() {
        return mode;
    }

    boolean isClosed() {
        return closed;
    }

    /** 握手（前导 + HELLO）的绝对截止时间。 */
    static final int HANDSHAKE_DEADLINE_MS = 5000;

    /** 前导 + HELLO。在接入线程里调用；失败时抛异常，调用方关 socket。之后调 acceptHello 或 rejectHello。 */
    void readHello() throws IOException {
        socket.setTcpNoDelay(true);
        // 握手总时长按绝对截止时间算（不是单次 read 超时）；HELLO 负载上限 4KB
        deadlineIn = new DeadlineInputStream(socket, socket.getInputStream(),
                System.currentTimeMillis() + HANDSHAKE_DEADLINE_MS);
        reader = new MessageReader(new BufferedInputStream(deadlineIn, 64 * 1024));
        writer = new MessageWriter(new BufferedOutputStream(socket.getOutputStream(), 8 * 1024));
        writer.writePreamble();
        reader.readPreamble();
        Message hello = reader.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
        if (hello == null || hello.type != Protocol.HELLO) {
            throw new MessageReader.ProtocolException("第一条消息不是 HELLO: " + hello);
        }
        KeyValues kv = hello.kv();
        Log.i(TAG, "#" + id + " HELLO " + kv);
        deviceId = kv.get("id", "");
        senderName = kv.get("name", "");
        senderModel = kv.get("model", "");
        String m = kv.get("mode", Protocol.MODE_LOW_LATENCY);
        mode = Protocol.MODE_QUALITY.equals(m) ? Protocol.MODE_QUALITY : Protocol.MODE_LOW_LATENCY;
        fit = normalizeFit(kv.get("fit", Protocol.FIT_CONTAIN));
        proto = kv.getInt("proto", -1);
    }

    /** HELLO 里的协议版本。 */
    int proto() {
        return proto;
    }

    private KeyValues ackFields(String deviceName, String screen, String decoders) {
        return capabilities(hiVo != null)
                .put("proto", Protocol.VERSION)
                .put("name", deviceName)
                .put("screen", screen)
                .put("decoders", decoders);
    }

    /** 回 HELLO_ACK accepted=1，进入会话（读超时改成会话的 10 秒）。 */
    void acceptHello(String deviceName, String screen, String decoders, long maxBitrate) throws IOException {
        this.maxBitrate = maxBitrate;
        writer.write(Message.kv(Protocol.HELLO_ACK, ackFields(deviceName, screen, decoders).put("accepted", 1)));
        deadlineIn.disarm(READ_TIMEOUT_MS);
        connectedAtUs = Protocol.nowUs();
    }

    /** 回 HELLO_ACK accepted=0 reason=...（调用方随后关 socket）。 */
    void rejectHello(String deviceName, String screen, String decoders, long maxBitrate, String reason) throws IOException {
        this.maxBitrate = maxBitrate;
        writer.write(Message.kv(Protocol.HELLO_ACK,
                ackFields(deviceName, screen, decoders).put("accepted", 0).put("reason", reason)));
    }

    /**
     * 启动管线和读/控制线程。和 {@link #close} 互斥：已关闭的会话不再启动（返回 false），
     * 启动过程中到来的 close 等启动完成后再清理，不会漏停。
     */
    synchronized boolean start(Surface surface) {
        if (closeReason != null) return false;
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

    @Override
    public boolean isQualityMode() {
        return Protocol.MODE_QUALITY.equals(mode);
    }

    /**
     * 能力字段（HELLO_ACK / CAPS 共用）：maxFps/maxSize（兼容旧发送端）+ 分模式的 maxFps.&lt;mode&gt;/maxSize.&lt;mode&gt;。
     * 视频层管线两种模式都是 60fps/1920x1080；MediaCodec 管线都是 30fps/1920x1080。
     */
    private KeyValues capabilities(boolean videoLayer) {
        int fps = videoLayer ? VO_MAX_FPS : MAX_FPS;
        String size = videoLayer ? VO_MAX_SIZE : MAX_SIZE;
        return new KeyValues()
                .put("maxBitrate", maxBitrate)
                .put("maxFps", fps)
                .put("maxSize", size)
                .put("maxFps." + Protocol.MODE_LOW_LATENCY, fps)
                .put("maxSize." + Protocol.MODE_LOW_LATENCY, size)
                .put("maxFps." + Protocol.MODE_QUALITY, fps)
                .put("maxSize." + Protocol.MODE_QUALITY, size);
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
            closedMeanwhile = closeReason != null;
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
        avPaceUs = 0;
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

    /** 遥控器请求切换模式：只发请求，等手机回 MODE 才真正切换。 */
    void requestModeToggle() {
        String target = isQualityMode() ? Protocol.MODE_LOW_LATENCY : Protocol.MODE_QUALITY;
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

    /** 遥控器左右键：按 contain → cover → stretch 循环（左键反向），只发请求，等手机回 VIEW 才算生效。 */
    void requestViewCycle(boolean forward) {
        String[] order = {Protocol.FIT_CONTAIN, Protocol.FIT_COVER, Protocol.FIT_STRETCH};
        int i = 0;
        for (int k = 0; k < order.length; k++) if (order[k].equals(fit)) i = k;
        String target = order[(i + (forward ? 1 : order.length - 1)) % order.length];
        synchronized (ctlLock) {
            wantView = target;
            ctlLock.notifyAll();
        }
        Log.i(TAG, "#" + id + " 请求画面填充方式 → " + target);
    }

    // ---------------- 读线程 ----------------

    private void readLoop() {
        String reason = "对端断开";
        try {
            while (!closed) {
                Message m = reader.read();
                long now = Protocol.nowUs();
                bytesRead = reader.bytesRead();
                if (m == null) break;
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
                    case Protocol.STATS:
                        stats.senderStats = m.kv().toString();
                        break;
                    case Protocol.BYE:
                        reason = "对端结束：" + m.kv().get("reason", "");
                        closed = true;
                        break;
                    default:
                        // HELLO 重复、未知类型：忽略
                        break;
                }
            }
        } catch (SocketTimeoutException e) {
            reason = READ_TIMEOUT_MS / 1000 + " 秒没有收到数据";
        } catch (IOException e) {
            if (!closed) reason = "连接出错：" + e.getMessage();
        } catch (RuntimeException e) {
            Log.e(TAG, "#" + id + " 读线程异常", e);
            reason = "内部错误：" + e;
        } catch (OutOfMemoryError e) {
            // 只关这一条连接，不让进程崩溃（DESIGN 第 7 节）
            reason = "内存不足";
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
            close("发送失败：" + e.getMessage(), false);
        } catch (RuntimeException e) {
            Log.e(TAG, "#" + id + " 控制线程异常", e);
            close("内部错误：" + e, false);
        } catch (OutOfMemoryError e) {
            close("内存不足", false);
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

    /** low_latency 下允许音频比画面晚的量：超过才延后视频（视频延迟优先，偏差只压到这个值）。 */
    private static final long LL_AV_ALLOW_US = 60000L;

    /**
     * 音画对齐（每秒一次，视频层管线）：视频层 low delay 约 100ms，而音频受 AudioTrack 最小缓冲和 85ms HAL 周期限制，
     * 要 200ms 左右才不欠载。把视频延后写给播放器（vo_pace），让视频延迟跟上音频：
     * quality 目标偏差 0（实测控制在 ±15ms 内）；low_latency 只把偏差压到 {@link #LL_AV_ALLOW_US}（视频多等约 40ms），
     * 可用 debug.mirror.av_ll_allow_ms 调整（0 = 也完全对齐；很大 = 视频不延后）。
     */
    private void adaptAvSync() {
        HiVoVideoPipeline v = hiVo;
        if (v == null) {
            // MediaCodec 管线：音频是主时钟（quality）或视频尽快显示（low_latency），这里只记偏差
            stats.avOffsetMs = stats.latencyMs >= 0 && stats.audioLatencyMs > 0 ? stats.audioLatencyMs - (int) stats.latencyMs : 0;
            return;
        }
        if (stats.latencyMs < 0 || stats.audioLatencyMs <= 0) {
            stats.avOffsetMs = 0;
            return;
        }
        // 用音频目标延迟（稳定）而不是瞬时值；视频用 /proc/msp 测到的显示延迟（已含延后量）
        long audioUs = (audio.targetUs() + stats.audioErrMs * 1000L);
        long diff = audioUs - stats.latencyMs * 1000L; // >0：音频比画面晚
        long allow = isQualityMode() ? 0 : llAvAllowUs;
        long err = diff - allow;
        if (err > 10000L || (err < -10000L && avPaceUs > 0)) {
            avPaceUs = Math.max(0, Math.min(400000L, avPaceUs + err / 2));
            v.setPaceUs(avPaceUs);
        }
        stats.avOffsetMs = (int) (diff / 1000L);
    }

    /** 每 5 秒打一行统计日志，便于用 logcat 验证。 */
    private void logStats() {
        String audioLine = String.format(java.util.Locale.US,
                "音频块%d 整块丢%d（积压%d次） 微调删%d 插%d 跳变%d 音频延迟%dms 目标%dms 偏差%dms 音画偏差%dms 视频延后%dms",
                stats.audioChunks.get(), stats.audioDropped.get(), stats.audioBacklogDrops.get(),
                stats.audioFramesDropped.get(), stats.audioFramesInserted.get(), stats.audioJumps.get(),
                stats.audioLatencyMs, stats.audioTargetMs, stats.audioErrMs, stats.avOffsetMs, avPaceUs / 1000);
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

    /** 关闭连接。sendBye 为 true 时先发 BYE（如被新连接替换、用户按返回）。可重复调用。 */
    void close(String reason, boolean sendBye) {
        synchronized (this) {
            if (closeReason != null) return;
            closeReason = reason;
            closed = true;
        }
        Log.i(TAG, "#" + id + " 关闭：" + reason);
        if (sendBye && writer != null) {
            final String r = reason;
            // 在独立线程里发 BYE，避免调用方（可能是 UI 线程）被网络阻塞
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        writer.write(Message.kv(Protocol.BYE, new KeyValues().put("reason", r)));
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
                MirrorHub.onSessionEnded(Session.this, closeReason);
            }
        }, "镜投-清理#" + id).start();
    }

    String closeReason() {
        return closeReason;
    }

    private void closeSocket() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
