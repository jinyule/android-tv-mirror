package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * 用安卓端的真代码对随机输入算出答案，苹果端的 GoldenTests 逐条比对。重新生成见同目录 gen.sh。
 * 参数：输出目录、规模倍数、随机种子。
 */
public class GoldenGen {
    static Random r;
    static PrintWriter out;

    static String b64(byte[] b) { return Base64.getEncoder().encodeToString(b); }
    static String b64(String s) { return s == null ? "-" : "=" + b64(s.getBytes(Protocol.UTF8)); }
    static void line(Object... f) {
        StringJoiner j = new StringJoiner("\t");
        for (Object o : f) j.add(String.valueOf(o));
        out.print(j + "\n");
    }
    static String mutate(String base, String[] alphabet, int max) {
        List<String> cp = new ArrayList<>();
        base.codePoints().forEach(c -> cp.add(new String(Character.toChars(c))));
        for (int n = r.nextInt(max + 1); n > 0; n--) {
            int at = r.nextInt(cp.size() + 1);
            if (r.nextInt(3) == 0 && at < cp.size()) cp.remove(at); else cp.add(at, alphabet[r.nextInt(alphabet.length)]);
        }
        return String.join("", cp);
    }

    static final String[] QR_CHARS = {"j", "/", "?", "&", "=", ",", ".", "%", "+", "v", "1", "h", "p", "n", "t", "i", "d", "0", "5", "9",
        "A", "F", "H", "T", "P", ":", "2", "电", "😀", "\u0000", "\n", " ", "#", "\u200b", "\u3000", "é", "e\u0301", "%41", "%E7", "\uFF11", "\r\n", "\u0085"};
    static final String[] QR_BASES = {"", "jingtou://tv?v=1&h=192.0.2.102&p=27183&n=%E7%94%B5&t=ABCD",
        "https://jinyule.github.io/android-tv-mirror/tv/#v=1&h=192.0.2.2,10.0.0.3&p=27183&id=ab-1&n=TV&t=ABCD",
        "https://jinyule.github.io/android-tv-mirror/tv/#2:H10.0.0.5+192.0.2.2:TW4DE9UYM:P65535", "jingtou://tv?2:H10.0.0.5:TW4DE9UYM",
        "http://JINYULE.github.io/android-tv-mirror/tv/index.html?x=1#2:H10.0.0.5", "WIFI:T:ADB;S:x;P:123456;;", "WIFI:S:x;T:ADB;P:1;;"};

    static void qr(int n) {
        for (int i = 0; i < n; i++) {
            String s = mutate(QR_BASES[r.nextInt(QR_BASES.length)], QR_CHARS, i % 4 == 0 ? 0 : 6);
            DiscoveryQr.Info f = DiscoveryQr.parse(s);
            line("qr", b64(s), DiscoveryQr.kindOf(s), f == null ? "-" : String.join(",", f.hosts), f == null ? "-" : f.port,
                    b64(f == null ? null : f.tvId), b64(f == null ? null : f.name), b64(f == null ? null : f.token), b64(DiscoveryQr.toAppLink(s)));
        }
    }

    static String host() {
        String[] odd = {"::1", "0.0.0.0", "127.0.0.1", " 10.0.0.7 ", "239.1.1.1", "bad", ""};
        return r.nextInt(5) == 0 ? odd[r.nextInt(odd.length)] : (1 + r.nextInt(223)) + "." + r.nextInt(256) + "." + r.nextInt(256) + "." + r.nextInt(256);
    }

    static void build(int n) {
        String[] tokens = {null, "ABCD2345", "x", "bad token", "ZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZZ"};
        String[] ids = {null, "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab", "bad id!", "a.b_c-1", "x".repeat(64), "x".repeat(65)};
        for (int i = 0; i < n; i++) {
            List<String> hosts = new ArrayList<>();
            for (int k = r.nextInt(6); k >= 0; k--) hosts.add(host());
            int port = r.nextInt(6) == 0 ? new int[] {0, -1, 65536, 27183}[r.nextInt(4)] : r.nextInt(3) == 0 ? 27183 : 1 + r.nextInt(65535);
            String token = tokens[r.nextInt(tokens.length)], id = ids[r.nextInt(ids.length)];
            String name = r.nextInt(5) == 0 ? null : mutate("客厅电视 TV", QR_CHARS, 30);
            String a = null, b = null;
            try { a = DiscoveryQr.build(hosts, port, token); } catch (IllegalArgumentException e) { }
            try { b = DiscoveryQr.buildLegacy(hosts, port, id, name, token); } catch (IllegalArgumentException e) { }
            line("build", b64(String.join("|", hosts)), port, b64(id), b64(name), b64(token), b64(a), b64(b));
        }
    }

