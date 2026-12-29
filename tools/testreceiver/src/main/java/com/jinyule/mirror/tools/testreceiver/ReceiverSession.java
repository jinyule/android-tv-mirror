package com.jinyule.mirror.tools.testreceiver;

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
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.Socket;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 一个手机连接：握手、收流落盘、定时 PING / RECV_REPORT、打印统计。 */
final class ReceiverSession implements Runnable {
    private final Options opt;
    private final Socket socket;
    private final int index;
    private final boolean firstConnection;
    private final ThrottledInputStream in;
    private final MessageWriter writer;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "recv-timer");
        t.setDaemon(true);
        return t;
    });
    private final long startUs = Protocol.nowUs();
    private volatile boolean closed;
    private volatile boolean manualThrottle;

    // ---- 时钟同步（只在定时线程和读线程里用，统一用 this 加锁） ----
    private final ClockSync clock = new ClockSync();
    private long bestRttEver = Long.MAX_VALUE;
    private long lastRttUs = -1;

    // ---- 统计（读线程写，定时线程读，统一用 this 加锁） ----
    private int secFrames, secKeyFrames, secAudioBlocks, secLatencyCount;
    private long secVideoBytes, secAudioBytes, secLatencySum, secLatencyMax;
    private int audioPeak;
    private long totalFrames, totalKeyFrames, totalAudioBlocks;
    private long lastVideoPts;
    // 帧间隔（按 pts）：每秒最小/最大间隔、过近（< 0.9 个标称帧间隔，30fps 为 30ms、60fps 为 15ms）的帧数，
    // 用来检查恒定帧率和重复帧是否抢在真实帧前面；另有整个连接的间隔分布，结束时打印
    private long secMinGapUs = Long.MAX_VALUE, secMaxGapUs;
    private int secCloseGaps;
    private long nominalGapUs = 33_333;
    private long secNonKeyBytes;
    private int secNonKeyFrames;
    /** 整个连接的帧间隔分布，桶上界（ms，最后一个桶是 ≥70ms）。 */
    private static final int[] GAP_BUCKETS_MS = {10, 15, 18, 25, 31, 35, 50, 70};
    private final long[] gapHistogram = new long[GAP_BUCKETS_MS.length + 1];
    private PrintStream frameLog;
    private long lastLatencyMs = -1;
    private KeyValues lastSenderStats;
    private String currentFormat = "-";
    private long keyRequestSentUs = -1;
    private long viewRequestSentUs = -1;
    private long modeRequestSentUs = -1;
    private String senderMode = "?";

    // ---- 落盘 ----
    private OutputStream videoOut;
    private File videoFile;
    private int videoFileSeq;
    private WavWriter wav;
    private int audioRate = 48000, audioChannels = 2;

    ReceiverSession(Options opt, Socket socket, int index, boolean firstConnection) throws IOException {
        this.opt = opt;
        this.socket = socket;
        this.index = index;
        this.firstConnection = firstConnection;
        socket.setTcpNoDelay(true);
        this.in = new ThrottledInputStream(socket.getInputStream());
        this.writer = new MessageWriter(new BufferedOutputStream(socket.getOutputStream(), 64 * 1024));
    }

    private static String fmtMs(long ms) {
        return ms == ProtocolFields.ABSENT ? "-" : String.format(java.util.Locale.ROOT, "%.1f 秒", ms / 1000.0);
    }

    boolean isClosed() {
        return closed;
    }

    @Override
    public void run() {
        String peer = socket.getRemoteSocketAddress().toString();
        log("新连接 #" + index + " 来自 " + peer);
        try {
            MessageReader reader = new MessageReader(new BufferedInputStream(in, 64 * 1024));
            writer.writePreamble();
            reader.readPreamble();
            Message hello = reader.read();
            if (hello == null || hello.type != Protocol.HELLO) {
                throw new IOException("第一条消息不是 HELLO: " + hello);
            }
            KeyValues hk = hello.kv();
            log("HELLO " + TrustProof.redact(hk));
            long waitMs = ProtocolFields.waitMs(hk);
            long waitLeftMs = ProtocolFields.waitLeftMs(hk);
            if (waitMs != ProtocolFields.ABSENT || waitLeftMs != ProtocolFields.ABSENT) {
                log("  手机已等 " + fmtMs(waitMs) + "，预算剩余 " + fmtMs(waitLeftMs)
                        + (ProtocolFields.isWaitAlmostOver(waitLeftMs) ? "（预算即将用完：真电视不弹提示）" : ""));
            }
            KeyValues ack = new KeyValues().put("proto", Protocol.VERSION).put("name", opt.name)
                    .put("screen", "1920x1080").put("decoders", "avc,hevc").put("maxBitrate", opt.maxBitrate)
                    .put("maxFps", opt.maxFps).put("maxSize", opt.maxSize);
            if (opt.pipeline != null) ProtocolFields.putPipeline(ack, opt.pipeline);
            ProtocolFields.putTvId(ack, opt.tvId);
            TvTip.putSupport(ack);
            for (java.util.Map.Entry<String, String> e : opt.caps.entrySet()) ack.put(e.getKey(), e.getValue());
            if (opt.rejectReason != null) {
                ack.put("accepted", 0).put("reason", opt.rejectReason);
                if (Protocol.REASON_DENIED.equals(opt.rejectReason) && !"none".equals(opt.denyScope)) {
                    // 原样写出（不经 putDeny 钳范围），便于测手机端对未知 / 非法值的容错
                    ack.put(Protocol.KEY_DENY_SCOPE, opt.denyScope).put(Protocol.KEY_RETRY_AFTER_MS, opt.retryAfterMs);
                }
                writer.write(Message.kv(Protocol.HELLO_ACK, ack));
                log("已拒绝连接: " + TrustProof.redact(ack));
                Thread.sleep(500);
                return;
            }
            ack.put("accepted", 1);
            writer.write(Message.kv(Protocol.HELLO_ACK, ack));
            log("HELLO_ACK " + TrustProof.redact(ack));
            senderMode = hello.kv().get("mode", "?");
            scheduleTimers();
            readLoop(reader);
        } catch (Exception e) {
            if (!closed) log("连接 #" + index + " 异常结束: " + e);
        } finally {
            close();
            log("连接 #" + index + " 结束，共 " + totalFrames + " 帧（关键帧 " + totalKeyFrames + "），音频 "
                    + totalAudioBlocks + " 块，读取 " + in.bytesRead() + " 字节");
            log("连接 #" + index + " 帧间隔分布（按 pts）：" + gapHistogramText());
        }
    }

    private synchronized String gapHistogramText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < gapHistogram.length; i++) {
            if (i > 0) sb.append("  ");
            if (i == 0) sb.append("<").append(GAP_BUCKETS_MS[0]);
            else if (i == GAP_BUCKETS_MS.length) sb.append("≥").append(GAP_BUCKETS_MS[i - 1]);
            else sb.append(GAP_BUCKETS_MS[i - 1]).append("~").append(GAP_BUCKETS_MS[i]);
            sb.append("ms:").append(gapHistogram[i]);
        }
        return sb.toString();
    }

    private void scheduleTimers() {
        // 开头连发 5 次 PING（间隔 50ms），之后每秒一次
        for (int i = 0; i < 5; i++) {
            timer.schedule(this::sendPing, i * 50L, TimeUnit.MILLISECONDS);
        }
        timer.scheduleAtFixedRate(this::sendPing, 1000, 1000, TimeUnit.MILLISECONDS);
        timer.scheduleAtFixedRate(this::sendReport, 100, 100, TimeUnit.MILLISECONDS);
        timer.scheduleAtFixedRate(this::printStats, 1000, 1000, TimeUnit.MILLISECONDS);
        if (opt.throttleMbps > 0) {
            timer.schedule(() -> {
                if (!manualThrottle) {
                    in.setRateMbps(opt.throttleMbps);
                    log(String.format(Locale.ROOT, "开始限速 %.2f Mbps", opt.throttleMbps));
                }
            }, (long) (opt.throttleFrom * 1000), TimeUnit.MILLISECONDS);
            if (opt.throttleTo > 0) {
                timer.schedule(() -> {
                    if (!manualThrottle) {
                        in.setRateMbps(0);
                        log("解除限速");
                    }
                }, (long) (opt.throttleTo * 1000), TimeUnit.MILLISECONDS);
            }
        }
        if (opt.sendMode != null) {
            timer.schedule(() -> requestMode(opt.sendMode), (long) (opt.sendModeAfter * 1000), TimeUnit.MILLISECONDS);
        }
        if (opt.sendCaps != null) {
            timer.schedule(() -> sendCaps(opt.sendCaps), (long) (opt.sendCapsAfter * 1000), TimeUnit.MILLISECONDS);
        }
        if (opt.sendView != null) {
            timer.schedule(() -> requestView(opt.sendView), (long) (opt.sendViewAfter * 1000), TimeUnit.MILLISECONDS);
        }
        if (opt.keyframeRequestAfter >= 0) {
            timer.schedule(this::requestKeyFrame, (long) (opt.keyframeRequestAfter * 1000), TimeUnit.MILLISECONDS);
        }
        if (opt.disconnectAfter > 0 && firstConnection) {
            timer.schedule(this::abortConnection, (long) (opt.disconnectAfter * 1000), TimeUnit.MILLISECONDS);
        }
    }

    private void readLoop(MessageReader reader) throws IOException {
        while (true) {
            Message m = reader.read();
            if (m == null) {
                log("对端关闭连接（EOF）");
                return;
            }
            long now = Protocol.nowUs();
            switch (m.type) {
                case Protocol.VIDEO_FORMAT: onVideoFormat(m); break;
                case Protocol.VIDEO_DATA: onVideoData(m, now); break;
                case Protocol.AUDIO_FORMAT: onAudioFormat(m); break;
                case Protocol.AUDIO_DATA: onAudioData(m); break;
                case Protocol.PING: {
                    long t2 = now;
                    safeWrite(ClockSync.makePong(m.ptsUs, t2, Protocol.nowUs()));
                    break;
                }
                case Protocol.PONG: onPong(m, now); break;
                case Protocol.MODE: {
                    String mode = m.kv().get("mode", "?");
                    synchronized (this) {
                        senderMode = mode;
                        String extra = modeRequestSentUs > 0
                                ? "（请求后 " + (now - modeRequestSentUs) / 1000 + "ms）" : "（发送端主动切换）";
                        modeRequestSentUs = -1;
                        log("发送端确认模式: " + mode + extra);
                    }
                    break;
                }
                case Protocol.VIEW:
                    synchronized (this) {
                        String extra = viewRequestSentUs > 0
                                ? "（请求后 " + (now - viewRequestSentUs) / 1000 + "ms）" : "（发送端主动修改）";
                        viewRequestSentUs = -1;
                        log("发送端确认画面填充: " + m.kv().get("fit", "?") + extra);
                    }
                    break;
                case Protocol.TV_TIP:
                    log("手机让电视" + (TvTip.code(m) == TvTip.BLACK ? "写上黑屏说明" : "收起说明"));
                    break;
                case Protocol.STATS:
                    synchronized (this) {
                        lastSenderStats = m.kv();
                    }
                    break;
                case Protocol.BYE:
                    String byeReason = m.kv().get("reason", "");
                    log("收到 BYE: " + byeReason
                            + (Protocol.BYE_SWITCHED.equals(byeReason) ? "（手机改投到另一台电视）" : ""));
                    return;
                default:
                    if (!opt.quiet) log("收到未处理消息 " + m);
            }
        }
    }

    private void onVideoFormat(Message m) throws IOException {
        KeyValues kv = m.kv();
        log("VIDEO_FORMAT " + kv);
        int w = kv.getInt("width", 0), h = kv.getInt("height", 0);
        synchronized (this) {
            currentFormat = w + "x" + h + "@" + kv.get("fps", "?") + " rot=" + kv.get("rotation", "?");
            int fps = kv.getInt("fps", 30);
            nominalGapUs = fps > 0 ? 1_000_000L / fps : 33_333;
        }
        if (videoOut != null) videoOut.close();
        opt.outDir.mkdirs();
        videoFileSeq++;
        videoFile = new File(opt.outDir, String.format(Locale.ROOT, "conn%d-v%d-%dx%d.h264", index, videoFileSeq, w, h));
        videoOut = new BufferedOutputStream(new FileOutputStream(videoFile), 256 * 1024);
        log("视频写入 " + videoFile.getPath());
        synchronized (this) {
            if (frameLog == null) {
                // 每帧一行：到达时刻(ms,本机单调钟) , pts(us,发送端) , 字节数 , 是否关键帧 , 采集→收齐延迟(ms，-1=时钟未同步)
                File f = new File(opt.outDir, "conn" + index + "-frames.csv");
                frameLog = new PrintStream(new BufferedOutputStream(new FileOutputStream(f), 64 * 1024), false, "UTF-8");
                frameLog.println("arrival_ms,pts_us,bytes,key,latency_ms");
            }
        }
    }

    private void onVideoData(Message m, long now) throws IOException {
        if (videoOut == null) {
            log("警告：VIDEO_FORMAT 之前收到 VIDEO_DATA，丢弃");
            return;
        }
        videoOut.write(m.payload, m.offset, m.length);
        if (m.hasFlag(Protocol.FLAG_CODEC_CONFIG)) {
            log("CODEC_CONFIG " + m.length + " 字节");
            videoOut.flush();
            return;
        }
        boolean key = m.hasFlag(Protocol.FLAG_KEY_FRAME);
        boolean sendReportNow = false;
        synchronized (this) {
            totalFrames++;
            secFrames++;
            if (lastVideoPts > 0 && m.ptsUs > lastVideoPts) {
                long gap = m.ptsUs - lastVideoPts;
                secMinGapUs = Math.min(secMinGapUs, gap);
                secMaxGapUs = Math.max(secMaxGapUs, gap);
                if (gap < nominalGapUs * 9 / 10) secCloseGaps++;
                int b = 0;
                while (b < GAP_BUCKETS_MS.length && gap >= GAP_BUCKETS_MS[b] * 1000L) b++;
                gapHistogram[b]++;
            }
            if (!key) {
                secNonKeyBytes += m.length;
                secNonKeyFrames++;
            }
            secVideoBytes += m.wireSize();
            lastVideoPts = m.ptsUs;
            long lat = -1;
            if (clock.hasEstimate()) {
                lat = (now - clock.remoteToLocal(m.ptsUs)) / 1000;
                lastLatencyMs = lat;
                secLatencySum += lat;
                secLatencyCount++;
                secLatencyMax = Math.max(secLatencyMax, lat);
            }
            if (frameLog != null) {
                frameLog.println(now / 1000 + "," + m.ptsUs + "," + m.length + "," + (key ? 1 : 0) + "," + lat);
            }
            if (key) {
                totalKeyFrames++;
                secKeyFrames++;
                sendReportNow = true;
                if (keyRequestSentUs > 0) {
                    log("关键帧到达（请求后 " + (now - keyRequestSentUs) / 1000 + "ms），大小 " + m.length + " 字节");
                    keyRequestSentUs = -1;
                }
            }
        }
        if (key) videoOut.flush();
        if (sendReportNow) sendReport();
    }

    private void onAudioFormat(Message m) throws IOException {
        KeyValues kv = m.kv();
        // P7：AUDIO_FORMAT 可能在连接中途才第一次出现（手机中途接上声音，A28 c）
        log("AUDIO_FORMAT " + kv + String.format(Locale.ROOT, "（连接后 %.1f 秒）", (Protocol.nowUs() - startUs) / 1e6));
        audioRate = kv.getInt("rate", 48000);
        audioChannels = kv.getInt("channels", 2);
        if (wav != null) wav.close();
        opt.outDir.mkdirs();
        File f = new File(opt.outDir, "conn" + index + "-audio.wav");
        // 同一连接内格式再次出现时追加序号，避免覆盖
        for (int i = 2; f.exists() && wav != null; i++) {
            f = new File(opt.outDir, "conn" + index + "-audio-" + i + ".wav");
        }
        wav = new WavWriter(f, audioRate, audioChannels);
        log("音频写入 " + f.getPath());
    }

    private void onAudioData(Message m) throws IOException {
        if (wav == null) return;
        wav.write(m.payload, m.offset, m.length);
        int peak = 0;
        for (int i = m.offset; i + 1 < m.offset + m.length; i += 2) {
            int s = (short) ((m.payload[i] & 0xFF) | (m.payload[i + 1] << 8));
            peak = Math.max(peak, Math.abs(s));
        }
        synchronized (this) {
            totalAudioBlocks++;
            secAudioBlocks++;
            secAudioBytes += m.wireSize();
            audioPeak = Math.max(audioPeak, peak);
        }
    }

    private synchronized void onPong(Message m, long t4) throws IOException {
        long[] t = ClockSync.parsePong(m);
        long t1 = m.ptsUs;
        long rtt = (t4 - t1) - (t[1] - t[0]);
        if (rtt < 0) return;
        lastRttUs = rtt;
        // 链路积压时 PONG 排在媒体数据后面，RTT 会很大；这种样本会把 offset 带偏，丢掉
        if (bestRttEver != Long.MAX_VALUE && rtt > Math.max(bestRttEver * 3, bestRttEver + 10_000)) return;
        bestRttEver = Math.min(bestRttEver, rtt);
        clock.addSample(t1, t[0], t[1], t4);
    }

    private void sendPing() {
        safeWrite(new Message(Protocol.PING, 0, Protocol.nowUs(), null));
    }

    private void sendReport() {
        KeyValues kv;
        synchronized (this) {
            kv = new KeyValues().put("bytes", in.bytesRead()).put("lastVideoPts", lastVideoPts)
                    .put("rendered", totalFrames).put("dropped", 0).put("latencyMs", lastLatencyMs).put("queue", 0);
        }
        Message r = new Message(Protocol.RECV_REPORT, 0, Protocol.nowUs(), kv.encode());
        safeWrite(r);
    }

    void requestKeyFrame() {
        synchronized (this) {
            keyRequestSentUs = Protocol.nowUs();
        }
        log("发送 KEYFRAME_REQUEST");
        safeWrite(Message.empty(Protocol.KEYFRAME_REQUEST));
    }

    /** 发 CAPS："k=v,k=v"，字段整体替换能力（DESIGN 第 5 节）。 */
    void sendCaps(String kvText) {
        KeyValues kv = new KeyValues();
        for (java.util.Map.Entry<String, String> e : Options.parseKv(kvText).entrySet()) kv.put(e.getKey(), e.getValue());
        log("发送 CAPS: " + kv);
        safeWrite(Message.kv(Protocol.CAPS, kv));
    }

    void requestView(String fit) {
        synchronized (this) {
            viewRequestSentUs = Protocol.nowUs();
        }
        log("发送 VIEW 请求: " + fit);
        safeWrite(Message.kv(Protocol.VIEW, new KeyValues().put("fit", fit)));
    }

    void requestMode(String mode) {
        synchronized (this) {
            modeRequestSentUs = Protocol.nowUs();
        }
        log("发送 MODE 请求: " + mode);
        safeWrite(Message.kv(Protocol.MODE, new KeyValues().put("mode", mode)));
    }

    void setThrottle(double mbps) {
        manualThrottle = true;
        in.setRateMbps(mbps);
        log(mbps > 0 ? String.format(Locale.ROOT, "限速 %.2f Mbps", mbps) : "解除限速");
    }

    /** 粗暴断开：不发 BYE，直接关 socket。 */
    void abortConnection() {
        log("模拟断线：直接关闭 socket（不发 BYE）");
        close();
    }

    void sendByeAndClose(String reason) {
        safeWrite(Message.kv(Protocol.BYE, new KeyValues().put("reason", reason)));
        close();
    }

    private void safeWrite(Message m) {
        if (closed) return;
        try {
            writer.write(m);
        } catch (IOException e) {
            if (!closed) log("写失败: " + e);
            close();
        }
    }

    private void printStats() {
        String line;
        synchronized (this) {
            long sec = (Protocol.nowUs() - startUs) / 1_000_000;
            double vMbps = secVideoBytes * 8 / 1e6;
            double aKbps = secAudioBytes * 8 / 1e3;
            String lat = secLatencyCount > 0
                    ? String.format(Locale.ROOT, "%d/%dms", secLatencySum / secLatencyCount, secLatencyMax) : "-";
            double peakDb = audioPeak > 0 ? 20 * Math.log10(audioPeak / 32768.0) : -99;
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.ROOT,
                    "[#%d %3ds] %s 模式=%s | 视频 %2d帧/s %5.2fMbps 关键帧+%d(共%d) 延迟均/最大 %s | 音频 %3d块/s %4.0fkbps 峰值%.0fdB | RTT %s",
                    index, sec, currentFormat, senderMode, secFrames, vMbps, secKeyFrames, totalKeyFrames, lat,
                    secAudioBlocks, aKbps, peakDb, lastRttUs >= 0 ? (lastRttUs / 1000) + "ms" : "-"));
            if (secFrames > 1 && secMaxGapUs > 0) {
                sb.append(String.format(Locale.ROOT, " | 帧间隔 %.0f~%.0fms 过近%d P帧均%dB",
                        secMinGapUs / 1000.0, secMaxGapUs / 1000.0, secCloseGaps,
                        secNonKeyFrames > 0 ? secNonKeyBytes / secNonKeyFrames : 0));
            }
            if (in.rateMbps() > 0) sb.append(String.format(Locale.ROOT, " | 限速 %.1fMbps", in.rateMbps()));
            if (lastSenderStats != null) {
                KeyValues s = lastSenderStats;
                sb.append(String.format(Locale.ROOT, " | 发送端: 目标%.2fMbps 实发%.2fMbps 在途%sms/%sKB 编码%sfps 丢帧%s 拥塞=%s",
                        s.getLong("bitrate", 0) / 1e6, s.getLong("sendBps", 0) / 1e6, s.get("netDelayMs", "?"),
                        s.getLong("inflightBytes", 0) / 1024, s.get("fps", "?"), s.get("encDropped", "?"),
                        s.get("congested", "?")));
            }
            line = sb.toString();
            secFrames = secKeyFrames = secAudioBlocks = secLatencyCount = 0;
            secMinGapUs = Long.MAX_VALUE;
            secMaxGapUs = 0;
            secCloseGaps = 0;
            secNonKeyBytes = 0;
            secNonKeyFrames = 0;
            secVideoBytes = secAudioBytes = secLatencySum = secLatencyMax = 0;
            audioPeak = 0;
        }
        log(line);
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        timer.shutdownNow();
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        try {
            if (videoOut != null) videoOut.close();
        } catch (IOException ignored) {
        }
        try {
            if (wav != null) wav.close();
        } catch (IOException ignored) {
        }
        if (frameLog != null) frameLog.close();
    }

    private static void log(String s) {
        Main.log(s);
    }
}
