package com.jinyule.mirror.receiver;

import android.media.MediaPlayer;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Parcel;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 海思视频层管线（默认管线；debug.mirror.vo=0 时改走 {@link VideoPipeline}，出错时由 {@link Session} 整体退回 MediaCodec）：
 * 收到的 Annex-B 帧 → {@link TsMuxer} 封成 MPEG-TS → 应用内本地 HTTP（只绑 127.0.0.1）→
 * MediaPlayer（URL 以 http://127.0.0.1 开头时创维固件把它交给 HiMediaPlayer）→ AVPLAY → VO 视频层。
 * 视频层是 60Hz，绕开 SurfaceFlinger 的 30Hz 合成。
 *
 * 线程：
 * - 封装线程：从队列取帧、封装、写给当前 HTTP 连接（没有连接或在等关键帧时丢帧）；
 * - HTTP 接入线程：接受 MediaPlayer 的连接；
 * - 播放器线程（HandlerThread）：MediaPlayer 的创建/释放/回调都在这里；
 * - 监控线程：每 250ms 读 /proc/msp/win*，得到真实送显帧数、重复帧数、正在显示的 PTS，
 *   算延迟，延迟持续超阈值时追帧、画面停住时重建播放器（HiPlayer 自己不追帧）；
 *   同时判定退回条件（DESIGN 第 7 节）：写给播放器卡住、创建后 5 秒未就绪、播放器线程卡死——
 *   这些都不依赖可能被 mediaserver 卡住的播放器线程。
 */
final class HiVoVideoPipeline implements VideoSink {
    private static final String TAG = "MirrorHiVo";
    private static final int QUEUE_CAPACITY = 240;
    /** 队列积压超过这个跨度就跳到最新关键帧（播放器不读数据时才会积压）。 */
    private static final long MAX_BACKLOG_US = 300000L;
    /** HiMediaPlayer 私有 invoke：set low delay（libhiplayer_adapter.so doInvoke 反汇编得到）。 */
    private static final int INVOKE_SET_LOW_DELAY = 0x14d4;
    private static final long MONITOR_INTERVAL_MS = 250;
    /** 管线延迟连续超阈值多久就追帧。 */
    private static final long CATCHUP_AFTER_US = 1500000L;
    /** 追帧/重建后至少等这么久才再判断。 */
    private static final long CATCHUP_COOLDOWN_US = 2000000L;
    /** 停送期间，离结束还剩这么久时提前请求关键帧（手机编码 + 网络约 50–100ms）。 */
    private static final long GAP_KEY_LEAD_US = 120000L;
    private static final long MAX_GAP_US = 500000L;
    /** 已经在送数据，但这么久显示 PTS 都没动：认为卡住，重建。 */
    private static final long FROZEN_US = 3000000L;

    private final VideoPipeline.Host host;
    private final Stats stats;
    private final PlayoutClock clock;
    private final boolean lowDelay;
    /** 管线延迟（已写出的最新 PTS − 正在显示的 PTS）超过它就追帧，0 = 不追。 */
    private final long maxPipeUs;
    /** 追帧的目标管线延迟。 */
    private final long targetPipeUs;
    /**
     * 均匀送帧（验证用，debug.mirror.vo_pace_ms，0 = 关）：按"发送端 pts 换算到本机 + 固定延迟"的时刻写给播放器，
     * 抹平网络到达抖动。low delay 下视频层帧到即显，到达不均匀会直接变成重复帧/丢帧。
     */
    private final AvFollow follow;
    /** 调试：debug.mirror.vo_fail=proc（假装读不到 /proc/msp）/ error（让播放器请求错误的 URL）。 */
    private final String debugFail;
    private volatile boolean failed;
    /** 本地 HTTP 的取流路径，每个管线随机（DESIGN 第 7 节：防止本机其他应用连上来顶掉播放器）。 */
    private final String streamPath;
    private static final int MAX_HTTP_HEAD = 8 * 1024;
    /**
     * 追帧方式：停送一段时间（让播放器把积压的帧放完），再从关键帧续上。
     * 不用重建播放器：普通模式下重建后又要经历一次起播的慢速阶段，延迟马上又涨回来。
     * 监控线程写、封装线程读。
     */
    private volatile long gapUntilUs;
    private final FrameQueue queue = new FrameQueue(QUEUE_CAPACITY);

    private volatile boolean running;
    private Thread muxThread;
    private Thread acceptThread;
    private Thread monitorThread;
    private HandlerThread playerThread;
    private Handler player;
    private ServerSocket server;
    private int port;

    // Surface / 格式：UI 线程、读线程写，播放器线程读
    private volatile Surface surface;
    private volatile int width;
    private volatile int height;
    private volatile boolean hevc;

    // 播放器线程独占
    private MediaPlayer mp;
    private int playerGen;
    private long playerCreatedMs;
    private int playerErrors;

