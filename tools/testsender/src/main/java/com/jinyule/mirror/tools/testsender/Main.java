package com.jinyule.mirror.tools.testsender;

import com.jinyule.mirror.proto.ClockSync;
import com.jinyule.mirror.proto.Discovery;
import com.jinyule.mirror.proto.DiscoveryQr;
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
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "假手机"：按协议把 H.264 Annex-B 文件 + PCM 正弦波实时推给电视，打印电视回报的 RECV_REPORT。
 * 用法见 README.md 或 --help。
 */
public final class Main {
    private static final int AUDIO_RATE = 48000;
    private static final int AUDIO_CH = 2;
    private static final int AUDIO_CHUNK_FRAMES = 480; // 10ms

    // ---------------- 参数 ----------------
    String host;
    int port = Protocol.DEFAULT_PORT;
    String file;
    String file2;
    int fps = -1;
    String mode = Protocol.MODE_LOW_LATENCY;
    double duration = 0;
    double switchAfter = 0;
    double modeToggleAfter = 0;
    boolean audio = true;
    String name = "testsender";
    boolean discover;
    boolean quiet;
    /** 间歇静止：先按 --fps 推 idleMove 秒，再按 idleFps 推 idleStill 秒，循环。 */
    double idleMove = 0;
    double idleStill = 0;
    int idleFps = 10;
    boolean idealPts;
    /** --ideal-pts / --real-pts 显式指定；null = 按帧率默认（≥50fps 用理想节拍）。 */
    Boolean idealPtsOpt;
    /** HELLO 里的设备标识（--id）；不给时不带 id，电视按"不同设备"处理。 */
    String deviceId;
    /** 扫码令牌（--qr-token）：模拟扫过电视上发现码的手机（第 51 节）。 */
    String qrToken;
    /** 信任密钥存在哪个文件（--trust-file）：给了就按新手机走（带 trustV、存密钥、带证明）；不给 = 老手机。 */
    String trustFile;
    /** 原样重放上一次的证明（--replay），不加计数：电视应当不认。 */
    boolean replay;
    /** quality 模式用的码流（模拟手机端模式切换时按新模式的能力框重建编码器）。 */
    String qualityFile;
    /** 收到 CAPS 后改推的码流（模拟手机端退回 30fps 重建编码器）。 */
    String capsFile;
    /** 音频改为持续的 440Hz 纯音（便于找毛刺）。 */
    boolean pureTone;
    /** 音频采样时钟偏差（ppm）：每块 480 个采样，但 pts 和发送节拍按 10ms×(1+ppm/1e6) 走。 */
    double audioPpm;
    /** 中途才发声音（P7 / A28 c，C14 验证）：先只推视频，连接后第 S 秒才发 AUDIO_FORMAT 和音频；≤0 = 一开始就发。 */
    double audioAfter = 0;
    /** 结束时发的 BYE reason（如 switched 模拟手机改投到另一台电视，P2）。 */
    String byeReason = "testsender_done";
    /** HELLO 不带 waitMs / waitLeftMs（模拟老手机，P1）。 */
    boolean noWaitFields;
    /** 第 60 节：第 A 秒让电视写黑屏说明、第 B 秒收起（--tv-tip A,B[,怎么发]）；null = 不发。 */
    double[] tvTip;
    /** ok = 照手机的发法；drop = 到 B 只是不再重说；bad = 发认不得的；flood = 连发「写 / 收」。 */
    String tvTipHow = "ok";
    /** 电视没说认得也照发（试老电视）。 */
    boolean tvTipForce;
    /** 等电视确认的预算（秒），默认 120 = 手机首次连接的预算。 */
    double waitBudget = 120;

    // ---------------- 运行状态 ----------------
    private MessageWriter writer;
    private MessageReader reader;
    private Socket socket;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicBoolean keyframeRequested = new AtomicBoolean();
    private final AtomicLong keyframeRequests = new AtomicLong();
    private volatile String currentMode;
    private volatile boolean capsReceived;
    private volatile String currentFit = Protocol.FIT_CONTAIN;
    private H264File qualityH264;
    private H264File capsH264;
    private int baseFps;
    private volatile String endReason = "";
    private final Object lock = new Object();
    private final ClockSync rttSync = new ClockSync();
    /** 本轮等待的起点和截止（ms，System.currentTimeMillis），用来算 HELLO 的 waitMs / waitLeftMs。 */
    private long waitStartMs;
    private long waitUntilMs;

    private final AtomicLong framesSent = new AtomicLong();
    private final AtomicLong videoBytesSent = new AtomicLong();
    private final AtomicLong audioChunksSent = new AtomicLong();
    private volatile String curRes = "";

