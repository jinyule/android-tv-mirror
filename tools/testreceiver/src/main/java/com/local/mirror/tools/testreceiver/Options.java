package com.local.mirror.tools.testreceiver;

import com.local.mirror.proto.Protocol;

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

    /** 限速（Mbps），0 表示不限。 */
    double throttleMbps;
    /** 限速生效的时间窗（相对每个连接建立的秒数），to<=0 表示一直生效。 */
    double throttleFrom;
    double throttleTo;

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
                "  --reject REASON              回 accepted=0 拒绝连接",
                "  --throttle-mbps N            限速读取（模拟慢链路）",
                "  --throttle-from S            连接后第 S 秒开始限速（默认 0）",
                "  --throttle-to S              连接后第 S 秒解除限速（默认一直限速）",
                "  --send-mode low_latency|quality  连接后若干秒发 MODE 请求",
                "  --send-mode-after S          发 MODE 请求的时间（默认 5 秒）",
                "  --keyframe-request-after S   连接后第 S 秒发 KEYFRAME_REQUEST",
                "  --disconnect-after S         第一个连接建立 S 秒后粗暴断开（验证重连）",
                "  --duration S                 运行 S 秒后退出",
                "  --quiet                      不打印每条控制消息",
                "运行中可在标准输入键入: t <Mbps>（限速，0=解除）、k（请求关键帧）、",
                "  m low_latency|quality（模式请求）、d（粗暴断开）、b（发 BYE）、q（退出）"));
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