    // 播放器线程写，封装线程/监控线程读
    private volatile MediaPlayer mpRef;
    /** 已绑上画面区域、开始准备、还没开始释放的播放器（{@link #playerInUse}）。 */
    private volatile MediaPlayer placed;
    /** 正在创建、还没就绪的播放器从何时开始创建（0 = 没有）；监控线程据此判定 5 秒未就绪。 */
    private volatile long createStartedUs;
    /** 投给播放器线程、还没执行的心跳是何时投的（0 = 没有）。 */
    private volatile long heartbeatPostedUs;
    /** 监控线程判定播放器线程卡死后置位：stop() 不再往它上面投任务等待。 */
    private volatile boolean playerStuck;

    // 当前 HTTP 连接（接入线程设置，封装线程使用）
    private final Object clientLock = new Object();
    private Client client;

    // 封装线程独占
    private byte[] csd;
    private TsMuxer muxer;
    /** 当前 TS 流的编码格式。 */
    private boolean muxHevc;
    private boolean needKey = true;
    private Client muxClient;
    private boolean gapKeyRequested;

    // 封装线程写、监控线程读
    /** 当前连接的 PTS 基准：TS 里的 PTS = (发送端 pts − baseUs) × 90 / 1000。 */
    private volatile long baseUs = Long.MIN_VALUE;
    private volatile long lastWrittenPtsUs = Long.MIN_VALUE;
    private volatile long lastWrittenAtUs;
    /** 正在进行的 write 是何时开始的（0 = 没在写）；监控线程据此判定播放器停止读数据。 */
    private volatile long writeBeganUs;

    // 监控结果
    volatile String winName = "";
    volatile long pipeLatencyMs = -1;
    volatile double repeatFps = -1;
    volatile long playerRebuilds;
    volatile String outRect = "";
    volatile String videoRect = "";
    volatile long prepareMs = -1;
    volatile long catchups;
    /** /proc/msp 读到无效 SrcPTS（0xffffffff）而跳过的监控拍数（O6）。 */
    volatile long invalidPtsSamples;
    /** 读线程：上一条视频数据到达的时刻（联调 O1 断流判定）。 */
    private long lastArrivalUs;
    /** 读线程写、监控线程读：最近一次断流恢复的时刻（0 = 没有）。 */
    private volatile long stallRecoveredAtUs;

    /** 这台电视有没有海思视频层。管线靠 /proc/msp 看显示进度，没有它（别的芯片的电视）就不能用。 */
    static boolean availableOnThisDevice() {
        return available(android.os.Build.VERSION.SDK_INT, VideoPipeline.sysProp("ro.hardware"),
                VideoPipeline.sysProp("ro.board.platform"), new File("/proc/msp").isDirectory());
    }

    /** API 21+ 只看 /proc/msp（海思媒体处理平台独有）；API 19/20 另外要求硬件属性也写着海思。 */
    static boolean available(int sdk, String hardware, String board, boolean msp) {
        if (!msp) return false;
        if (sdk >= 21) return true;
        return hisilicon(hardware) || hisilicon(board);
    }

    private static boolean hisilicon(String prop) {
        String p = prop == null ? "" : prop.trim().toLowerCase(Locale.US);
        return p.startsWith("hi") || p.contains("hisilicon");
    }

    private static final class Client {
        final Socket socket;
        final OutputStream out;
        volatile boolean dead;