    static void trust(int n) {
        for (int i = 0; i < n; i++) {
            String key = TrustProof.newKey(r), tv = "tv-" + Integer.toHexString(r.nextInt()), phone = mutate("5d7fd83a-fb27-455a", QR_CHARS, 2);
            if (i % 9 == 0) key = key.substring(2);
            if (i % 11 == 0) key = key.toUpperCase(Locale.ROOT);
            long ctr = i % 5 == 0 ? r.nextLong() : Math.abs(r.nextLong() % 2_000_000_000_000L);
            KeyValues kv = TrustProof.putProof(new KeyValues().put("id", phone), key, tv, phone, ctr);
            line("trust", key, tv, b64(phone), ctr, "=" + b64(kv.encode()));
        }
    }

    static void kv(int n) throws Exception {
        String[] cs = {"a", "b", "=", "\n", "\r", " ", "1", "-", "9", ".", "电", "é", "e\u0301", "\u0000", "maxFps", "maxSize", "=60\n", "=1280x720\n", "waitMs=", "pipeline=vo\n"};
        for (int i = 0; i < n; i++) {
            byte[] raw = mutate("a=1\nb=x y\nc=", cs, 14).getBytes(Protocol.UTF8);
            if (i % 5 == 0) for (int k = r.nextInt(4); k >= 0; k--) raw[r.nextInt(raw.length)] = (byte) r.nextInt(256);
            KeyValues v = KeyValues.decode(raw);
            line("kv", "=" + b64(raw), "=" + b64(v.encode()), v.getLong("a", -7), v.getInt("b", -7), Caps.forMode(v, "quality", 1080), Caps.forMode(v, "low_latency", 720));
            Message m = new Message(1 + r.nextInt(0x7F), r.nextInt(256), r.nextLong(), raw);
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            new MessageWriter(o).write(m);
            line("msg", m.type, m.flags, m.ptsUs, "=" + b64(raw), "=" + b64(o.toByteArray()));
        }
        String[] ks = {"denyScope", "retryAfterMs", "tvId", "pipeline", "pairQr", "rejectCode", "waitMs", "waitLeftMs", "tvTip", "confirmFor", "trustV", "maxBitrate"};
        String[] vs = {"busy", "idle", " idle ", "0", "1", "-5", "2", "59999", "60001", "999999999999999999999", "vo", " codec", "VO", "media_stuck", "first", "abc", "1.5", "+3", "电视", "", "x-1.y_z"};
        for (int i = 0; i < n; i++) {
            KeyValues v = new KeyValues();
            for (int k = r.nextInt(7); k >= 0; k--) v.put(ks[r.nextInt(ks.length)], vs[r.nextInt(vs.length)]);
            ProtocolFields.Denial d = ProtocolFields.denial(v);
            line("fields", "=" + b64(v.encode()), d.isIdle(), d.retryAfterMs, d.retryAfterSeconds(), b64(ProtocolFields.tvId(v)), b64(ProtocolFields.pipeline(v)),
                    ProtocolFields.pairQrVersion(v), ProtocolFields.isMediaStuck(v), ProtocolFields.waitMs(v), ProtocolFields.waitLeftMs(v),
                    TvTip.supported(v), TrustProof.isFirstVisit(v), TrustProof.isScanOnly(v), TrustProof.supported(v), v.getLong("maxBitrate", 0));
        }
    }

    static void address(int n) {
        String[] cs = {"1", "0", ".", ":", " ", "２", "。", "．", "：", "a", "-", "_", "电", "\u3000", "9", "5", "\t", "/"};
        String[] bases = {"192.0.2.105", "10.0.0.7:8000", "tv.local", "010.0.0.7", "", "1.2.3", "fe80::1", "１９２．０．２．１０５"};
        for (int i = 0; i < n; i++) {
            String s = mutate(bases[r.nextInt(bases.length)], cs, i % 3 == 0 ? 0 : 4);
            AddressParser.Result a = AddressParser.parse(s);
            line("addr", b64(s), a.ok(), a.ok() ? a.host : "-", a.ok() ? a.port : 0, b64(a.normalized));
        }
    }

