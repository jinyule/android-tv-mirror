package com.jinyule.mirror.tools.testsender;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;

import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;

/**
 * {@code testsender pairqr show|hide}：不用手机就让电视显示 / 撤掉配对二维码（DESIGN-qr-pairing §7、§10.2），
 * 给真机走查和截图用。和手机一样单独开一条连接、首条就是 PAIR_QR。
 *
 * <pre>
 * testsender pairqr show --host 电视IP [--port 27183] [--name 手机名] [--id 手机id] [--ttl 秒] [--qr 内容]
 *                        [--hold 秒] [--end-why paired|cancel|fallback|timeout|failed] [--no-ping]
 * testsender pairqr hide --host 电视IP --sid SID --id 手机id [--why cancel]
 * </pre>
 * show：等 shown（5 秒），然后保持连接（醒着的手机每 5 秒 PING 一次），直到电视撤码（打印 hidden why）或 --hold 秒到了
 * （发 hide --end-why，默认 cancel）。--hold 0 = 一直等电视撤码。不给 --qr 时按镜投的格式随机生成（服务名 studio-xxxxx、12 位密码）。
 * 二维码内容（含密码）不打印。退出码：0 正常，2 参数错，3 被拒绝，4 电视没回就关了（多半是老电视），5 超时 / 连不上。
 */
final class PairQrCommand {
    private static final SecureRandom RND = new SecureRandom();
    private static final String LOWER = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final String ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    static final long SHOWN_WAIT_MS = 5000;
    static final long PING_EVERY_MS = 5000;
    static final long HIDE_WAIT_MS = 2000;

    String op;
    String host;
    int port = Protocol.DEFAULT_PORT;
    String name = "testsender";
    String id = "testsender-pairqr";
    long ttlMs = Protocol.PAIR_QR_TTL_MS;
    String qr;
    String sid;
    double holdSec = 0;
    String endWhy = Protocol.PAIR_QR_WHY_CANCEL;
    String why = Protocol.PAIR_QR_WHY_CANCEL;
    boolean ping = true;

    private final PrintStream out;

    PairQrCommand(PrintStream out) {
        this.out = out;
    }

    static int main(String[] args, PrintStream out) {
        PairQrCommand c = new PairQrCommand(out);
        if (!c.parse(args)) {
            usage(out);
            return 2;
        }
        try {
            return "show".equals(c.op) ? c.show() : c.hide();
        } catch (SocketTimeoutException e) {
            out.println("超时：" + e.getMessage());
            return 5;
        } catch (IOException e) {
            out.println("连接出错：" + e);
            return 5;
        }
    }

    static void usage(PrintStream out) {
        out.println(String.join("\n",
                "用法: testsender pairqr show --host <电视IP> [--port N] [--name 手机名] [--id 手机id] [--ttl 秒]",
                "                          [--qr 内容] [--hold 秒] [--end-why paired|cancel|fallback|timeout|failed] [--no-ping]",
                "      testsender pairqr hide --host <电视IP> --sid SID --id 手机id [--why cancel]",
                "  show 显示二维码，保持连接直到电视撤码或 --hold 秒到了（再发 hide --end-why）；--hold 0 一直等",
                "  hide 新开一条连接撤码（电视按 sid + id 匹配，对不上回 hidden gone）"));
    }

    boolean parse(String[] a) {
        if (a.length == 0) return false;
        op = a[0];
        if (!"show".equals(op) && !"hide".equals(op)) return false;
        try {
            for (int i = 1; i < a.length; i++) {
                String k = a[i];
                switch (k) {
                    case "--host": host = a[++i]; break;
                    case "--port": port = Integer.parseInt(a[++i]); break;
                    case "--name": name = a[++i]; break;
                    case "--id": id = a[++i]; break;
                    case "--ttl": ttlMs = Math.round(Double.parseDouble(a[++i]) * 1000); break;
                    case "--qr": qr = a[++i]; break;
                    case "--sid": sid = a[++i]; break;
                    case "--hold": holdSec = Double.parseDouble(a[++i]); break;
                    case "--end-why": endWhy = a[++i]; break;
                    case "--why": why = a[++i]; break;
                    case "--no-ping": ping = false; break;
                    default:
                        out.println("未知参数: " + k);
                        return false;
                }
            }
        } catch (ArrayIndexOutOfBoundsException | NumberFormatException e) {
            out.println("参数不对: " + e.getMessage());
            return false;
        }
        if (host == null) return false;
        if (!PairQr.isValidId(id)) {
            out.println("--id 只能是字母、数字、-_.，最长 64");
            return false;
        }
        if ("hide".equals(op)) {
            if (!PairQr.isValidSid(sid)) {
                out.println("--sid 要 8–16 位 [0-9a-z]");
                return false;
            }
            if (!PairQr.normalizeHideWhy(why).equals(why)) {
                out.println("--why 只能是 paired / cancel / fallback / timeout / failed");
                return false;
            }
        } else {
            if (qr == null) qr = randomQr();
            if (!PairQr.isValidQr(qr)) {
                out.println("--qr 要是 WIFI:T:ADB;S:<服务名>;P:<密码>;; 格式，只含可打印 ASCII，≤ 256 字节");
                return false;
            }
            if (sid == null) sid = PairQr.newSid(RND);
            if (!PairQr.normalizeHideWhy(endWhy).equals(endWhy)) {
                out.println("--end-why 只能是 paired / cancel / fallback / timeout / failed");
                return false;
            }
        }
        return true;
    }