        Client(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        void close() {
            dead = true;
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** 格式变化标记（与帧保持顺序）。 */
    private static final class Format {
        final int width;
        final int height;
        final boolean hevc;

        Format(int width, int height, boolean hevc) {
            this.width = width;
            this.height = height;
            this.hevc = hevc;
        }
    }

    HiVoVideoPipeline(VideoPipeline.Host host, Stats stats, PlayoutClock clock, boolean lowDelay, long llAvAllowUs) {
        this.host = host;
        this.stats = stats;
        this.clock = clock;
        this.lowDelay = lowDelay;
        long def = lowDelay ? 250 : 350;
        long v = parseLong(VideoPipeline.sysProp("debug.mirror.vo_maxlat"), def);
        this.maxPipeUs = v * 1000L;
        this.targetPipeUs = lowDelay ? 90000L : 150000L;
        this.follow = new AvFollow(clock, new AvFollowCap(stats, "视频层延后", AvFollowCap.VO_MAX_US),
                parseLong(VideoPipeline.sysProp("debug.mirror.vo_pace_ms"), 0) * 1000L, llAvAllowUs);
        this.debugFail = VideoPipeline.sysProp("debug.mirror.vo_fail").trim();
        if (!debugFail.isEmpty()) Log.w(TAG, "调试：模拟视频层失败 " + debugFail);
        byte[] rnd = new byte[8];
        new java.security.SecureRandom().nextBytes(rnd);
        StringBuilder sb = new StringBuilder("/live-");
        for (byte b : rnd) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        this.streamPath = sb.append(".ts").toString();
    }

    /**
     * 画面区域上绑着的播放器还在用，没开始释放。系统把它记在画面区域上，释放了也不清，排版时照样去调它；
     * 不能由我们清：系统排版时先判断再调用，读了两次，从别的线程清掉反而会让它调到空的。
     */
    boolean playerInUse() {
        return placed != null;
    }

    boolean lowDelay() {
        return lowDelay;
    }

    /** 每一帧延后多少写给播放器（音画对齐用，Session 每秒调一次 {@link AvFollow#adapt}）。 */
    AvFollow follow() {
        return follow;
    }

    /** 报告视频层失败，由 Session 退回 MediaCodec。只报一次。 */
    private void fail(String reason) {
        if (failed || !running) return;
        failed = true;
        Log.e(TAG, "视频层管线失败：" + reason);
        host.onVideoLayerFailed(reason);
    }

    // ---------------- 生命周期 ----------------

    @Override
    public void start() {
        running = true;
        try {
            server = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"));
            port = server.getLocalPort();
        } catch (IOException e) {
            Log.e(TAG, "本地 HTTP 服务启动失败", e);
        }
        Log.i(TAG, "视频层管线启动：本地 HTTP 127.0.0.1:" + port + " low delay=" + (lowDelay ? "开" : "关")
                + " 追帧阈值=" + maxPipeUs / 1000 + "ms 均匀送帧=" + follow.paceUs() / 1000 + "ms");
        playerThread = new HandlerThread("镜投-播放器", Process.THREAD_PRIORITY_DISPLAY);
        playerThread.start();
        player = new Handler(playerThread.getLooper());
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "镜投-本地HTTP");
        acceptThread.start();
        muxThread = new Thread(new Runnable() {
            @Override
            public void run() {
                muxLoop();
            }
        }, "镜投-TS封装");
        muxThread.start();
        monitorThread = new Thread(new Runnable() {
            @Override
            public void run() {
                monitorLoop();
            }
        }, "镜投-视频层监控");
        monitorThread.start();
        if (AvFollow.rawLog()) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    rawLoop();
                }
            }, "镜投-显示原始记录");
            t.start();
        }
        schedulePlayerRebuild("启动", 0);
    }

    @Override
    public void stop() {
        running = false;
        queue.wakeAll();
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        closeClient();
        if (playerStuck) {
            Log.w(TAG, "播放器线程已卡死，不再等它释放播放器");
        } else {
            runOnPlayerAndWait(new Runnable() {
                @Override
                public void run() {
                    releasePlayer();
                }
            });
        }
        if (playerThread != null) playerThread.quit();
        join(muxThread);
        join(acceptThread);
        if (monitorThread != null) monitorThread.interrupt();
        join(monitorThread);
        queue.clear();
    }

    @Override
    public void setSurface(Surface s) {
        surface = s;
        if (player == null) return;
        if (s == null) {
            // Surface 销毁前必须让播放器放手（播放器线程已卡死时等也没用）
            closeClient();
            if (playerStuck) return;
            runOnPlayerAndWait(new Runnable() {
                @Override
                public void run() {
                    releasePlayer();
                }
            });
        } else {
            schedulePlayerRebuild("Surface 就绪", 0);
        }
    }

    @Override
    public int queueSize() {
        return queue.size();
    }

    @Override
    public long inDecoder() {
        // 已写给播放器、还没显示的帧数 ≈ 管线延迟 / 帧间隔
        long lat = pipeLatencyMs;
        if (lat < 0) return 0;
        return Math.round(lat * 1000.0 / Math.max(8000L, stats.inputIntervalUs));
    }

    // ---------------- 读线程调用 ----------------

    @Override
    public void onFormat(KeyValues kv) {
        String codec = kv.get("codec", Protocol.CODEC_AVC);
        int w = kv.getInt("width", 0);
        int h = kv.getInt("height", 0);
        stats.videoWidth = w;
        stats.videoHeight = h;
        stats.codec = codec;
        stats.senderFps = kv.getInt("fps", -1);
        stats.senderBitrate = kv.getLong("bitrate", -1);
        Log.i(TAG, "VIDEO_FORMAT " + kv);
        offer(new Format(w, h, Protocol.CODEC_HEVC.equals(codec)));
        host.onVideoSize(w, h);
    }

    @Override
    public void enqueue(Message m) {
        long arrival = Protocol.nowUs();
        if (VoChecks.resumedAfterStall(lastArrivalUs, arrival)) {
            // 联调 O1：断流恢复，交给监控线程把追帧计数重新算
            Log.i(TAG, "视频数据中断 " + (arrival - lastArrivalUs) / 1000 + "ms 后恢复：之后 "
                    + VoChecks.STALL_EXCUSE_US / 1000000 + " 秒内的追帧不计入退回次数");
            stallRecoveredAtUs = arrival;
        }
        lastArrivalUs = arrival;
        if (!m.hasFlag(Protocol.FLAG_CODEC_CONFIG) && queue.videoSpanUs() > MAX_BACKLOG_US + follow.paceUs()) {
            int n = m.hasFlag(Protocol.FLAG_KEY_FRAME) ? queue.dropAllFrames() : queue.dropBeforeLastKeyFrame();
            if (n > 0) {
                stats.dropped.addAndGet(n);
                Log.w(TAG, "视频层管线积压，跳到最新关键帧，丢 " + n + " 帧");
            } else {
                host.requestKeyframe("视频层管线积压");
            }
        }
        offer(m);
    }

    private void offer(Object o) {
        if (queue.put(o)) return;
        int n = queue.dropAllFrames();
        stats.dropped.addAndGet(n);
        Log.w(TAG, "视频队列满，丢 " + n + " 帧");
        if (!queue.put(o)) Log.e(TAG, "视频队列仍然满");
        host.requestKeyframe("队列溢出");
    }

    // ---------------- 封装线程 ----------------

    private void muxLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        while (running) {
            Object item;
            try {
                item = queue.poll(20);
            } catch (InterruptedException e) {
                break;
            }
            if (item == null) continue;
            if (item instanceof Format) {
                Format f = (Format) item;
                boolean changed = f.width != width || f.height != height || f.hevc != hevc;
                width = f.width;
                height = f.height;
                hevc = f.hevc;
                csd = null;
                needKey = true;
                if (mpMissing()) {
                    schedulePlayerRebuild("视频格式 " + f.width + "x" + f.height, 0);
                } else if (changed) {
                    // 分辨率变化（如旋转）：不重建播放器，同一条 TS 流里换新的 SPS/PPS、从 IDR 继续
                    // （海思按数字电视流处理中途变分辨率）。实测重建时 MediaPlayer.reset() 会在 mediaserver 里挂住。
                    // 换编码格式（avc↔hevc）时 PMT 要变，只能重建。
                    if (f.hevc != muxHevc) {
                        closeClient();
                        schedulePlayerRebuild("编码格式变化", 0);
                    }
                    Log.i(TAG, "视频格式变为 " + f.width + "x" + f.height + "，同一播放器从关键帧继续");
                }
                continue;
            }
            Message m = (Message) item;
            if (m.hasFlag(Protocol.FLAG_CODEC_CONFIG)) {
                csd = m.payloadCopy();
                continue;
            }
            Client c;
            synchronized (clientLock) {
                c = client;
            }
            if (c != muxClient) {
                // 新的播放器连接：新的 TS 流，从关键帧开始，PTS 重新起算
                muxClient = c;
                muxer = c == null ? null : new TsMuxer(hevc);
                muxHevc = hevc;
                baseUs = Long.MIN_VALUE;
                needKey = true;
                if (c != null) host.requestKeyframe("播放器已连接");
            }
            boolean key = m.hasFlag(Protocol.FLAG_KEY_FRAME);
            long gapEnd = gapUntilUs;
            if (gapEnd != 0) {
                long now = Protocol.nowUs();
                if (!gapKeyRequested && now >= gapEnd - GAP_KEY_LEAD_US) {
                    gapKeyRequested = true;
                    host.requestKeyframe("视频层追帧");
                }
                if (!(key && gapKeyRequested) && now < gapEnd) {
                    stats.dropped.incrementAndGet();
                    continue;
                }
                // 停送结束：之后从关键帧续上
                gapUntilUs = 0;
                gapKeyRequested = false;
                needKey = true;
            }
            if (c == null || c.dead) {
                stats.dropped.incrementAndGet();
                needKey = true;
                continue;
            }
            if (needKey && !key) {
                stats.dropped.incrementAndGet();
                host.requestKeyframe("视频层等待关键帧");
                continue;
            }
            needKey = false;
            if (!waitForSound(m.ptsUs)) break;
            if (baseUs == Long.MIN_VALUE) baseUs = m.ptsUs;
            long pts90k = (m.ptsUs - baseUs) * 9 / 100;
            muxer.muxFrame(m.payload, m.offset, m.length, pts90k, key, csd);
            writeBeganUs = Protocol.nowUs();
            try {
                c.out.write(muxer.buffer(), 0, muxer.length());
                c.out.flush();
                stats.decoded.incrementAndGet(); // 视频层管线里"解码"计数 = 写给播放器的帧数
                lastWrittenPtsUs = m.ptsUs;
                lastWrittenAtUs = Protocol.nowUs();
            } catch (IOException e) {
                if (running) Log.w(TAG, "写给播放器失败：" + e.getMessage());
                stats.dropped.incrementAndGet();
                c.close();
                needKey = true;
            } finally {
                writeBeganUs = 0;
            }
        }
    }

    /** 等到该写这一帧的时候（{@link AvFollow}）。返回 false = 线程要退出。 */
    private boolean waitForSound(long ptsUs) {
        long since = Protocol.nowUs();
        long now = since;
        long wait;
        while (running && (wait = follow.waitUs(ptsUs, now, since, host.isQualityMode())) > 0) {
            try {
                Thread.sleep(wait / 1000L, (int) (wait % 1000L) * 1000);
            } catch (InterruptedException e) {
                return false;
            }
            now = Protocol.nowUs();
        }
        return true;
    }

    private boolean mpMissing() {
        return mpRef == null;
    }

    // ---------------- 本地 HTTP ----------------

    private void acceptLoop() {
        while (running && server != null) {
            Socket s;
            try {
                s = server.accept();
            } catch (IOException e) {
                if (running) Log.w(TAG, "本地 HTTP accept 出错：" + e.getMessage());
                return;
            }
            try {
                handleHttp(s);
            } catch (IOException e) {
                Log.w(TAG, "本地 HTTP 请求出错：" + e.getMessage());
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void handleHttp(Socket s) throws IOException {
        s.setSoTimeout(2000);
        String first = VoChecks.readRequestHead(new BufferedInputStream(s.getInputStream(), 1024), MAX_HTTP_HEAD);
        Log.i(TAG, "本地 HTTP 请求：" + first);
        OutputStream out = s.getOutputStream();
        if (!VoChecks.isStreamRequest(first, streamPath)) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes("ISO-8859-1"));
            s.close();
            return;
        }
        String head = "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\nCache-Control: no-cache\r\n\r\n";
        out.write(head.getBytes("ISO-8859-1"));
        out.flush();
        if (first.startsWith("HEAD")) {
            s.close();
            return;
        }
        s.setTcpNoDelay(true);
        s.setSoTimeout(0);
        Client c = new Client(s, out);
        Client old;
        synchronized (clientLock) {
            old = client;
            client = c;
        }
        if (old != null) old.close();
        queue.wakeAll();
    }

    private void closeClient() {
        Client old;
        synchronized (clientLock) {
            old = client;
            client = null;
        }
        if (old != null) old.close();
    }

    // ---------------- 播放器线程 ----------------

    private void schedulePlayerRebuild(final String why, long delayMs) {
        final Handler h = player;
        if (h == null) return;
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                rebuildPlayer(why);
            }
        }, delayMs);
    }

    private void rebuildPlayer(String why) {
        if (!running) return;
        releasePlayer();
        Surface s = surface;
        if (s == null || !s.isValid()) {
            Log.i(TAG, "没有 Surface，暂不创建播放器（" + why + "）");
            return;
        }
        if (width <= 0 || height <= 0) {
            Log.i(TAG, "还没收到 VIDEO_FORMAT，暂不创建播放器（" + why + "）");
            return;
        }
        final int gen = ++playerGen;
        prepareMs = -1;
        createStartedUs = Protocol.nowUs();
        final MediaPlayer p = new MediaPlayer();
        mp = p;
        mpRef = p;
        playerCreatedMs = SystemClock.uptimeMillis();
        final String url = "http://127.0.0.1:" + port + ("error".equals(debugFail) ? "/bad.ts" : streamPath);
        Log.i(TAG, "创建播放器 #" + gen + "（" + why + "）" + url + " " + width + "x" + height);
        try {
            p.setSurface(s);
            p.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mp1) {
                    if (gen != playerGen) return;
                    prepareMs = SystemClock.uptimeMillis() - playerCreatedMs;
                    createStartedUs = 0;
                    Log.i(TAG, "播放器 #" + gen + " 就绪，耗时 " + prepareMs + "ms");
                    if (lowDelay) invoke(mp1, INVOKE_SET_LOW_DELAY, 1);
                    mp1.start();
                }
            });
            p.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mp1, int what, int extra) {
                    Log.e(TAG, "播放器 #" + gen + " 出错 what=" + what + " extra=" + extra);
                    if (gen == playerGen) {
                        stats.decoderResets.incrementAndGet();
                        closeClient();
                        if (++playerErrors >= 2) {
                            fail("播放器连续出错 what=" + what + " extra=" + extra);
                        } else {
                            schedulePlayerRebuild("播放器出错", 500);
                        }
                    }
                    return true;
                }
            });
            p.setOnInfoListener(new MediaPlayer.OnInfoListener() {
                @Override
                public boolean onInfo(MediaPlayer mp1, int what, int extra) {
                    Log.i(TAG, "播放器 #" + gen + " info " + what + "," + extra);
                    return false;
                }
            });
            p.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp1) {
                    Log.w(TAG, "播放器 #" + gen + " 播放结束（数据流断开？）");
                    if (gen == playerGen && running) schedulePlayerRebuild("播放结束", 300);
                }
            });
            p.setDataSource(url);
            p.prepareAsync();
            // setSurface 不带位置：不说的话它按整个屏幕记着，以后真要铺满时以为没变，画面留在原来的框里
            placed = p;
            host.onNewPlayer();
            // 5 秒没就绪由监控线程判定（这里的调用本身可能卡在 mediaserver 里）
        } catch (Exception e) {
            Log.e(TAG, "创建播放器失败", e);
            releasePlayer();
            schedulePlayerRebuild("创建失败重试", 1000);
        }
    }

    private void releasePlayer() {
        playerGen++;
        createStartedUs = 0;
        placed = null;
        MediaPlayer p = mp;
        mp = null;
        mpRef = null;
        if (p == null) return;
        closeClient(); // 先断数据，避免 release 卡在读网络上
        // 在一次性线程里释放：实测 HiMediaPlayer 的 reset/release 偶尔在 mediaserver 里挂住，不能拖住播放器线程。
        // Surface 销毁时调用方最多等 1.5 秒（runOnPlayerAndWait），这里再等最多 1 秒。
        final MediaPlayer old = p;
        final CountDownLatch done = new CountDownLatch(1);
        final long t = SystemClock.uptimeMillis();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    old.release();
                } catch (Exception e) {
                    Log.w(TAG, "release 异常", e);
                }
                done.countDown();
                Log.i(TAG, "播放器已释放，耗时 " + (SystemClock.uptimeMillis() - t) + "ms");
            }
        }, "镜投-释放播放器").start();
        try {
            if (!done.await(1000, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "播放器 1 秒内没释放完，继续（释放线程留在后台）");
                fail("释放播放器时 mediaserver 挂住");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 反射调用 MediaPlayer 的隐藏接口 newRequest/invoke（API 21 无隐藏 API 限制）。 */
    private static void invoke(MediaPlayer p, int... args) {
        Parcel req = null;
        Parcel rep = Parcel.obtain();
        try {
            req = (Parcel) MediaPlayer.class.getMethod("newRequest").invoke(p);
            for (int a : args) req.writeInt(a);
            MediaPlayer.class.getMethod("invoke", Parcel.class, Parcel.class).invoke(p, req, rep);
            rep.setDataPosition(0);
            StringBuilder sb = new StringBuilder();
            while (rep.dataAvail() >= 4) sb.append(rep.readInt()).append(' ');
            Log.i(TAG, "invoke " + java.util.Arrays.toString(args) + " → [" + sb.toString().trim() + "]");
        } catch (Throwable e) {
            Log.w(TAG, "invoke " + java.util.Arrays.toString(args) + " 失败：" + e + " / " + e.getCause());
        } finally {
            if (req != null) req.recycle();
            rep.recycle();
        }
    }

    private void runOnPlayerAndWait(final Runnable r) {
        Handler h = player;
        if (h == null) return;
        if (Thread.currentThread() == playerThread) {
            r.run();
            return;
        }
        final CountDownLatch done = new CountDownLatch(1);
        h.postAtFrontOfQueue(new Runnable() {
            @Override
            public void run() {
                try {
                    r.run();
                } finally {
                    done.countDown();
                }
            }
        });
        try {
            if (!done.await(1500, TimeUnit.MILLISECONDS)) Log.w(TAG, "等待播放器释放超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------- 监控线程：/proc/msp/win* ----------------

    /** 调试（debug.mirror.av_raw）：每 100ms 记一次屏幕上正在显示的那一帧：现在的时刻、它的采集时刻（都是本机时钟，微秒）。 */
    private void rawLoop() {
        while (running) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                return;
            }
            String name = winName;
            long base = baseUs;
            long written = lastWrittenPtsUs;
            if (name.isEmpty() || base == Long.MIN_VALUE || written == Long.MIN_VALUE || !clock.hasOffset()) continue;
            String txt = readAll(new File("/proc/msp", name));
            long now = Protocol.nowUs();
            if (txt == null) continue;
            long disp = VoChecks.validDispPtsMs(hexField(txt, "SrcPTS/PTS"));
            if (disp < 0) continue;
            Log.i(AvFollow.RAW_TAG, "画 " + now + " " + clock.senderToLocal(written - VoChecks.pipeLatencyUs(written, base, disp)));
        }
    }

    private void monitorLoop() {
        long lastCfg = -1;
        long lastUnder = -1;
        long lastSampleUs = 0;
        long lastDispPtsMs = -1;
        long dispPtsChangedUs = Protocol.nowUs();
        long overSinceUs = 0;
        /** 上次追帧或重建的时刻（两者共用冷却期）。 */
        long lastActionUs = 0;
        long noWinSinceUs = 0;
        VoChecks.CatchupCounter catchupCounter = new VoChecks.CatchupCounter();
        long stallSeenUs = 0;
        double repEma = 0;
        String lastWin = "";
        while (running) {
            try {
                Thread.sleep(MONITOR_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
            long now = Protocol.nowUs();
            long recovered = stallRecoveredAtUs;
            if (recovered != stallSeenUs) {
                stallSeenUs = recovered;
                catchupCounter.onStallRecovered(recovered);
            }
            checkStuck(now);
            String txt = null;
            String name = "";
            File[] wins = "proc".equals(debugFail) ? null : new File("/proc/msp").listFiles();
            if (wins != null) {
                for (File w : wins) {
                    if (!w.getName().startsWith("win")) continue;
                    String t = readAll(w);
                    if (t == null || !"True".equals(field(t, "Enable"))) continue;
                    txt = t;
                    name = w.getName();
                    break;
                }
            }
            long base = baseUs;
            // 播放器已就绪、也在送数据，却一直读不到视频层窗口：无法监控（可能也没走视频层），退回
            if (txt == null && mpRef != null && prepareMs >= 0 && now - lastWrittenAtUs < 500000L) {
                if (noWinSinceUs == 0) noWinSinceUs = now;
                if (now - noWinSinceUs > 4000000L) fail("读不到 /proc/msp 视频层窗口");
            } else {
                noWinSinceUs = 0;
            }
            if (txt == null || base == Long.MIN_VALUE || mpRef == null) {
                winName = "";
                pipeLatencyMs = -1;
                repeatFps = -1;
                lastCfg = -1;
                overSinceUs = 0;
                dispPtsChangedUs = now;
                continue;
            }
            if (!name.equals(lastWin)) {
                lastWin = name;
                outRect = field(txt, "Out(X/Y/W/H)");
                Log.i(TAG, "视频层窗口 " + name + " Out=" + outRect + " Disp=" + field(txt, "Disp(X/Y/W/H)")
                        + " 帧=" + field(txt, "W/H(Aspect W:H)") + " 帧率=" + field(txt, "FrameRate"));
                lastCfg = -1;
            }
            winName = name;
            videoRect = field(txt, "Video(X/Y/W/H)");
            long cfg = num(txt, "Config");
            long under = num(txt, "Underload");
            long rawDispPtsMs = hexField(txt, "SrcPTS/PTS");
            long dispPtsMs = VoChecks.validDispPtsMs(rawDispPtsMs);
            if (dispPtsMs < 0 && rawDispPtsMs >= 0) {
                // O6：发送端卡顿后追帧那一秒间歇读到无效 SrcPTS，这一拍当作没有显示 PTS（不算延迟、不做追帧 / 停住判断）
                long n = ++invalidPtsSamples;
                if (n == 1 || n % 100 == 0) {
                    Log.w(TAG, "视频层 SrcPTS 无效（0x" + Long.toHexString(rawDispPtsMs) + "），跳过这一拍，累计 " + n + " 次");
                }
            }
            if (lastCfg >= 0 && cfg >= lastCfg && under >= lastUnder) {
                long dCfg = cfg - lastCfg;
                double dt = (now - lastSampleUs) / 1e6;
                stats.addShown(dCfg);
                double rep = (under - lastUnder) / dt;
                repEma = repEma == 0 ? rep : repEma + (rep - repEma) * 0.25;
                repeatFps = repEma;
            }
            lastCfg = cfg;
            lastUnder = under;
            lastSampleUs = now;
            if (dispPtsMs < 0) continue;
            if (dispPtsMs != lastDispPtsMs) {
                lastDispPtsMs = dispPtsMs;
                dispPtsChangedUs = now;
            }
            long written = lastWrittenPtsUs;
            if (written == Long.MIN_VALUE) continue;
            // 按 33 位 PTS 取模比较，长时间投屏 PTS 回绕后仍然正确
            long pipeUs = VoChecks.pipeLatencyUs(written, base, dispPtsMs);
            long dispSenderPts = written - pipeUs;
            long pipe = pipeUs / 1000L;
            pipeLatencyMs = pipe;
            stats.lastRenderedPts = dispSenderPts;
            if (clock.hasOffset()) {
                stats.onLatencySample(now - clock.senderToLocal(dispSenderPts));
                follow.shown(dispSenderPts, now);
            }
            // 追帧：管线延迟持续超阈值，或在送数据但画面停住 → 重建播放器
            if (gapUntilUs != 0) lastActionUs = now; // 冷却期从停送结束算起
            boolean cooling = now - lastActionUs < CATCHUP_COOLDOWN_US;
            if (maxPipeUs > 0 && pipe * 1000L > maxPipeUs) {
                if (overSinceUs == 0) overSinceUs = now;
            } else {
                overSinceUs = 0;
            }
            boolean feeding = now - lastWrittenAtUs < 500000L;
            if (!cooling && gapUntilUs == 0 && overSinceUs != 0 && now - overSinceUs > CATCHUP_AFTER_US) {
                // 单次最多停 500ms：测得的管线延迟在慢放阶段会偏大，停太久播放器会放空、再缓冲约 1 秒；不够就下次再追
                long gap = Math.min(pipe * 1000L - targetPipeUs, MAX_GAP_US);
                Log.w(TAG, "视频层延迟累积 " + pipe + "ms（阈值 " + maxPipeUs / 1000 + "ms），停送 " + gap / 1000
                        + "ms 让播放器放完积压，再从关键帧续上");
                catchups++;
                // DESIGN：20 秒内第 3 次追帧 → 追不回来，退回
                if (catchupCounter.record(now)) fail("20 秒内追帧 3 次仍追不回");
                lastActionUs = now;
                overSinceUs = 0;
                gapUntilUs = now + gap;
                continue;
            }
            if (!cooling && feeding && now - dispPtsChangedUs > FROZEN_US) {
                Log.w(TAG, "视频层画面 " + (now - dispPtsChangedUs) / 1000 + "ms 没有更新，重建播放器");
                playerRebuilds++;
                if (playerRebuilds >= 2) fail("视频层画面反复停住");
                stats.decoderResets.incrementAndGet();
                lastActionUs = now;
                overSinceUs = 0;
                dispPtsChangedUs = now;
                closeClient();
                schedulePlayerRebuild("追帧", 0);
            }
        }
    }

    /**
     * 退回判定里不依赖播放器线程的三条（监控线程每 250ms 调一次）：
     * 写给播放器卡住（播放器不报错地停读）、创建后 5 秒仍未就绪、播放器线程卡在 mediaserver 调用里。
     */
    private void checkStuck(long now) {
        if (VoChecks.writeStalled(now, writeBeganUs)) {
            fail("写给播放器 " + (now - writeBeganUs) / 1000 + "ms 没有进展（播放器停止读数据）");
        }
        if (VoChecks.prepareTimedOut(now, createStartedUs, prepareMs >= 0)) {
            fail("播放器创建后 " + VoChecks.PREPARE_TIMEOUT_US / 1000000 + " 秒没有就绪");
        }
        long posted = heartbeatPostedUs;
        if (VoChecks.playerThreadStuck(now, posted)) {
            if (!playerStuck) {
                playerStuck = true;
                fail("播放器线程 " + (now - posted) / 1000 + "ms 没有响应（mediaserver 调用卡住）");
            }
        } else if (posted == 0) {
            Handler h = player;
            heartbeatPostedUs = now;
            if (h == null || !h.post(new Runnable() {
                @Override
                public void run() {
                    heartbeatPostedUs = 0;
                }
            })) {
                heartbeatPostedUs = 0;
            }
        }
    }

    String describe() {
        return String.format(Locale.US, "视频层 %s low delay %s 管线延迟 %dms 重复 %.1f/s 起播 %dms 追帧 %d 重建 %d 延后 %dms 无效PTS %d 画面 %s",
                winName.isEmpty() ? "(无)" : winName, lowDelay ? "开" : "关", pipeLatencyMs, repeatFps,
                prepareMs, catchups, playerRebuilds, follow.paceUs() / 1000, invalidPtsSamples, videoRect);
    }

    // ---------------- 工具 ----------------

    private static String readAll(File f) {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader(f), 8192);
            StringBuilder sb = new StringBuilder(4096);
            String l;
            while ((l = br.readLine()) != null) sb.append(l).append('\n');
            return sb.toString();
        } catch (IOException e) {
            return null;
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** 取 "标签   :值" 的值（标签在行首或 '|' 之后，冒号前的空格数不限），去掉所有空白。 */
    private static String field(String s, String label) {
        int from = 0;
        while (true) {
            int i = s.indexOf(label, from);
            if (i < 0) return "";
            from = i + 1;
            if (i > 0 && s.charAt(i - 1) != '\n' && s.charAt(i - 1) != '|') continue;
            int k = i + label.length();
            while (k < s.length() && s.charAt(k) == ' ') k++;
            if (k >= s.length() || s.charAt(k) != ':') continue;
            int e = k + 1;
            int end = s.length();
            for (int j = e; j < s.length(); j++) {
                char ch = s.charAt(j);
                if (ch == '\n' || ch == '|') {
                    end = j;
                    break;
                }
            }
            return s.substring(e, end).trim().replaceAll("\\s+", "");
        }
    }

    private static long num(String s, String key) {
        String v = field(s, key);
        int slash = v.indexOf('/');
        if (slash >= 0) v = v.substring(0, slash);
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static long hexField(String s, String key) {
        String v = field(s, key);
        int slash = v.indexOf('/');
        if (slash >= 0) v = v.substring(0, slash);
        try {
            return Long.parseLong(v.replace("0x", ""), 16);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static long parseLong(String s, long def) {
        try {
            return s == null || s.isEmpty() ? def : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static void join(Thread t) {
        if (t == null) return;
        try {
            t.join(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