    static void clock(int n) {
        ClockSync c = new ClockSync();
        for (int i = 0; i < n; i++) {
            if (i % 60 == 0) { c = new ClockSync(); line("clock0"); }
            long t1 = Math.abs(r.nextLong() % 1_000_000_000L), base = i % 60 > 30 ? 40_000 : 3_000;
            long t2 = t1 + 500_000 + r.nextInt(5000), t3 = t2 + r.nextInt(300), t4 = t1 + base + r.nextInt(r.nextInt(4) == 0 ? 90_000 : 4_000);
            if (r.nextInt(30) == 0) t3 += 1_000_000;
            line("clock", t1, t2, t3, t4, c.addSample(t1, t2, t3, t4), c.offsetUs(), c.bestRttUs());
        }
    }

    static void retry(int n) {
        ConnectFailure[] fs = ConnectFailure.values();
        for (int i = 0; i < n; i++) {
            long now = 1000;
            RetryPolicy p = new RetryPolicy(now);
            line("retry0", now);
            for (int k = 0; k < 90; k++) {
                now += r.nextInt(3000);
                switch (r.nextInt(20)) {
                    case 0: p.onConnected(now); line("retry", "ok", now, 0); break;
                    case 1: line("retry", "lost", now, p.onLost(now)); break;
                    case 2: line("retry", "saw", now, p.sawConfirmationRequest()); break;
                    case 3: line("retry", "withdraw", now, p.withdrawConfirmationRequest()); break;
                    default:
                        p.onAttemptStart(now);
                        line("retry", "start", now, p.waitedMs(now));
                        now += r.nextInt(4) == 0 ? r.nextInt(8000) : r.nextInt(300);
                        ConnectFailure f = fs[r.nextInt(fs.length)];
                        line("retry", f.name(), now, p.onFailure(now, f));
                }
            }
        }
    }

    static void scheduler(int n) {
        MediaScheduler s = new MediaScheduler();
        long now = 0;
        for (int i = 0; i < n; i++) {
            now += r.nextInt(12_000);
            boolean a = r.nextInt(8) != 0, v = !a || r.nextInt(12) != 0;
            boolean audio = s.pickAudio(a, v, now);
            int bytes = r.nextInt(9) == 0 ? 20_000 : 1936;
            if (audio) s.onAudioTaken(bytes);
            line("sched", now, a, v, bytes, audio);
        }
    }

