package com.jinyule.mirror.tools.testreceiver;

import com.jinyule.mirror.proto.Discovery;
import com.jinyule.mirror.proto.Protocol;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * Mac 上运行的"假电视"：接收手机推流，视频原样落盘为 Annex-B，音频写 WAV，每秒打印统计。
 * 同一时刻只服务一个手机，新连接到来时给旧连接发 BYE(reason=replaced)。
 */
public final class Main {
    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS");
    private static volatile ReceiverSession current;

    public static void main(String[] args) throws Exception {
        Options opt;
        try {
            opt = Options.parse(args);
        } catch (RuntimeException e) {
            System.err.println("参数错误: " + e.getMessage());
            Options.usage();
            System.exit(2);
            return;
        }
        opt.outDir.mkdirs();
        if (opt.tvId != null) log("tvId=" + opt.tvId);
        if (opt.discovery) startDiscoveryResponder(opt);
        startStdinCommands();
        if (opt.duration > 0) {
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep((long) (opt.duration * 1000));
                } catch (InterruptedException ignored) {
                }
                log("到达 --duration，退出");
                ReceiverSession s = current;
                if (s != null) s.sendByeAndClose("receiver_exit");
                sleepQuietly(300);
                System.exit(0);
            }, "duration");
            t.setDaemon(true);
            t.start();
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            ReceiverSession s = current;
            if (s != null) s.close();
        }));

        try (ServerSocket server = new ServerSocket()) {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress("0.0.0.0", opt.port));
            log("监听 TCP 0.0.0.0:" + opt.port + "，输出目录 " + opt.outDir.getAbsolutePath());
            int index = 0;
            while (true) {
                Socket s = server.accept();
                index++;
                ReceiverSession old = current;
                if (old != null && !old.isClosed()) {
                    log("新连接到来，替换旧连接");
                    old.sendByeAndClose("replaced");
                }
                ReceiverSession session = new ReceiverSession(opt, s, index, index == 1);
                current = session;
                Thread t = new Thread(session, "recv-" + index);
                t.start();
            }
        }
    }

    /** 响应 UDP 发现请求（同网段时手机可以搜到）。 */
    private static void startDiscoveryResponder(Options opt) {
        Thread t = new Thread(() -> {
            try (DatagramSocket ds = new DatagramSocket(null)) {
                ds.setReuseAddress(true);
                ds.bind(new InetSocketAddress("0.0.0.0", Protocol.DISCOVERY_PORT));
                log("监听 UDP 发现 0.0.0.0:" + Protocol.DISCOVERY_PORT);
                byte[] buf = new byte[1500];
                while (true) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    ds.receive(p);
                    if (Discovery.isRequest(p.getData(), p.getOffset(), p.getLength())) {
                        byte[] resp = Discovery.buildResponse(opt.name, opt.port, opt.tvId);
                        ds.send(new DatagramPacket(resp, resp.length, p.getSocketAddress()));
                        log("应答发现请求: " + p.getSocketAddress());
                    }
                }
            } catch (Exception e) {
                log("UDP 发现不可用: " + e);
            }
        }, "discovery");
        t.setDaemon(true);
        t.start();
    }

    private static void startStdinCommands() {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(System.in, Protocol.UTF8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    ReceiverSession s = current;
                    String[] parts = line.split("\\s+");
                    switch (parts[0]) {
                        case "q":
                            if (s != null) s.sendByeAndClose("receiver_exit");
                            sleepQuietly(300);
                            System.exit(0);
                            break;
                        case "t":
                            if (s != null && parts.length > 1) s.setThrottle(Double.parseDouble(parts[1]));
                            break;
                        case "k":
                            if (s != null) s.requestKeyFrame();
                            break;
                        case "m":
                            if (s != null && parts.length > 1) s.requestMode(parts[1]);
                            break;
                        case "v":
                            if (s != null && parts.length > 1) s.requestView(parts[1]);
                            break;
                        case "c":
                            if (s != null && parts.length > 1) s.sendCaps(parts[1]);
                            break;
                        case "d":
                            if (s != null) s.abortConnection();
                            break;
                        case "b":
                            if (s != null) s.sendByeAndClose("user");
                            break;
                        default:
                            log("未知命令: " + line);
                    }
                }
            } catch (Exception e) {
                log("标准输入命令结束: " + e);
            }
        }, "stdin");
        t.setDaemon(true);
        t.start();
    }

    static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    static synchronized void log(String s) {
        System.out.println(TIME.format(new Date()) + " " + s);
        System.out.flush();
    }
}
