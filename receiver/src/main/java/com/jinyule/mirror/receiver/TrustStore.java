package com.jinyule.mirror.receiver;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;
import com.jinyule.mirror.proto.TrustProof;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 电视记住的手机（BEHAVIOR-SPEC 第 51 节）：第一次扫码或在电视上按过「确认」以后就记住，下次不再问。
 * 纯逻辑，存取交给 {@link TextStorage}；系统时间由调用方传入（毫秒）。线程安全。
 * <ul>
 *   <li>每台记：id、密钥（老手机没有，为空串，只能按 id 认）、用过的最大计数、最后一次投屏的系统时间、名字；</li>
 *   <li>最多 {@link #MAX} 台，满了去掉最久没用的；{@link #UNUSED_MS} 没用的不认了（系统时间不可信时照认）。电视的系统时间会跳，
 *       所以不马上删：连着 {@link #STALE_CHECKS} 次以上都判过期、前后跨过 {@link #STALE_SPAN_MS}（按单调时钟）才删，
 *       中间有一次没过期就重新数。时间调回来的话照旧认；</li>
 *   <li>有密钥的手机必须带对证明、计数比上次大，否则是 {@link Verdict#DISPUTED}（抄了 id 来的、重放、装成老版本），
 *       调用方当成另一台陌生设备。</li>
 * </ul>
 */
final class TrustStore {
    enum Verdict { UNKNOWN, KNOWN, DISPUTED }

    static final int MAX = 20;
    static final long UNUSED_MS = 90L * 24 * 3600 * 1000;
    static final int STALE_CHECKS = 3;
    static final long STALE_SPAN_MS = 24L * 3600 * 1000;

    private static final class Phone {
        final String id;
        String name;
        String key;
        long ctr;
        /** 0 = 记的时候系统时间不可信。 */
        long lastWallMs;
        /** 连着判了几次过期、从什么时候（单调时钟）开始；不存盘，重启后重新数。 */
        int staleChecks;
        long staleSinceMs;

        Phone(String id) {
            this.id = id;
        }
    }

    private final TextStorage storage;
    private final String tvId;
    /** 最近用过的在前。 */
    private final List<Phone> phones = new ArrayList<Phone>();

    TrustStore(TextStorage storage, String tvId) {
        this.storage = storage;
        this.tvId = tvId;
        parse(storage.load());
    }

    Verdict check(String id, TrustProof.Proof proof, long wallMs) {
        return check(id, proof, wallMs, Protocol.nowUs() / 1000L);
    }

    /**
     * 这台手机认不认得。证明对的会当场把计数记下来（同一个证明第二次就不算了），写进闪存才返回：握手线程调，不能在主线程。
     * 太久没用的先验证明再说不认识，免得抄了 id 的混成「新手机」。
     */
    synchronized Verdict check(String id, TrustProof.Proof proof, long wallMs, long nowMs) {
        expire(wallMs, nowMs);
        Phone p = find(id);
        if (p == null) return Verdict.UNKNOWN;
        if (!p.key.isEmpty()) {
            if (!TrustProof.verify(proof, p.key, tvId, id) || proof.ctr <= p.ctr) return Verdict.DISPUTED;
            p.ctr = proof.ctr;
            storage.saveNow(text());
        }
        return stale(p, wallMs) ? Verdict.UNKNOWN : Verdict.KNOWN;
    }

    /** 还记着它（不管过没过期）。 */
    synchronized boolean has(String id) {
        return find(id) != null;
    }

    /** 记得它、但还没有密钥，而它现在能用密钥了（老手机升级）：该补发一把。 */
    synchronized boolean needsKey(String id, TrustProof.Proof proof) {
        Phone p = find(id);
        return p != null && p.key.isEmpty() && proof.version >= 1;
    }

    /** 记住（或换掉旧记录）。key 为空串 = 老手机。 */
    synchronized void remember(String id, String name, String key, long wallMs) {
        if (!usableId(id)) return;
        Phone p = find(id);
        if (p != null) phones.remove(p);
        p = new Phone(id);
        p.key = TrustProof.isValidKey(key) ? key : "";
        used(p, name, wallMs);
    }

    /** 又投了一次：更新名字和最后使用时间。 */
    synchronized void touch(String id, String name, long wallMs) {
        Phone p = find(id);
        if (p == null) return;
        phones.remove(p);
        used(p, name, wallMs);
    }

    private void used(Phone p, String name, long wallMs) {
        p.name = TakeoverPolicy.sanitizeName(name, "");
        p.lastWallMs = trusted(wallMs) ? wallMs : 0;
        p.staleChecks = 0;
        phones.add(0, p);
        while (phones.size() > MAX) phones.remove(phones.size() - 1);
        save();
    }

    /** 名单上的一台（{@link #list}）。不写 toString：id 不能进日志。 */
    static final class Item {
        final String id;
        /** 可能是空串（手机没报名字）。 */
        final String name;
        /** 上次投屏的系统时间；0 = 当时系统时间不可信。 */
        final long lastWallMs;

        Item(String id, String name, long lastWallMs) {
            this.id = id;
            this.name = name;
            this.lastWallMs = lastWallMs;
        }
    }

    /** 现在记着的手机，最近用过的在前；和 {@link #count} 一样，过期还没删的也在里面。 */
    synchronized List<Item> list() {
        List<Item> l = new ArrayList<Item>();
        for (Phone p : phones) l.add(new Item(p.id, p.name, p.lastWallMs));
        return l;
    }

    /** 只忘掉这一台，别的记录不动。 */
    synchronized void forget(String id) {
        Phone p = find(id);
        if (p == null) return;
        phones.remove(p);
        save();
    }

    /** 记着几台；过期还没删的也算，免得有记录却没法清。 */
    synchronized int count() {
        return phones.size();
    }

    synchronized void clear() {
        phones.clear();
        save();
    }

    private static boolean trusted(long wallMs) {
        return wallMs >= WaitingPage.MIN_TRUSTED_WALL_MS;
    }

    private static boolean stale(Phone p, long wallMs) {
        return trusted(wallMs) && p.lastWallMs > 0 && wallMs - p.lastWallMs > UNUSED_MS;
    }

    private void expire(long wallMs, long nowMs) {
        boolean changed = false;
        for (Iterator<Phone> it = phones.iterator(); it.hasNext(); ) {
            Phone p = it.next();
            if (!stale(p, wallMs)) {
                p.staleChecks = 0;
                continue;
            }
            if (p.staleChecks++ == 0) p.staleSinceMs = nowMs;
            if (p.staleChecks >= STALE_CHECKS && nowMs - p.staleSinceMs >= STALE_SPAN_MS) {
                it.remove();
                changed = true;
            }
        }
        if (changed) save();
    }

    private Phone find(String id) {
        if (!usableId(id)) return null;
        for (Phone p : phones) if (p.id.equals(id)) return p;
        return null;
    }

    /** 手机自报的 id；没带、太长（超过 64 字）、带怪字符的当成没有 id，返回空串。 */
    static String idOrNone(String id) {
        return usableId(id) ? id : "";
    }

    /** 能记的 id：和 tvId 同一套字符规则（手机用的是 UUID）。 */
    static boolean usableId(String id) {
        return ProtocolFields.isValidTvId(id);
    }

    // 每行一台：id \t 密钥 \t 计数 \t 最后使用 \t 名字
    private void save() {
        storage.save(text());
    }

    private String text() {
        StringBuilder sb = new StringBuilder();
        for (Phone p : phones) {
            sb.append(p.id).append('\t').append(p.key).append('\t').append(p.ctr).append('\t').append(p.lastWallMs)
                    .append('\t').append(p.name).append('\n');
        }
        return sb.toString();
    }

    private void parse(String text) {
        if (text == null) return;
        for (String line : text.split("\n")) {
            String[] f = line.split("\t", -1);
            if (f.length != 5 || !usableId(f[0]) || find(f[0]) != null) continue;
            // 密钥坏了的整条不要：退回「只认 id」会变松
            if (!f[1].isEmpty() && !TrustProof.isValidKey(f[1])) continue;
            Phone p = new Phone(f[0]);
            try {
                p.ctr = Long.parseLong(f[2]);
                p.lastWallMs = Long.parseLong(f[3]);
            } catch (NumberFormatException e) {
                continue;
            }
            p.key = f[1];
            p.name = f[4];
            if (phones.size() < MAX) phones.add(p);
        }
    }
}
