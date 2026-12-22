package com.jinyule.mirror.tools.testreceiver;

import com.jinyule.mirror.proto.Protocol;

import java.io.File;

/** 命令行选项。 */
final class Options {
    int port = Protocol.DEFAULT_PORT;
    File outDir = new File("recv-out");
    String name = "假电视(testreceiver)";
    long maxBitrate = 20_000_000L;
    int maxFps = 30;
    String maxSize = "1920x1080";
    boolean discovery = true;
    String rejectReason;
    /** HELLO_ACK / CAPS 里的 pipeline（--pipeline vo|codec），null = 不带（模拟老电视）。 */
    String pipeline;
    /** 发现应答和 HELLO_ACK 里的 tvId（--tv-id），null = 不带。 */
    String tvId;
    /** --reject denied 时带的 denyScope；"none" = 两个字段都不带（模拟老电视）。原样写出，可用来测未知取值。 */
    String denyScope = "busy";
    /** --reject denied 时带的 retryAfterMs，原样写出（可写非法值测手机端的容错）。 */
    String retryAfterMs = "60000";

    /** 限速（Mbps），0 表示不限。 */
    double throttleMbps;
    /** 限速生效的时间窗（相对每个连接建立的秒数），to<=0 表示一直生效。 */
    double throttleFrom;
    double throttleTo;

    /** 额外放进 HELLO_ACK 的能力字段（--caps），如 maxFps.low_latency=60。 */
    final java.util.LinkedHashMap<String, String> caps = new java.util.LinkedHashMap<>();
    /** 运行中定时发的 CAPS（--send-caps）。 */
    String sendCaps;
    double sendCapsAfter = 10;
    String sendView;
    double sendViewAfter = 5;
    String sendMode;
    double sendModeAfter = 5;
    double keyframeRequestAfter = -1;
    /** 连接建立后多少秒粗暴断开（不发 BYE），只对第一个连接生效，用于验证重连。 */
    double disconnectAfter = -1;
    /** 进程运行多少秒后退出，<=0 表示不退出。 */
    double duration = -1;
    boolean quiet;

    static void usage() {
        System.out.println(String.join("\n",
                "用法: testreceiver [选项]",
                "  --port N                     监听 TCP 端口（默认 27183）",
                "  --out DIR                    落盘目录（默认 ./recv-out）",
                "  --name NAME                  HELLO_ACK / 发现应答里的设备名",
                "  --max-bitrate BPS            HELLO_ACK.maxBitrate（默认 20000000）",
                "  --max-fps N                  HELLO_ACK.maxFps（默认 30）",
                "  --max-size WxH               HELLO_ACK.maxSize（默认 1920x1080）",
                "  --no-discovery               不响应 UDP 发现",
                "  --reject REASON              回 accepted=0 拒绝连接（need_confirm / busy / denied 等）",
                "  --deny-scope busy|idle|none  --reject denied 时带的 denyScope（默认 busy；none = 不带 denyScope",
                "                               和 retryAfterMs，模拟老电视；其他值原样写出，用来测未知取值）",
                "  --retry-after-ms N           --reject denied 时带的 retryAfterMs（默认 60000，原样写出）",
                "  --pipeline vo|codec          HELLO_ACK 里带 pipeline（默认不带 = 老电视）；CAPS 要带时写进",
                "                               --send-caps / c 命令，如 maxFps=30,maxSize=1920x1080,pipeline=codec",
                "  --tv-id ID|auto              发现应答和 HELLO_ACK 里带 tvId（auto = 每次启动随机 UUID；默认不带）",
                "  --throttle-mbps N            限速读取（模拟慢链路）",
                "  --throttle-from S            连接后第 S 秒开始限速（默认 0）",
                "  --throttle-to S              连接后第 S 秒解除限速（默认一直限速）",
                "  --caps K=V[,K=V...]          HELLO_ACK 里追加/覆盖能力字段，如分模式能力：",
                "                               maxFps.low_latency=60,maxSize.low_latency=1280x720,maxFps.quality=60,maxSize.quality=1920x1080",
                "  --send-caps K=V[,K=V...]     连接后若干秒发 CAPS（字段整体替换能力），如 maxFps=30,maxSize=1920x1080",
                "  --send-caps-after S          发 CAPS 的时间（默认 10 秒）",
                "  --send-view contain|cover|stretch  连接后若干秒发 VIEW 请求（画面填充方式）",
                "  --send-view-after S          发 VIEW 请求的时间（默认 5 秒）",
                "  --send-mode low_latency|quality  连接后若干秒发 MODE 请求",
                "  --send-mode-after S          发 MODE 请求的时间（默认 5 秒）",
                "  --keyframe-request-after S   连接后第 S 秒发 KEYFRAME_REQUEST",
                "  --disconnect-after S         第一个连接建立 S 秒后粗暴断开（验证重连）",
                "  --duration S                 运行 S 秒后退出",
                "  --quiet                      不打印每条控制消息",
                "运行中可在标准输入键入: t <Mbps>（限速，0=解除）、k（请求关键帧）、",
                "  m low_latency|quality（模式请求）、v contain|cover|stretch（VIEW 请求）、",
                "  c K=V[,K=V...]（发 CAPS）、d（粗暴断开）、b（发 BYE）、q（退出）"));
    }