    // 最近一次 RECV_REPORT
    private volatile KeyValues lastReport;
    private volatile long reportCount;
    private volatile long lastReportAtUs;
    private final List<Long> latencySamples = new ArrayList<>();
    private long maxReportGapUs;
    private long lastReportPtsUs;
    private long maxReportPtsGapUs;

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "pairqr".equals(args[0])) {
            // 二维码配对（DESIGN-qr-pairing §10.2）：testsender pairqr show|hide ...
            System.exit(PairQrCommand.main(java.util.Arrays.copyOfRange(args, 1, args.length), System.out));
            return;
        }
        Main m = new Main();
        if (!m.parse(args)) {
            usage();
            System.exit(2);
        }
        if (m.discover) {
            m.runDiscover();
            return;
        }
        System.exit(m.run());
    }

    private static void usage() {
        System.out.println(String.join("\n",
                "用法: testsender --host <电视IP> --file <H.264 Annex-B 文件> [选项]",
                "      testsender --discover [--host <广播或电视地址，默认 255.255.255.255>]",
                "      testsender pairqr show|hide ...（让电视显示 / 撤掉配对二维码，见 testsender pairqr）",
                "选项:",
                "  --port N              端口，默认 27183",
                "  --fps N               推流帧率；缺省时从文件名里的 \"<N>fps\" 推断，否则 30",
                "  --mode M              初始模式 low_latency | quality（HELLO 里携带），默认 low_latency",
                "  --duration S          推流 S 秒后发 BYE 退出；0 表示一直推",
                "  --switch-after S      每 S 秒在 --file 和 --file2 之间切换（验证 VIDEO_FORMAT 变化）",
                "  --file2 PATH          切换用的另一个码流（另一种分辨率）",
                "  --mode-toggle-after S 每 S 秒由发送端主动切换一次模式（发 MODE）",
                "  --no-audio            不推音频",
                "  --name NAME           HELLO 里的设备名，默认 testsender",
                "  --quiet               不打印每秒统计，只打印汇总",
                "  --idle-cycle A,B      模拟手机画面间歇静止：按 --fps 推 A 秒，再按 --idle-fps 推 B 秒，循环",
                "  --idle-fps N          静止阶段的帧率，默认 10（模拟发送端 REPEAT_PREVIOUS_FRAME_AFTER=100ms）",
                "  --ideal-pts           视频 pts 用理想节拍（起点 + n × 帧间隔）；≥50fps 时默认就是这样",
                "  --real-pts            视频 pts 用实际发送时刻（Mac 的 sleep 精度会让 60fps 的间隔在 11–23ms 抖动）",
                "  --id ID               HELLO 里的设备标识（模拟手机的持久随机 id）；不给时电视按\"不同设备\"处理",
                "  --quality-file PATH   quality 模式推这个码流（模式切换时先回 MODE，再发新的 VIDEO_FORMAT + 关键帧）",
                "  --caps-file PATH      收到电视的 CAPS（如退回 MediaCodec）后改推这个码流，帧率按文件名",
                "  --pure-tone           音频为持续的 440Hz 纯音（默认每秒开头有 100ms 880Hz 嘀声）",
                "  --audio-ppm N         模拟手机音频采样时钟偏差 N ppm（正数 = 手机采样偏快）",
                "  --audio-after S       中途才发声音：先只推视频，连接后第 S 秒才发 AUDIO_FORMAT 和音频（验证 C14）",
                "  --bye-reason R        结束时发的 BYE reason，默认 testsender_done；switched = 模拟手机改投到另一台电视",
                "  --wait-budget S       等电视确认（need_confirm / busy）的预算，默认 120 秒；HELLO 的 waitLeftMs 按它算",
                "  --no-wait-fields      HELLO 不带 waitMs / waitLeftMs（模拟老手机）",
                "  --qr-token T          HELLO 带扫码令牌 T（电视码里 t= 后面那段）：扫过码的手机不用在电视上确认",
                "  --trust-file F        按新手机走：电视发的密钥存进文件 F，以后带证明；和 --id 一起用。不给 = 老手机，电视只按 id 认",
                "  --tv-tip A,B[,HOW]    第 A 秒让电视写「电视上是黑的」的说明，第 B 秒收起；HOW：ok（默认，每 2 秒重说一遍）、",
                "                        drop（到 B 不再重说、也不说收起）、pause（每分钟停 8 秒不说）、bad（一直发认不得的内容）、flood（每 5 毫秒来回写 / 收）",
                "  --tv-tip-force        电视没说认得也照发（试老电视会不会断）",
                "  --replay              配合 --trust-file：不加计数，重放上一次的证明（电视应当不认）"));
    }

    private boolean parse(String[] a) {
        try {
            for (int i = 0; i < a.length; i++) {
                switch (a[i]) {
                    case "--host": host = a[++i]; break;
                    case "--port": port = Integer.parseInt(a[++i]); break;
                    case "--file": file = a[++i]; break;
                    case "--file2": file2 = a[++i]; break;
                    case "--fps": fps = Integer.parseInt(a[++i]); break;
                    case "--mode": mode = a[++i]; break;
                    case "--duration": duration = Double.parseDouble(a[++i]); break;
                    case "--switch-after": switchAfter = Double.parseDouble(a[++i]); break;
                    case "--mode-toggle-after": modeToggleAfter = Double.parseDouble(a[++i]); break;
                    case "--no-audio": audio = false; break;
                    case "--name": name = a[++i]; break;
                    case "--discover": discover = true; break;
                    case "--quiet": quiet = true; break;
                    case "--idle-cycle": {
                        String[] ab = a[++i].split(",");
                        idleMove = Double.parseDouble(ab[0]);
                        idleStill = Double.parseDouble(ab[1]);
                        break;
                    }
                    case "--idle-fps": idleFps = Integer.parseInt(a[++i]); break;
                    case "--ideal-pts": idealPtsOpt = Boolean.TRUE; break;
                    case "--real-pts": idealPtsOpt = Boolean.FALSE; break;
                    case "--id": deviceId = a[++i]; break;
                    case "--quality-file": qualityFile = a[++i]; break;
                    case "--caps-file": capsFile = a[++i]; break;
                    case "--pure-tone": pureTone = true; break;
                    case "--audio-ppm": audioPpm = Double.parseDouble(a[++i]); break;
                    case "--audio-after": audioAfter = Double.parseDouble(a[++i]); break;
                    case "--bye-reason": byeReason = a[++i]; break;
                    case "--wait-budget": waitBudget = Double.parseDouble(a[++i]); break;
                    case "--no-wait-fields": noWaitFields = true; break;
                    case "--qr-token": qrToken = a[++i]; break;
                    case "--trust-file": trustFile = a[++i]; break;
                    case "--replay": replay = true; break;
                    case "--tv-tip": {
                        String[] p = a[++i].split(",");
                        tvTip = new double[] {Double.parseDouble(p[0]), Double.parseDouble(p[1])};
                        if (p.length > 2) tvTipHow = p[2];
                        break;
                    }
                    case "--tv-tip-force": tvTipForce = true; break;
                    case "-h":
                    case "--help": return false;
                    default:
                        System.err.println("未知参数: " + a[i]);
                        return false;
                }
            }
        } catch (RuntimeException e) {
            System.err.println("参数错误: " + e);
            return false;
        }
        if (discover) return true;
        if (host == null || file == null) {
            System.err.println("需要 --host 和 --file");
            return false;
        }
        if (switchAfter > 0 && file2 == null) {
            System.err.println("--switch-after 需要 --file2");
            return false;
        }
        if (audioAfter > 0 && !audio) {
            System.err.println("--audio-after 和 --no-audio 不能同时用");
            return false;
        }
        if (!java.util.Arrays.asList("ok", "drop", "pause", "bad", "flood").contains(tvTipHow)) {
            System.err.println("--tv-tip 的 HOW 只能是 ok、drop、pause、bad、flood");
            return false;
        }
        if (byeReason.isEmpty()) {
            System.err.println("--bye-reason 不能为空");
            return false;
        }
        if (!Protocol.MODE_LOW_LATENCY.equals(mode) && !Protocol.MODE_QUALITY.equals(mode)) {
            System.err.println("--mode 只能是 low_latency 或 quality");
            return false;
        }
        return true;
    }

    private static int fpsFromName(String path) {
        Matcher m = Pattern.compile("(\\d+)fps").matcher(Paths.get(path).getFileName().toString());
        return m.find() ? Integer.parseInt(m.group(1)) : 30;
    }

    private static void log(String s) {
        long t = System.currentTimeMillis();
        System.out.printf(Locale.US, "[%tT.%03d] %s%n", t, t % 1000, s);
    }

    // ---------------- 发现 ----------------

    private void runDiscover() throws IOException {
        String target = host == null ? "255.255.255.255" : host;
        try (DatagramSocket ds = new DatagramSocket()) {
            ds.setBroadcast(true);
            ds.setSoTimeout(500);
            byte[] req = Discovery.buildRequest();
            ds.send(new DatagramPacket(req, req.length, InetAddress.getByName(target), Protocol.DISCOVERY_PORT));
            log("已向 " + target + ":" + Protocol.DISCOVERY_PORT + " 发送 MIRROR_DISCOVER，等待 2 秒应答…");
            byte[] buf = new byte[2048];
            long end = System.currentTimeMillis() + 2000;
            int n = 0;
            while (System.currentTimeMillis() < end) {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    ds.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                KeyValues kv = Discovery.parseResponse(p.getData(), p.getOffset(), p.getLength());
                if (kv == null) continue;
                n++;
                log("应答来自 " + p.getAddress().getHostAddress() + ":" + p.getPort() + " → " + kv
                        + "\n原文: " + new String(p.getData(), p.getOffset(), p.getLength(), Protocol.UTF8)
                        .replace("\n", "\\n"));
            }
            log("共收到 " + n + " 个应答");
        }
    }

    // ---------------- 推流 ----------------

    /** 能力字段按 DESIGN 的三级回退读：maxFps.&lt;mode&gt; → maxFps → 默认 30。 */
    static int capFps(KeyValues kv, String mode) {
        return kv.getInt("maxFps." + mode, kv.getInt("maxFps", 30));
    }

    /** maxSize.&lt;mode&gt; → maxSize → 默认 1920x1080。 */
    static String capSize(KeyValues kv, String mode) {
        return kv.get("maxSize." + mode, kv.get("maxSize", "1920x1080"));
    }

    /** 连接、交换前导、发 HELLO，返回 HELLO_ACK 的内容（socket/reader/writer 留在字段里）。 */
    private KeyValues connectAndHello() throws IOException {
        socket = new Socket();
        socket.setTcpNoDelay(true);
        socket.connect(new InetSocketAddress(host, port), 5000);
        writer = new MessageWriter(new BufferedOutputStream(socket.getOutputStream(), 64 * 1024));
        reader = new MessageReader(new BufferedInputStream(socket.getInputStream(), 64 * 1024));
        writer.writePreamble();
        reader.readPreamble();
        currentMode = mode;
        KeyValues hello = new KeyValues()
                .put("proto", Protocol.VERSION).put("name", name).put("model", "Mac-testsender")
                .put("sdk", 0).put("mode", mode).put("fit", currentFit);
        if (deviceId != null) hello.put("id", deviceId);
        if (!noWaitFields) {
            // P1：本轮已等多久、预算还剩多少（相对时长，电视换算到自己的时钟）
            long now = System.currentTimeMillis();
            ProtocolFields.putWait(hello, now - waitStartMs, Math.max(0, waitUntilMs - now));
        }
        DiscoveryQr.putQrToken(hello, qrToken);
        if (trustFile != null) signHello(hello);
        writer.write(Message.kv(Protocol.HELLO, hello));
        socket.setSoTimeout(5000);
        Message ack;
        do {
            ack = reader.read();
            if (ack == null) throw new IOException("握手时对端断开");
        } while (ack.type != Protocol.HELLO_ACK);
        KeyValues ak = ack.kv();
        log("HELLO_ACK " + TrustProof.redact(ak));
        if (trustFile != null && TrustProof.key(ak) != null) {
            saveTrust(ProtocolFields.tvId(ak), TrustProof.key(ak), 0);
            log("电视发来了信任密钥，已存进 --trust-file");
        }
        return ak;
    }

    // --trust-file 三行：tvId、密钥、用过的计数
    private void signHello(KeyValues hello) throws IOException {
        java.nio.file.Path p = Paths.get(trustFile);
        if (!java.nio.file.Files.exists(p)) {
            TrustProof.putProof(hello, null, null, null, 0);
            return;
        }
        List<String> l = java.nio.file.Files.readAllLines(p);
        long last = Long.parseLong(l.get(2));
        long ctr = replay ? last : Math.max(last + 1, System.currentTimeMillis());
        TrustProof.putProof(hello, l.get(1), l.get(0), deviceId, ctr);
        saveTrust(l.get(0), l.get(1), ctr);
    }

    private void saveTrust(String tvId, String key, long ctr) throws IOException {
        java.nio.file.Files.write(Paths.get(trustFile), java.util.Arrays.asList(tvId, key, Long.toString(ctr)));
    }

    private int run() throws Exception {
        H264File f1 = H264File.load(Paths.get(file));
        H264File f2 = file2 != null ? H264File.load(Paths.get(file2)) : null;
        if (fps <= 0) fps = fpsFromName(file);
        baseFps = fps;
        // 真手机的 FramePacer 保证帧间隔 ≥15.3ms；Mac 上按发送时刻打 pts 会抖到 11–23ms，测电视端节拍会偏悲观
        idealPts = idealPtsOpt != null ? idealPtsOpt : fps >= 50;
        log("视频 pts：" + (idealPts ? "理想节拍" : "实际发送时刻") + (idealPtsOpt == null ? "（按 " + fps + "fps 默认）" : ""));
        if (qualityFile != null) qualityH264 = H264File.load(Paths.get(qualityFile));
        if (capsFile != null) capsH264 = H264File.load(Paths.get(capsFile));
        describe(f1);
        if (f2 != null) describe(f2);

        // 电视正在投另一台手机时回 need_confirm（提示正显示别的手机时回 busy）：像手机一样每秒重试，最多 120 秒（DESIGN 第 4 节）
        waitStartMs = System.currentTimeMillis();
        waitUntilMs = waitStartMs + (long) (waitBudget * 1000);
        KeyValues ak;
        while (true) {
            ak = connectAndHello();
            if (ak.getInt("accepted", 0) == 1) break;
            String reason = ak.get("reason", "");
            socket.close();
            boolean busy = Protocol.REASON_BUSY.equals(reason);
            if ((busy || Protocol.REASON_NEED_CONFIRM.equals(reason)) && System.currentTimeMillis() < waitUntilMs) {
                log(TrustProof.isFirstVisit(ak) ? (busy ? (TrustProof.isScanOnly(ak) ? "第一次来访，电视说现在只能扫码；1 秒后重试"
                                : "第一次来访，电视现在顾不上问；1 秒后重试") : "第一次来访，请在电视上按「确认」；1 秒后重试")
                        : busy ? "电视正在处理另一台手机的请求，请稍后；1 秒后重试"
                        : "电视正在投另一台手机，请在电视上按确认键允许切换；1 秒后重试");
                Thread.sleep(1000);
                continue;
            }
            if (Protocol.REASON_DENIED.equals(reason)) {
                ProtocolFields.Denial d = ProtocolFields.denial(ak);
                log("电视端拒绝了这次投屏：" + (d.isIdle() ? "电视那边离开了投屏（denyScope=idle），需要时再开始"
                        : "约 " + d.retryAfterSeconds() + " 秒内再请求还会被拒（denyScope=busy）")
                        + (d.legacy ? "（老电视：没带 denyScope / retryAfterMs）" : ""));
            } else {
                log("电视拒绝连接：" + reason);
            }
            return 1;
        }
        log("电视能力（" + mode + "）：maxFps=" + capFps(ak, mode) + " maxSize=" + capSize(ak, mode)
                + " maxBitrate=" + ak.get("maxBitrate", "-") + " pipeline=" + pipelineText(ak)
                + (ProtocolFields.tvId(ak) != null ? " tvId=" + ProtocolFields.tvId(ak) : ""));
        int maxFps = capFps(ak, mode);
        if (fps > maxFps) log("警告：推流帧率 " + fps + " 超过电视 maxFps=" + maxFps + "（testsender 仍按 --fps 推，用于压力测试）");
        socket.setSoTimeout(0);

        Thread rt = new Thread(this::readLoop, "reader");
        rt.setDaemon(true);
        rt.start();
        Thread pt = new Thread(this::pingLoop, "ping");
        pt.setDaemon(true);
        pt.start();
        Thread at = null;
        long baseUs = Protocol.nowUs() + 50000;
        if (audio && audioAfter > 0) {
            // P7：AUDIO_FORMAT 在连接中途才第一次出现（模拟手机投屏中补开录音权限，A28 c）
            log("先只推视频，第 " + audioAfter + " 秒再发 AUDIO_FORMAT 和音频");
            at = new Thread(() -> {
                try {
                    sleepUntil(baseUs + (long) (audioAfter * 1e6));
                    if (!running.get()) return;
                    sendAudioFormat();
                    log("中途接上声音：已发 AUDIO_FORMAT");
                    // 音频 pts 从此刻起算（和手机中途新建 AudioRecord 一样），视频时钟不变
                    audioLoop(Protocol.nowUs() + 20000);
                } catch (IOException | InterruptedException e) {
                    if (running.get()) log("中途发声音失败：" + e.getMessage());
                }
            }, "audio");
        } else if (audio) {
            sendAudioFormat();
            at = new Thread(() -> audioLoop(baseUs), "audio");
        }
        if (at != null) {
            at.setDaemon(true);
            at.start();
        }
        Thread st = new Thread(this::statsLoop, "stats");
        st.setDaemon(true);
        st.start();

        if (tvTip != null) {
            boolean known = TvTip.supported(ak);
            log("电视" + (known ? "认得" : "没说认得") + "黑屏说明" + (known || tvTipForce ? "" : "，不发"));
            if (known || tvTipForce) {
                Thread tt = new Thread(() -> tvTipLoop(baseUs), "tv-tip");
                tt.setDaemon(true);
                tt.start();
            }
        }

        try {
            videoLoop(f1, f2, baseUs);
        } catch (IOException e) {
            if (running.get()) endReason = "发送失败：" + e.getMessage();
        }
        boolean byUs = running.getAndSet(false);
        if (byUs) {
            try {
                writer.write(Message.kv(Protocol.BYE, new KeyValues().put("reason", byeReason)));
            } catch (IOException ignored) {
            }
            if (endReason.isEmpty()) endReason = "推流结束（本端发 BYE reason=" + byeReason + "）";
        }
        Thread.sleep(200);
        socket.close();
        printSummary();
        return 0;
    }

    private void tvTipLoop(long baseUs) {
        long from = baseUs + (long) (tvTip[0] * 1e6);
        long to = baseUs + (long) (tvTip[1] * 1e6);
        long step = tvTipHow.equals("flood") ? 5_000 : tvTipHow.equals("bad") ? 100_000 : TvTip.REPEAT_MS * 1000;
        Message[] bad = badTips();
        long sent = 0;
        try {
            for (long t = from; t < to && running.get(); t += step) {
                if (tvTipHow.equals("pause") && (t - from) % 60_000_000L > 52_000_000L) continue;
                sleepUntil(t);
                Message m = tvTipHow.equals("bad") ? bad[(int) (sent % bad.length)]
                        : TvTip.message(tvTipHow.equals("flood") && sent % 2 == 1 ? TvTip.NONE : TvTip.BLACK);
                writer.write(m);
                if (sent++ == 0) log("开始发黑屏说明（" + tvTipHow + "）");
            }
            sleepUntil(to);
            if (!running.get()) return;
            boolean say = !tvTipHow.equals("drop") && !tvTipHow.equals("bad");
            if (say) writer.write(TvTip.message(TvTip.NONE));
            log("黑屏说明发了 " + sent + " 条，" + (say ? "已说收起" : "没说收起"));
        } catch (IOException | InterruptedException e) {
            if (running.get()) log("发黑屏说明失败：" + e.getMessage());
        }
    }

    /** 电视不该写出任何东西的几种：不认识的代号、夹带文字、空的、不是文字的、超长的（代号对也不认）。 */
    private static Message[] badTips() {
        byte[] noise = new byte[200];
        new java.util.Random(1).nextBytes(noise);
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 60_000; i++) big.append('x');
        return new Message[] {
                TvTip.message("任意文字"),
                Message.kv(Protocol.TV_TIP, new KeyValues().put("text", "任意文字")),
                Message.empty(Protocol.TV_TIP),
                new Message(Protocol.TV_TIP, 0xFF, -1, noise),
                Message.kv(Protocol.TV_TIP, new KeyValues().put(TvTip.KEY, TvTip.BLACK).put("pad", big.toString())),
        };
    }

    private void sendAudioFormat() throws IOException {
        writer.write(Message.kv(Protocol.AUDIO_FORMAT, new KeyValues()
                .put("encoding", Protocol.AUDIO_PCM_S16LE).put("rate", AUDIO_RATE).put("channels", AUDIO_CH)));
    }

    /** HELLO_ACK / CAPS 里的 pipeline（P3），老电视没带时写「-」。 */
    static String pipelineText(KeyValues kv) {
        String p = ProtocolFields.pipeline(kv);
        return p != null ? p : (kv.has(Protocol.KEY_PIPELINE) ? "未知(" + kv.get(Protocol.KEY_PIPELINE, "") + ")" : "-");
    }

    private void describe(H264File f) {
        log(String.format(Locale.US, "码流 %s：%dx%d，%d 帧，%d 个 IDR，CODEC_CONFIG %d 字节",
                f.path.getFileName(), f.width, f.height, f.frames.size(), f.keyFrameCount(), f.config.length));
    }

    private void sendFormat(H264File f) throws IOException {
        writer.write(Message.kv(Protocol.VIDEO_FORMAT, new KeyValues()
                .put("codec", Protocol.CODEC_AVC).put("width", f.width).put("height", f.height)
                .put("fps", fps).put("bitrate", estimateBitrate(f)).put("rotation", 0)));
        writer.write(new Message(Protocol.VIDEO_DATA, Protocol.FLAG_CODEC_CONFIG, Protocol.nowUs(), f.config));
        curRes = f.width + "x" + f.height;
        log("发送 VIDEO_FORMAT " + curRes + " + CODEC_CONFIG");
    }

    private long estimateBitrate(H264File f) {
        long total = 0;
        for (H264File.Frame fr : f.frames) total += fr.data.length;
        return total * 8L * fps / f.frames.size();
    }

    private void videoLoop(H264File f1, H264File f2, long baseUs) throws IOException, InterruptedException {
        H264File cur = f1;
        if (Protocol.MODE_QUALITY.equals(currentMode) && qualityH264 != null) {
            cur = qualityH264;
            fps = fpsFromName(qualityFile);
        }
        sendFormat(cur);
        int idx = 0;
        long frameNo = 0;
        long due = baseUs;
        boolean wasIdle = false;
        long durUs = (long) (duration * 1e6);
        long switchUs = (long) (switchAfter * 1e6);
        long nextSwitchUs = switchUs > 0 ? baseUs + switchUs : Long.MAX_VALUE;
        long toggleUs = (long) (modeToggleAfter * 1e6);
        long nextToggleUs = toggleUs > 0 ? baseUs + toggleUs : Long.MAX_VALUE;
        while (running.get()) {
            sleepUntil(due);
            long now = Protocol.nowUs();
            if (durUs > 0 && now - baseUs >= durUs) break;
            if (now >= nextSwitchUs) {
                cur = cur == f1 ? f2 : f1;
                sendFormat(cur);
                idx = 0;
                nextSwitchUs += switchUs;
            }
            if (now >= nextToggleUs) {
                String m = Protocol.MODE_QUALITY.equals(currentMode) ? Protocol.MODE_LOW_LATENCY : Protocol.MODE_QUALITY;
                currentMode = m;
                writer.write(Message.kv(Protocol.MODE, new KeyValues().put("mode", m)));
                log("发送端主动切换模式 → " + m);
                nextToggleUs += toggleUs;
            }
            // 模式切换 / CAPS 导致的码流切换（模拟手机端按新能力重建编码器）
            H264File want = capsH264 != null && capsReceived ? capsH264
                    : (qualityH264 != null && Protocol.MODE_QUALITY.equals(currentMode) ? qualityH264
                    : (qualityH264 != null || capsReceived ? f1 : null));
            if (want != null && want != cur && (f2 == null || cur != f2)) {
                cur = want;
                fps = cur == capsH264 ? fpsFromName(capsFile) : cur == qualityH264 ? fpsFromName(qualityFile) : baseFps;
                log("按 " + (cur == capsH264 ? "CAPS" : "模式 " + currentMode) + " 切换码流 → "
                        + cur.path.getFileName() + " " + fps + "fps");
                sendFormat(cur);
                idx = 0;
                keyframeRequested.set(false);
            }
            if (keyframeRequested.getAndSet(false)) {
                int k = cur.nextKeyFrame(idx - 1 < 0 ? cur.frames.size() - 1 : idx - 1);
                log("响应 KEYFRAME_REQUEST：从第 " + idx + " 帧跳到 IDR 第 " + k + " 帧");
                idx = k;
            }
            H264File.Frame fr = cur.frames.get(idx);
            writer.write(new Message(Protocol.VIDEO_DATA, fr.key ? Protocol.FLAG_KEY_FRAME : 0,
                    idealPts ? due : Protocol.nowUs(), fr.data));
            framesSent.incrementAndGet();
            videoBytesSent.addAndGet(fr.data.length);
            idx = (idx + 1) % cur.frames.size();
            frameNo++;
            // 下一帧的发送时刻：间歇静止阶段按 idleFps，其余按 fps
            boolean idle = false;
            if (idleMove > 0 && idleStill > 0 && idleFps > 0) {
                double t = (due - baseUs) / 1e6 % (idleMove + idleStill);
                idle = t >= idleMove;
            }
            if (idle != wasIdle) {
                log(idle ? "进入静止阶段：按 " + idleFps + "fps 发送" : "恢复运动：按 " + fps + "fps 发送");
                wasIdle = idle;
            }
            due += 1000000L / (idle ? idleFps : fps);
        }
    }

    /** 10ms 一块的立体声正弦波：440Hz 底音，每秒开头 100ms 为 880Hz 的"嘀"（与视频每秒第一帧对齐）。 */
    private void audioLoop(long baseUs) {
        byte[] buf = new byte[AUDIO_CHUNK_FRAMES * AUDIO_CH * 2];
        long sample = 0;
        long n = 0;
        try {
            while (running.get()) {
                // 手机采样时钟偏快 ppm：480 个采样在手机时钟上只占 10ms/(1+ppm)
                long pts = baseUs + (long) (n * 10000.0 / (1 + audioPpm / 1e6));
                sleepUntil(pts);
                boolean beep = !pureTone && (n % 100) < 10;
                double freq = beep ? 880 : 440;
                double amp = pureTone ? 0.25 : (beep ? 0.25 : 0.06);
                for (int i = 0; i < AUDIO_CHUNK_FRAMES; i++) {
                    double t = (double) (sample + i) / AUDIO_RATE;
                    short v = (short) (Math.sin(2 * Math.PI * freq * t) * amp * 32767);
                    int o = i * 4;
                    buf[o] = (byte) v;
                    buf[o + 1] = (byte) (v >> 8);
                    buf[o + 2] = (byte) v;
                    buf[o + 3] = (byte) (v >> 8);
                }
                sample += AUDIO_CHUNK_FRAMES;
                writer.write(new Message(Protocol.AUDIO_DATA, 0, pts, buf));
                audioChunksSent.incrementAndGet();
                n++;
            }
        } catch (IOException | InterruptedException e) {
            if (running.get()) log("音频发送结束：" + e.getMessage());
        }
    }

    private void pingLoop() {
        try {
            while (running.get()) {
                Thread.sleep(1000);
                writer.write(new Message(Protocol.PING, 0, Protocol.nowUs(), null));
            }
        } catch (IOException | InterruptedException ignored) {
        }
    }

    private void readLoop() {
        try {
            while (running.get()) {
                Message m = reader.read();
                long now = Protocol.nowUs();
                if (m == null) {
                    if (running.getAndSet(false)) endReason = "电视断开连接（EOF）";
                    break;
                }
                switch (m.type) {
                    case Protocol.PING:
                        writer.write(ClockSync.makePong(m.ptsUs, now, Protocol.nowUs()));
                        break;
                    case Protocol.PONG: {
                        long[] t = ClockSync.parsePong(m);
                        synchronized (lock) {
                            rttSync.addSample(m.ptsUs, t[0], t[1], now);
                        }
                        break;
                    }
                    case Protocol.RECV_REPORT: {
                        KeyValues kv = m.kv();
                        synchronized (lock) {
                            if (lastReportAtUs > 0) maxReportGapUs = Math.max(maxReportGapUs, now - lastReportAtUs);
                            if (lastReportPtsUs > 0) {
                                maxReportPtsGapUs = Math.max(maxReportPtsGapUs, m.ptsUs - lastReportPtsUs);
                            }
                            lastReportPtsUs = m.ptsUs;
                            lastReportAtUs = now;
                            lastReport = kv;
                            reportCount++;
                        }
                        break;
                    }
                    case Protocol.VIEW: {
                        String f = m.kv().get("fit", "");
                        log("收到电视的 VIEW 请求：fit=" + f + "，应用并回发确认");
                        if (Protocol.FIT_CONTAIN.equals(f) || Protocol.FIT_COVER.equals(f) || Protocol.FIT_STRETCH.equals(f)) {
                            currentFit = f;
                        }
                        writer.write(Message.kv(Protocol.VIEW, new KeyValues().put("fit", currentFit)));
                        break;
                    }
                    case Protocol.CAPS:
                        log("收到 CAPS：" + m.kv() + "；当前模式能力 maxFps=" + capFps(m.kv(), currentMode)
                                + " maxSize=" + capSize(m.kv(), currentMode) + " pipeline=" + pipelineText(m.kv())
                                + (capsFile != null ? "，改推 " + capsFile : ""));
                        capsReceived = true;
                        break;
                    case Protocol.KEYFRAME_REQUEST:
                        keyframeRequests.incrementAndGet();
                        keyframeRequested.set(true);
                        log("收到 KEYFRAME_REQUEST");
                        break;
                    case Protocol.MODE: {
                        String req = m.kv().get("mode", "");
                        log("收到电视的 MODE 请求：" + req + "，作为权威端应用并回发确认");
                        if (Protocol.MODE_QUALITY.equals(req) || Protocol.MODE_LOW_LATENCY.equals(req)) {
                            currentMode = req;
                        }
                        writer.write(Message.kv(Protocol.MODE, new KeyValues().put("mode", currentMode)));
                        break;
                    }
                    case Protocol.BYE:
                        endReason = "电视发 BYE：" + m.kv().get("reason", "");
                        log(endReason);
                        running.set(false);
                        break;
                    default:
                        break;
                }
            }
        } catch (IOException e) {
            if (running.getAndSet(false)) endReason = "读取出错：" + e.getMessage();
        }
    }

    private void statsLoop() {
        long lastFrames = 0;
        long lastBytes = 0;
        long lastRendered = -1;
        long t0 = Protocol.nowUs();
        while (running.get()) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
            long frames = framesSent.get();
            long bytes = videoBytesSent.get();
            KeyValues r = lastReport;
            long inflight = r == null ? -1 : writer.bytesWritten() - r.getLong("bytes", 0);
            long rendered = r == null ? 0 : r.getLong("rendered", 0);
            long lat = r == null ? -1 : r.getLong("latencyMs", -1);
            if (lat >= 0) {
                synchronized (lock) {
                    latencySamples.add(lat);
                }
            }
            double rtt;
            synchronized (lock) {
                rtt = rttSync.bestRttUs() / 1000.0;
            }
            if (!quiet) {
                log(String.format(Locale.US,
                        "t=%3.0fs %s %s 发 %d帧/s %.2fMbps | 电视: 延迟 %sms 显示 +%s 累计显示 %s 丢 %s 队列 %s 在途 %dKB | RTT %.1fms 请求关键帧 %d",
                        (Protocol.nowUs() - t0) / 1e6, currentMode, curRes, frames - lastFrames,
                        (bytes - lastBytes) * 8 / 1e6,
                        lat, lastRendered < 0 ? "-" : String.valueOf(rendered - lastRendered),
                        r == null ? "-" : r.get("rendered", "-"), r == null ? "-" : r.get("dropped", "-"),
                        r == null ? "-" : r.get("queue", "-"), inflight / 1024, rtt, keyframeRequests.get()));
            }
            lastFrames = frames;
            lastBytes = bytes;
            if (r != null) lastRendered = rendered;
        }
    }

    private void printSummary() {
        KeyValues r = lastReport;
        log("===== 汇总 =====");
        log("结束原因：" + endReason);
        log("发送视频 " + framesSent.get() + " 帧，" + videoBytesSent.get() / 1024 + " KB；音频 " + audioChunksSent.get() + " 块");
        log("收到 RECV_REPORT " + reportCount + " 次，到达最大间隔 " + maxReportGapUs / 1000
                + " ms（含网络抖动），电视侧发出最大间隔 " + maxReportPtsGapUs / 1000 + " ms；最后一次：" + r);
        synchronized (lock) {
            if (!latencySamples.isEmpty()) {
                long min = Long.MAX_VALUE, max = 0, sum = 0;
                for (long v : latencySamples) {
                    min = Math.min(min, v);
                    max = Math.max(max, v);
                    sum += v;
                }
                log(String.format(Locale.US, "电视报告延迟（每秒取样一次，共 %d 个）：平均 %.1fms 最小 %dms 最大 %dms",
                        latencySamples.size(), (double) sum / latencySamples.size(), min, max));
            }
            log(String.format(Locale.US, "RTT 最优 %.1fms；收到 KEYFRAME_REQUEST %d 次",
                    rttSync.bestRttUs() / 1000.0, keyframeRequests.get()));
        }
    }

    private static void sleepUntil(long targetUs) throws InterruptedException {
        while (true) {
            long left = targetUs - Protocol.nowUs();
            if (left <= 0) return;
            if (left > 2000) Thread.sleep((left - 1000) / 1000);
            else Thread.onSpinWait();
        }
    }
}