    static void tips(int n) {
        for (int t = 0; t < n; t++) {
            CastTips c = new CastTips();
            TvTipSender tv = new TvTipSender();
            long now = 5000, blackSince = -1, events = 0, stalls = 0;
            boolean poor = false, sound = false, big = true, steady = true, front = false, q = r.nextBoolean();
            // 一半的场次没人答，才走得到「网络好了自己收起」和「再问一次」
            boolean ignored = t % 2 == 0;
            Object link = new Object();
            int linkNo = 0;
            // 第一次 tick 前也可能换模式，回放要知道原先的模式才能同步重置预热期。
            line("tips0", q);
            for (int k = 0; k < (ignored ? 720 : 240); k++) {
                now += 950 + r.nextInt(100);
                if (r.nextInt(25) == 0) blackSince = blackSince < 0 ? now : -1;
                if (r.nextInt(poor ? 25 : 50) == 0) poor = !poor;
                if (r.nextInt(12) == 0) sound = !sound;
                if (r.nextInt(80) == 0) big = !big;
                if (steady ? r.nextInt(ignored ? 200 : 70) == 0 : r.nextInt(4) == 0) steady = !steady;
                if (r.nextInt(50) == 0) front = !front;
                if (r.nextInt(90) == 0) { link = new Object(); linkNo++; }
                String act = "-";
                int x = r.nextInt(70);
                if (ignored ? x == 0 && r.nextInt(20) == 0 : x == 0 || c.show().kind.slow() && r.nextInt(12) == 0) {
                    boolean use = r.nextInt(4) != 0, quality = c.show().kind.slow() && r.nextInt(5) != 0
                            ? c.show().kind == CastTips.Kind.SLOW_QUALITY : r.nextBoolean();
                    act = (use ? "yes" : "no") + (quality ? "Q" : "720")
                            + c.answerSlow(quality ? CastTips.Kind.SLOW_QUALITY : CastTips.Kind.SLOW_720, use);
                }
                else if (x == 1) act = "black" + c.dismissBlack();
                else if (x == 2 && !ignored) { c.netChanged(now, 8000); act = "net8"; }
                else if (x == 3 && !ignored) { c.netChanged(now, 15000); act = "net15"; }
                if (r.nextInt(ignored ? 200 : 60) == 0) { q = !q; c.netChanged(now, 15000); }
                CastTips.In in = new CastTips.In();
                in.steady = steady; in.wholeScreen = true; in.sound = sound; in.selfFront = front; in.above720 = big;
                in.blackForMs = blackSince < 0 ? 0 : now - blackSince + 1;
                in.lowLatency = !q;
                if (poor && r.nextInt(6) == 0) events++;
                if (r.nextInt(poor ? 5 : 40) == 0) stalls++;
                int rate = poor ? 1_000_000 + r.nextInt(4_000_000) : 7_000_000;
                long send = rate + r.nextInt(3_000_000), delay = r.nextInt(poor ? 500 : 60), rtt = r.nextInt(40);
                boolean cong = poor && r.nextInt(4) == 0;
                if (steady) in.net = new SlowNetJudge.Sample(q ? "quality" : "low_latency", rate, 8_000_000, send, true, delay, rtt, cong, events, stalls);
                boolean ch = c.tick(now, in);
                boolean want = in.blackForMs > 0 && c.blackOnTv(now);
                line("tips", now, steady, sound, front, big, in.blackForMs, q, rate, send, delay, rtt, cong, events, stalls, linkNo, act,
                        ch, c.show().kind, c.netSlow(), c.blackOnTv(now), tv.next(now, link, linkNo % 3 != 2, want));
            }
        }
    }