    /** 解析 "k=v,k=v"。 */
    static java.util.LinkedHashMap<String, String> parseKv(String s) {
        java.util.LinkedHashMap<String, String> m = new java.util.LinkedHashMap<>();
        for (String part : s.split(",")) {
            part = part.trim();
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            if (eq <= 0) throw new IllegalArgumentException("能力字段格式应为 K=V: " + part);
            m.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
        }
        return m;
    }

    static String checkFit(String f) {
        if (!f.equals(Protocol.FIT_CONTAIN) && !f.equals(Protocol.FIT_COVER) && !f.equals(Protocol.FIT_STRETCH)) {
            throw new IllegalArgumentException("未知画面填充方式: " + f);
        }
        return f;
    }

    static Options parse(String[] args) {
        Options o = new Options();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--port": o.port = Integer.parseInt(args[++i]); break;
                case "--out": o.outDir = new File(args[++i]); break;
                case "--name": o.name = args[++i]; break;
                case "--max-bitrate": o.maxBitrate = Long.parseLong(args[++i]); break;
                case "--max-fps": o.maxFps = Integer.parseInt(args[++i]); break;
                case "--max-size": o.maxSize = args[++i]; break;
                case "--no-discovery": o.discovery = false; break;
                case "--reject": o.rejectReason = args[++i]; break;
                case "--deny-scope": o.denyScope = args[++i]; break;
                case "--retry-after-ms": o.retryAfterMs = args[++i]; break;
                case "--pipeline": {
                    String p = args[++i];
                    if (!p.equals(Protocol.PIPELINE_VO) && !p.equals(Protocol.PIPELINE_CODEC)) {
                        throw new IllegalArgumentException("--pipeline 只能是 vo 或 codec: " + p);
                    }
                    o.pipeline = p;
                    break;
                }
                case "--tv-id": {
                    String id = args[++i];
                    if (id.equals("auto")) id = java.util.UUID.randomUUID().toString();
                    if (!com.jinyule.mirror.proto.ProtocolFields.isValidTvId(id)) {
                        throw new IllegalArgumentException("tvId 只能含字母、数字、-_.，最长 64: " + id);
                    }
                    o.tvId = id;
                    break;
                }
                case "--throttle-mbps": o.throttleMbps = Double.parseDouble(args[++i]); break;
                case "--throttle-from": o.throttleFrom = Double.parseDouble(args[++i]); break;
                case "--throttle-to": o.throttleTo = Double.parseDouble(args[++i]); break;
                case "--send-mode": {
                    String m = args[++i];
                    if (!m.equals(Protocol.MODE_LOW_LATENCY) && !m.equals(Protocol.MODE_QUALITY)) {
                        throw new IllegalArgumentException("未知模式: " + m);
                    }
                    o.sendMode = m;
                    break;
                }
                case "--send-mode-after": o.sendModeAfter = Double.parseDouble(args[++i]); break;
                case "--caps": o.caps.putAll(parseKv(args[++i])); break;
                case "--send-caps": parseKv(o.sendCaps = args[++i]); break;
                case "--send-caps-after": o.sendCapsAfter = Double.parseDouble(args[++i]); break;
                case "--send-view": o.sendView = checkFit(args[++i]); break;
                case "--send-view-after": o.sendViewAfter = Double.parseDouble(args[++i]); break;
                case "--keyframe-request-after": o.keyframeRequestAfter = Double.parseDouble(args[++i]); break;
                case "--disconnect-after": o.disconnectAfter = Double.parseDouble(args[++i]); break;
                case "--duration": o.duration = Double.parseDouble(args[++i]); break;
                case "--quiet": o.quiet = true; break;
                case "-h":
                case "--help": usage(); System.exit(0); break;
                default: throw new IllegalArgumentException("未知选项: " + a);
            }
        }
        return o;
    }
}
