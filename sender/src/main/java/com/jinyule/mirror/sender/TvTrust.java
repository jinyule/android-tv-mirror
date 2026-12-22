package com.jinyule.mirror.sender;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;

import com.jinyule.mirror.proto.DiscoveryQr;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.ProtocolFields;
import com.jinyule.mirror.proto.TrustProof;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 哪些电视认得这台手机（BEHAVIOR-SPEC 第 51 节）：每台电视记扫到的令牌、电视发的密钥和用过的计数，连接时据此往 HELLO 里加字段。
 * <ul>
 *   <li>扫到码：记下令牌，{@link #TOKEN_KEEP_MS} 内连这台电视都带着，关掉镜投再打开也在；码里的几个地址都算这台；</li>
 *   <li>电视接受时发来密钥：存下，以后每次带证明（计数只增不减），不再带令牌；</li>
 *   <li>电视说「第一次来」（它忘了、或证明对不上）：有没过期的令牌就重新带上；密钥留着，等电视发新的再换——
 *       别的设备冒充电视回一句「不认识」不能把真的凭据弄丢。</li>
 * </ul>
 * 电视认 tvId，地址会变：搜到、连上、被拒时都按 tvId 更新地址。密钥、令牌不进日志。
 */
final class TvTrust {
    /** 令牌留多久。电视那边 25 小时内都认（多出的 1 小时是两边时钟的余量）。 */
    static final long TOKEN_KEEP_MS = 24L * 3600 * 1000;
    static final int MAX = 12;
    private static final int MAX_ADDRS = 6;
    private static final String PREFS = "tv_trust";
    private static final String PREFS_KEY = "tvs";

    private static final class Tv {
        String tvId = "";
        /** host:port，最近的在前。 */
        final List<String> addrs = new ArrayList<>();
        String token = "";
        long tokenWallMs;
        /** 还要靠令牌：刚扫的、或电视说不认识。 */
        boolean useToken;
        String key = "";
        long ctr;
    }

    /** 最近用过的在前。 */
    private final List<Tv> tvs = new ArrayList<>();

    TvTrust(String saved) {
        parse(saved);
    }

    // ---------------- 规则（纯逻辑） ----------------

    void scanned(List<String> hosts, int port, String tvId, String token, long wallMs) {
        if (!DiscoveryQr.isValidToken(token) || hosts.isEmpty()) return;
        Tv t = ProtocolFields.isValidTvId(tvId) ? byId(tvId) : null;
        if (t == null) t = byAddr(addr(hosts.get(0), port));
        if (t == null) t = new Tv();
        if (ProtocolFields.isValidTvId(tvId)) t.tvId = tvId;
        for (int i = hosts.size() - 1; i >= 0; i--) claim(t, addr(hosts.get(i), port));
        t.token = token;
        t.tokenWallMs = wallMs;
        t.useToken = true;
        toFront(t);
    }

    /**
     * 往 HELLO 里加信任字段。
     *
     * @param tvId 这个地址现在是哪台电视（最近使用里记的），不知道为 null
     */
    void sign(KeyValues hello, String host, int port, String tvId, long wallMs) {
        Tv t = tvId == null ? null : byId(tvId);
        if (t == null) t = byAddr(addr(host, port));
        if (t == null || t.key.isEmpty() || t.tvId.isEmpty()) {
            TrustProof.putProof(hello, null, null, null, 0);
        } else {
            // 用系统时间起步：万一上次的计数没来得及存盘，也不会比电视记的小
            t.ctr = Math.max(t.ctr + 1, wallMs);
            TrustProof.putProof(hello, t.key, t.tvId, hello.get("id", null), t.ctr);
        }
        if (t != null && t.useToken && wallMs >= t.tokenWallMs && wallMs - t.tokenWallMs <= TOKEN_KEEP_MS) {
            DiscoveryQr.putQrToken(hello, t.token);
        }
    }

    void accepted(String host, int port, KeyValues ack) {
        Tv t = seen(host, port, ProtocolFields.tvId(ack));
        if (t == null) return;
        String key = TrustProof.key(ack);
        if (key != null) t.key = key;
        // 电视记住了；老电视不认识这些字段，令牌留到过期
        if (TrustProof.supported(ack) && !t.key.isEmpty()) t.useToken = false;
        toFront(t);
    }

    void rejected(String host, int port, String tvId, boolean firstVisit) {
        Tv t = seen(host, port, tvId);
        if (t != null && firstVisit) t.useToken = !t.token.isEmpty();
    }

    /** 这个地址上现在是 tvId 这台：地址归它。没有 tvId（老电视）时不记。 */
    private Tv seen(String host, int port, String tvId) {
        if (!ProtocolFields.isValidTvId(tvId)) return null;
        String a = addr(host, port);
        Tv t = byId(tvId);
        Tv old = byAddr(a);
        if (t == null) t = old != null && old.tvId.isEmpty() ? old : new Tv();
        t.tvId = tvId;
        if (old != null && old != t && old.useToken) {
            // 码是在这个地址上扫的，令牌跟着地址走
            t.token = old.token;
            t.tokenWallMs = old.tokenWallMs;
            t.useToken = true;
            old.token = "";
            old.useToken = false;
        }
        claim(t, a);
        if (!tvs.contains(t)) toFront(t);
        return t;
    }

    private void claim(Tv t, String a) {
        if (a == null) return;
        for (int i = tvs.size() - 1; i >= 0; i--) {
            Tv o = tvs.get(i);
            if (o == t || !o.addrs.remove(a)) continue;
            if (o.addrs.isEmpty() && o.tvId.isEmpty()) tvs.remove(i);
        }
        t.addrs.remove(a);
        t.addrs.add(0, a);
        while (t.addrs.size() > MAX_ADDRS) t.addrs.remove(t.addrs.size() - 1);
    }

    private void toFront(Tv t) {
        tvs.remove(t);
        tvs.add(0, t);
        while (tvs.size() > MAX) tvs.remove(tvs.size() - 1);
    }

    private Tv byId(String tvId) {
        for (Tv t : tvs) if (!t.tvId.isEmpty() && t.tvId.equals(tvId)) return t;
        return null;
    }

    private Tv byAddr(String a) {
        if (a == null) return null;
        for (Tv t : tvs) if (t.addrs.contains(a)) return t;
        return null;
    }

    /** 存盘用的分隔符不能出现在地址里；这种地址不记（手输的怪地址）。 */
    private static String addr(String host, int port) {
        if (host == null || host.isEmpty()) return null;
        for (int i = 0; i < host.length(); i++) if (host.charAt(i) <= ' ' || host.charAt(i) == ',') return null;
        return host.toLowerCase(java.util.Locale.ROOT) + ":" + port;
    }

    /** 删掉的一条和它原来排第几（撤销用）。 */
    static final class Removed {
        private final int at;
        private final String line;

        private Removed(int at, String line) {
            this.at = at;
            this.line = line;
        }
    }

    /**
     * 用户删了这几台：凭据也删。凭据上有 tvId 的只按 tvId 认：同一个地址上先后有过两台时，宁可少删，也不删到别的电视的。
     * 没有 tvId 的（只扫过码、还没连上的）按地址认。
     */
    List<Removed> forget(List<DeviceHistory.Entry> gone) {
        List<Removed> removed = new ArrayList<>();
        List<Tv> left = new ArrayList<>();
        for (int i = 0; i < tvs.size(); i++) {
            Tv t = tvs.get(i);
            boolean mine = false;
            for (DeviceHistory.Entry e : gone) {
                mine |= t.tvId.isEmpty() ? t.addrs.contains(addr(e.host, e.port)) : t.tvId.equals(e.tvId);
            }
            if (mine) removed.add(new Removed(i, line(t)));
            else left.add(t);
        }
        tvs.clear();
        tvs.addAll(left);
        return removed;
    }

    /** 撤销：放回原来的位置。这期间又有了这台的凭据，以新的为准；新的只有扫来的令牌时，把密钥补回去（电视只发一次）。 */
    void restore(List<Removed> removed) {
        for (Removed r : removed) {
            Tv t = parseLine(r.line);
            if (t == null) continue;
            Tv now = byId(t.tvId);
            if (now != null) {
                if (now.key.isEmpty()) {
                    now.key = t.key;
                    now.ctr = t.ctr;
                }
                continue;
            }
            t.addrs.removeIf(a -> byAddr(a) != null);
            if (t.addrs.isEmpty() && t.tvId.isEmpty()) continue;
            tvs.add(Math.min(r.at, tvs.size()), t);
        }
        while (tvs.size() > MAX) tvs.remove(tvs.size() - 1);
    }

    // 每行一台：tvId \t 地址,地址 \t 令牌 \t 扫到的时间 \t 还要不要带令牌 \t 密钥 \t 计数
    String save() {
        StringBuilder sb = new StringBuilder();
        for (Tv t : tvs) sb.append(line(t)).append('\n');
        return sb.toString();
    }

    private static String line(Tv t) {
        return t.tvId + '\t' + String.join(",", t.addrs) + '\t' + t.token + '\t' + t.tokenWallMs + '\t'
                + (t.useToken ? 1 : 0) + '\t' + t.key + '\t' + t.ctr;
    }

    private void parse(String text) {
        if (text == null) return;
        for (String line : text.split("\n")) {
            Tv t = tvs.size() >= MAX ? null : parseLine(line);
            if (t != null) tvs.add(t);
        }
    }

    private static Tv parseLine(String line) {
        String[] f = line.split("\t", -1);
        if (f.length != 7) return null;
        Tv t = new Tv();
        try {
            t.tokenWallMs = Long.parseLong(f[3]);
            t.ctr = Long.parseLong(f[6]);
        } catch (NumberFormatException e) {
            return null;
        }
        t.tvId = ProtocolFields.isValidTvId(f[0]) ? f[0] : "";
        if (!f[1].isEmpty()) t.addrs.addAll(Arrays.asList(f[1].split(",")));
        t.token = DiscoveryQr.isValidToken(f[2]) ? f[2] : "";
        t.useToken = "1".equals(f[4]) && !t.token.isEmpty();
        t.key = TrustProof.isValidKey(f[5]) ? f[5] : "";
        return t;
    }

    // ---------------- 存在手机上 ----------------

    private interface Change {
        void on(TvTrust t);
    }

    /** 连接在两条线程上（当前电视、切换的候选），计数不能重：读、改、存一起锁。 */
    @SuppressLint("ApplySharedPref")
    private static synchronized void change(Context c, boolean now, Change change) {
        SharedPreferences p = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String before = p.getString(PREFS_KEY, "");
        TvTrust t = new TvTrust(before);
        change.on(t);
        String after = t.save();
        if (after.equals(before)) return;
        SharedPreferences.Editor e = p.edit().putString(PREFS_KEY, after);
        // 密钥电视只发一次：确定存好了再往下走
        if (now) e.commit();
        else e.apply();
    }

    static void scanned(Context c, DiscoveryQr.Info info) {
        change(c, false, t -> t.scanned(info.hosts, info.port, info.tvId, info.token, System.currentTimeMillis()));
    }

    static KeyValues sign(Context c, KeyValues hello, String host, int port) {
        String known = null;
        for (DeviceHistory.Entry e : DeviceHistory.load(c)) {
            if (e.port == port && e.host.equalsIgnoreCase(host)) known = e.tvId;
        }
        final String tvId = known;
        change(c, false, t -> t.sign(hello, host, port, tvId, System.currentTimeMillis()));
        return hello;
    }

    /** @param since 这次连接开始时的 {@link TvDelete#seq}：之后用户删了这台，晚到的结果就不记 */
    static void accepted(Context c, String host, int port, KeyValues ack, int since) {
        change(c, true, t -> {
            if (!TvDelete.deletedSince(since, host, port, ProtocolFields.tvId(ack))) t.accepted(host, port, ack);
        });
    }

    /** @param since 同 {@link #accepted(Context, String, int, KeyValues, int)} */
    static void rejected(Context c, String host, int port, Connection.RejectedException e, int since) {
        change(c, false, t -> {
            if (!TvDelete.deletedSince(since, host, port, e.tvId)) t.rejected(host, port, e.tvId, e.firstVisit);
        });
    }

    static List<Removed> forget(Context c, List<DeviceHistory.Entry> gone) {
        List<Removed> removed = new ArrayList<>();
        change(c, false, t -> removed.addAll(t.forget(gone)));
        return removed;
    }

    static void restore(Context c, List<Removed> removed) {
        change(c, false, t -> t.restore(removed));
    }
}