    /** 一条带宽忽大忽小的链路，30～60 帧地发，电视每 100 毫秒报一次收到多少。 */
    static void congestion(int n) {
        for (int t = 0; t < n; t++) {
            StringBuilder acts = new StringBuilder();
            CongestionController.Actions a = new CongestionController.Actions() {
                public void setVideoBitrate(int bps) { acts.append("b").append(bps); }
                public void requestKeyFrame() { acts.append("k"); }
                public void onEvent(String m) { }
            };
            boolean quality = t % 2 == 1, audio = t % 5 != 0;
            long now = 1_000_000 + r.nextInt(1000), max = t % 3 == 0 ? 0 : 6_000_000 + r.nextInt(20_000_000);
            int ll = 4_000_000 + r.nextInt(10_000_000), qb = 6_000_000 + r.nextInt(14_000_000);
            CongestionController c = new CongestionController(a, quality ? "quality" : "low_latency", max, ll, qb, audio, 300, now);
            line("cc0", quality, max, ll, qb, audio, 300, now);
            String last = "";
            double queue = 300, got = 0, cap = 30e6;
            long lastReport = now, sent = 300, nextAudio = now, nextFrame = now;
            boolean still = false, stall = false, wantKey = true;
            int rtt = 2000 + r.nextInt(30_000);
            for (int k = 0; k < 1500; k++) {
                long step = 5000;
                now += step;
                if (r.nextInt(300) == 0) cap = new double[] {40e6, 12e6, 6e6, 3e6, 1.2e6}[r.nextInt(5)];
                if (r.nextInt(400) == 0) still = !still;
                if (stall ? r.nextInt(60) == 0 : r.nextInt(500) == 0) stall = !stall;
                if (!stall) { double d = Math.min(queue, cap / 8 * step / 1e6); queue -= d; got += d; }
                List<String[]> ops = new ArrayList<>();
                String ret = "";
                int x = r.nextInt(1500);
                Object[] op = null;
                if (x == 0) { quality = !quality; c.setMode(quality ? "quality" : "low_latency", now); op = new Object[] {"M", quality, now}; }
                else if (x == 1) { audio = !audio; c.setAudioOn(audio); op = new Object[] {"U", audio}; }
                else if (x == 2) { max = 5_000_000 + r.nextInt(20_000_000); c.setCaps(max, ll, qb, now); op = new Object[] {"C", max, ll, qb, now}; }
                else if (x == 3) { c.expectKeyFrame(); op = new Object[] {"K"}; }
                else if (x == 4) { c.onLocalVideoDrop(); op = new Object[] {"D"}; }
                else if (x == 5) { c.onLocalAudioDrop(); op = new Object[] {"d"}; }
                else if (now - lastReport >= 100_000 && !stall) { lastReport = now; c.onReport((long) got, now); op = new Object[] {"R", (long) got, now}; }
                else if (now >= nextFrame) {
                    nextFrame = now + (quality ? 33_000 : 16_600);
                    boolean key = wantKey || r.nextInt(60) == 0;
                    long enq = now - (r.nextInt(40) == 0 ? r.nextInt(1_300_000) : r.nextInt(9000));
                    boolean ok = c.shouldSendVideo(key, false, enq, now);
                    op = new Object[] {"V", key, enq, now, ok};
                    flush(op, c, acts, last); last = state(c);
                    if (acts.indexOf("k") >= 0) wantKey = true; else if (ok && key) wantKey = false;
                    acts.setLength(0);
                    if (ok) {
                        int bytes = still ? 300 : (int) (c.bitrate() / 8.0 / (quality ? 30 : 60) * (0.6 + r.nextDouble()) * (key ? 3 : 1)) + 16;
                        c.onSent(bytes, enq); queue += bytes; sent += bytes;
                        op = new Object[] {"S", bytes, enq};
                    } else op = null;
                } else if (now >= nextAudio) {
                    nextAudio = now + 10_000;
                    boolean ok = c.shouldSendAudio(now - 2000, now);
                    if (ok) { c.onSent(1936, now - 2000); queue += 1936; }
                    op = new Object[] {"A", now - 2000, now, ok};
                } else if (r.nextInt(100) == 0) { long s = rtt + r.nextInt(8000); c.onRttSample(s); op = new Object[] {"P", s}; }
                else { c.tick(now); op = new Object[] {"T", now}; }
                if (op == null) continue;
                flush(op, c, acts, last); last = state(c);
                if (acts.indexOf("k") >= 0) wantKey = true;
                acts.setLength(0);
            }
        }
        for (int i = 0; i < 60; i++) {
            boolean l = r.nextBoolean(); int fps = 1 + r.nextInt(60), a = 16 + r.nextInt(3000), b = 16 + r.nextInt(2000);
            line("bps", l, fps, a, b, CongestionController.defaultVideoBps(l, fps, a, b));
        }
    }

    static String state(CongestionController c) {
        CongestionController.Snapshot s = c.snapshot();
        return s.bitrate + "," + s.congested + "," + s.netDelayMs + "," + s.rttMs + "," + s.sentBytes + "," + s.inflightBytes + ","
                + s.droppedVideo + "," + s.droppedAudio + "," + s.congestionEvents + "," + c.modeMaxBps();
    }

    static void flush(Object[] op, CongestionController c, StringBuilder acts, String last) {
        StringJoiner j = new StringJoiner(" ");
        for (Object o : op) j.add(String.valueOf(o));
        String s = state(c);
        line("cc", j, acts.length() == 0 ? "-" : acts, s.equals(last) ? "." : s);
    }

    interface Part { void run() throws Exception; }

    static void file(String dir, String name, Part p) throws Exception {
        try (PrintWriter w = new PrintWriter(new OutputStreamWriter(new FileOutputStream(dir + "/" + name + ".tsv"), "UTF-8"))) {
            out = w;
            p.run();
        }
    }

    public static void main(String[] a) throws Exception {
        int k = Integer.parseInt(a[1]);
        r = new Random(Long.parseLong(a[2]));
        file(a[0], "proto", () -> { qr(250 * k); build(80 * k); trust(60 * k); kv(100 * k); address(120 * k); clock(240 * k); });
        file(a[0], "session", () -> { retry(3 * k); scheduler(500 * k); tips(14 * k); });
        file(a[0], "congestion", () -> congestion(4 * k));
    }
}