    /** 镜投的格式：服务名 studio- + 5 位 [a-z0-9]，密码 12 位 [A-Za-z0-9]（DESIGN-qr-pairing §8.1）。 */
    static String randomQr() {
        return PairQr.QR_PREFIX + "studio-" + random(LOWER, 5) + PairQr.QR_PASSWORD_MARK + random(ALNUM, 12) + PairQr.QR_SUFFIX;
    }

    private static String random(String chars, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) sb.append(chars.charAt(RND.nextInt(chars.length())));
        return sb.toString();
    }

    private Socket connect() throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 5000);
        s.setTcpNoDelay(true);
        return s;
    }

    int show() throws IOException {
        try (Socket s = connect()) {
            MessageWriter w = new MessageWriter(s.getOutputStream());
            MessageReader r = new MessageReader(s.getInputStream());
            w.writePreamble();
            r.readPreamble();
            // O39：命令行工具的 qr 来自命令行参数或随机生成的测试码，本来就是 String，这里是边界，用 String 版；
            // 手机 App 走 char[] 版
            w.write(PairQr.show(sid, id, name, qr, ttlMs));
            out.println("已发 show sid=" + sid + " id=" + id + " name=" + name + " ttl=" + PairQr.clampTtl(ttlMs) / 1000
                    + " 秒（二维码内容不打印，长度 " + qr.length() + "）");
            s.setSoTimeout((int) SHOWN_WAIT_MS);
            PairQr.State st = readState(r);
            if (st == null) {
                out.println("电视没回就关了连接（多半是老电视，不认识 PAIR_QR）");
                return 4;
            }
            out.println("电视回：" + st);
            if (!st.isShown()) return st.isRefused() ? 3 : 0;
            return hold(s, w, r);
        }
    }

    /** 显示中：等电视撤码，或 --hold 到了自己撤；醒着时每 5 秒 PING。 */
    private int hold(Socket s, MessageWriter w, MessageReader r) throws IOException {
        long start = System.currentTimeMillis();
        long end = holdSec > 0 ? start + Math.round(holdSec * 1000) : Long.MAX_VALUE;
        long nextPing = start + PING_EVERY_MS;
        while (true) {
            long now = System.currentTimeMillis();
            if (now >= end) {
                w.write(PairQr.hide(sid, id, endWhy));
                out.println("已发 hide why=" + endWhy);
                s.setSoTimeout((int) HIDE_WAIT_MS);
                try {
                    PairQr.State st = readState(r);
                    out.println(st == null ? "电视关了连接" : "电视回：" + st);
                } catch (SocketTimeoutException e) {
                    out.println(HIDE_WAIT_MS / 1000 + " 秒没回 hidden，直接关");
                }
                return 0;
            }
            long wake = Math.min(end, ping ? nextPing : Long.MAX_VALUE);
            s.setSoTimeout((int) Math.max(1, Math.min(Integer.MAX_VALUE, wake - now)));
            try {
                PairQr.State st = readState(r);
                if (st == null) {
                    out.println("电视关了连接");
                    return 0;
                }
                out.println("电视回：" + st);
                if (st.isHidden() || st.isRefused()) return 0;
            } catch (SocketTimeoutException e) {
                if (ping && System.currentTimeMillis() >= nextPing) {
                    w.write(new Message(Protocol.PING, 0, Protocol.nowUs(), null));
                    nextPing += PING_EVERY_MS;
                }
            }
        }
    }

    int hide() throws IOException {
        try (Socket s = connect()) {
            MessageWriter w = new MessageWriter(s.getOutputStream());
            MessageReader r = new MessageReader(s.getInputStream());
            w.writePreamble();
            r.readPreamble();
            w.write(PairQr.hide(sid, id, why));
            out.println("已发 hide sid=" + sid + " why=" + why);
            s.setSoTimeout((int) SHOWN_WAIT_MS);
            PairQr.State st = readState(r);
            if (st == null) {
                out.println("电视没回就关了连接（多半是老电视）");
                return 4;
            }
            out.println("电视回：" + st);
            return st.isRefused() ? 3 : 0;
        }
    }

    /** 读到下一条 PAIR_QR_STATE（跳过 PONG 等）；连接关了返回 null。 */
    private static PairQr.State readState(MessageReader r) throws IOException {
        while (true) {
            Message m;
            try {
                m = r.read(Protocol.MAX_HANDSHAKE_PAYLOAD);
            } catch (java.net.SocketException reset) {
                return null;
            }
            if (m == null) return null;
            if (m.type != Protocol.PAIR_QR_STATE) continue;
            PairQr.State st = PairQr.parseState(m.kv());
            if (st != null) return st;
        }
    }
}
