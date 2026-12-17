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
    /** 视频层管线（验证用）：60Hz。 */
    static final int VO_MAX_FPS = 60;
    /** 海思解码器实测：固定攒约 4 帧才出帧（30fps 时约 140ms）。 */
    private static final double DEFAULT_DECODE_DEPTH = 4.0;

    private static int nextId = 1;

    final int id;
    private final Socket socket;
    private final String remote;
    private MessageReader reader;
    private MessageWriter writer;

    final Stats stats = new Stats();
    final PlayoutClock clock = new PlayoutClock();
    final VideoSink video;
    final AudioPipeline audio;
    /** 视频层管线档位：0 = MediaCodec（默认），720 / 1080 = HiMediaPlayer 视频层。每个连接读一次 debug.mirror.vo。 */
    final int voLevel;
    final HiVoVideoPipeline hiVo;

    volatile String senderName = "";
    volatile String senderModel = "";
    private volatile String mode = Protocol.MODE_LOW_LATENCY;
    volatile long connectedAtUs;
    private volatile long bytesRead;

    private final Object ctlLock = new Object();
    private boolean wantReport;
    private boolean wantKeyframe;
    private String wantMode;
    private long lastKeyframeRequestUs;

    private volatile boolean closed;
    private volatile String closeReason;
    private Thread readThread;
    private Thread controlThread;

    Session(Socket socket) {
        synchronized (Session.class) {
            id = nextId++;
        }
        this.socket = socket;
        this.remote = socket.getInetAddress().getHostAddress() + ":" + socket.getPort();
        int vo = 0;
        try {
            vo = Integer.parseInt(VideoPipeline.sysProp("debug.mirror.vo").trim());
        } catch (NumberFormatException ignored) {
        }
        voLevel = vo == 720 || vo == 1080 ? vo : 0;
        if (voLevel != 0) {
            boolean lowDelay = !"0".equals(VideoPipeline.sysProp("debug.mirror.vo_lowdelay").trim());
            hiVo = new HiVoVideoPipeline(this, stats, clock, lowDelay);
            video = hiVo;
            Log.i(TAG, "#" + id + " 使用视频层管线 " + voLevel + " low delay=" + (lowDelay ? "开" : "关"));
        } else {
            hiVo = null;
            video = new VideoPipeline(this, stats, clock);
        }
        this.audio = new AudioPipeline(this, stats, clock);
    }

    String remote() {
        return remote;
    }

    String mode() {
        return mode;
    }

    boolean isClosed() {
        return closed;
    }

    /** 前导 + HELLO/HELLO_ACK。在接入线程里调用；失败时抛异常，调用方关 socket。 */
    void handshake(String deviceName, String screen, String decoders, long maxBitrate) throws IOException {
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(5000);
        reader = new MessageReader(new BufferedInputStream(socket.getInputStream(), 64 * 1024));
        writer = new MessageWriter(new BufferedOutputStream(socket.getOutputStream(), 8 * 1024));
        writer.writePreamble();
        reader.readPreamble();
        Message hello = reader.read();
        if (hello == null || hello.type != Protocol.HELLO) {
            throw new MessageReader.ProtocolException("第一条消息不是 HELLO: " + hello);
        }
        KeyValues kv = hello.kv();
        Log.i(TAG, "#" + id + " HELLO " + kv);
        senderName = kv.get("name", "");
        senderModel = kv.get("model", "");
        String m = kv.get("mode", Protocol.MODE_LOW_LATENCY);
        mode = Protocol.MODE_QUALITY.equals(m) ? Protocol.MODE_QUALITY : Protocol.MODE_LOW_LATENCY;
        int proto = kv.getInt("proto", -1);
        KeyValues ack = new KeyValues()
                .put("proto", Protocol.VERSION)
                .put("name", deviceName)
                .put("screen", screen)
                .put("decoders", decoders)
                .put("maxBitrate", maxBitrate)
                .put("maxFps", voLevel != 0 ? VO_MAX_FPS : MAX_FPS)
                .put("maxSize", voMaxSize());
        if (proto != Protocol.VERSION) {
            ack.put("accepted", 0).put("reason", "协议版本不支持: " + proto);
            writer.write(Message.kv(Protocol.HELLO_ACK, ack));
            throw new MessageReader.ProtocolException("协议版本不符 " + proto);
        }
        ack.put("accepted", 1);
        writer.write(Message.kv(Protocol.HELLO_ACK, ack));
        socket.setSoTimeout(READ_TIMEOUT_MS);
        connectedAtUs = Protocol.nowUs();
    }

    void start(Surface surface) {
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
    }

    // ---------------- Host 回调 ----------------

    @Override
    public boolean isQualityMode() {
        return Protocol.MODE_QUALITY.equals(mode);
    }

    /** 视频层管线的编码分辨率上限；debug.mirror.vo_maxsize 可覆盖（验证不同的框，如 1920x720）。 */
    private String voMaxSize() {
        if (voLevel == 0) return MAX_SIZE;
        String o = VideoPipeline.sysProp("debug.mirror.vo_maxsize").trim();
        if (o.matches("\\d+x\\d+")) return o;
        return voLevel == 720 ? "1280x720" : MAX_SIZE;
    }

    @Override
    public boolean audioQualityMode() {
        return hiVo == null && isQualityMode();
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
                        video.onFormat(m.kv());
                        break;
                    case Protocol.VIDEO_DATA:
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
                synchronized (ctlLock) {
                    long waitUs = Math.min(nextPingUs, nextReportUs) - now;
                    if (waitUs > 0 && !wantReport && !wantKeyframe && wantMode == null) {
                        ctlLock.wait(Math.max(1, waitUs / 1000L));
                        now = Protocol.nowUs();
                    }
                    sendReport = wantReport || now >= nextReportUs;
                    sendKey = wantKeyframe;
                    sendMode = wantMode;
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
                if (sendKey) {
                    stats.keyframeRequests.incrementAndGet();
                    writer.write(Message.empty(Protocol.KEYFRAME_REQUEST));
                }
                if (sendMode != null) {
                    writer.write(Message.kv(Protocol.MODE, new KeyValues().put("mode", sendMode)));
                }
                if (sendReport) {
                    if (stats.updateRates(now) && (hiVo != null || ++rateTicks % 5 == 0)) logStats();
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

    /** 每 5 秒打一行统计日志，便于用 logcat 验证。 */
    private void logStats() {
        if (hiVo != null) {
            Log.i(TAG, String.format(java.util.Locale.US,
                    "#%d 统计 %dx%d 收%.1f 写出%.1f 显示%.1f fps 码率%.2fMbps 延迟%dms 输入间隔%dms RTT%.1fms 累计收%d 显%d 丢%d 队列%d "
                            + "音频块%d 丢%d 音频延迟%dms 关键帧请求%d | %s",
                    id, stats.videoWidth, stats.videoHeight, stats.recvFps, stats.decodeFps, stats.renderFps,
                    stats.recvBitrate / 1e6, stats.latencyMs, stats.inputIntervalUs / 1000, clock.bestRttUs() / 1000.0,
                    stats.videoFrames.get(), stats.rendered.get(), stats.dropped.get(), video.queueSize(),
                    stats.audioChunks.get(), stats.audioDropped.get(), stats.audioLatencyMs,
                    stats.keyframeRequests.get(), hiVo.describe()));
            return;
        }
        Log.i(TAG, String.format(java.util.Locale.US,
                "#%d 统计 模式=%s %dx%d 收%.1f 解%.1f 显%.1f fps 码率%.2fMbps 延迟%dms 解码耗时%dms 深度%.1f帧 输入间隔%dms 缓冲%dms RTT%.1fms "
                        + "累计收%d 显%d 丢%d 队列%d+%d 音频块%d 丢%d 补静音%d 音频延迟%dms 播放头%d 关键帧请求%d 解码器重建%d",
                id, mode, stats.videoWidth, stats.videoHeight, stats.recvFps, stats.decodeFps, stats.renderFps,
                stats.recvBitrate / 1e6, stats.latencyMs, stats.decodeDelayMs, stats.decodeDepth,
                stats.inputIntervalUs / 1000, clock.playoutDelayUs() / 1000,
                clock.bestRttUs() / 1000.0, stats.videoFrames.get(), stats.rendered.get(), stats.dropped.get(),
                video.queueSize(), video.inDecoder(), stats.audioChunks.get(), stats.audioDropped.get(),
                stats.audioSilenceInserted.get(), stats.audioLatencyMs, stats.audioHeadFrames,
                stats.keyframeRequests.get(), stats.decoderResets.get()));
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
        }
        closed = true;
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
                video.stop();
                audio.stop();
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
