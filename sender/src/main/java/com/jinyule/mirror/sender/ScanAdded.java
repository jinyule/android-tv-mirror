package com.jinyule.mirror.sender;

import android.content.Context;

import com.jinyule.mirror.proto.DiscoveryQr;

import java.util.ArrayList;
import java.util.List;

/**
 * 扫码添加的电视（WP-SCAN D-Phone）：扫到发现二维码（或从系统相机深链进来）以后，「相当于搜到了它」。
 * <ul>
 *   <li>进程内记住扫到的电视；首页列表里搜索没听到它时追加一行（同 tvId 或同地址已在列表里就不重复）。</li>
 *   <li>同 tvId 的历史条目地址跟着码走（{@link DeviceHistory#onDiscovered}，规则同搜索应答）。</li>
 *   <li>扫到后选中它（首页下次刷新时取走 {@link #takeSelection}），「开始投屏」可以直接点。</li>
 *   <li>它的地址加进下一次搜索的单播目标（跨网段时广播听不到，单播还能确认在场）。</li>
 *   <li>码里的令牌归 {@link TvTrust} 管（第 51 节）。</li>
 * </ul>
 * 只在主线程用。
 */
final class ScanAdded {
    private ScanAdded() {
    }

    /** 最多记几台（和历史上限同量级）。 */
    static final int MAX = 8;

    static final class Entry {
        final Target target;
        final String tvId;
        /** 扫到时的单调时钟毫秒。 */
        final long atMs;

        Entry(Target target, String tvId, long atMs) {
            this.target = target.withId(tvId);
            this.tvId = tvId;
            this.atMs = atMs;
        }
    }

    private static final List<Entry> entries = new ArrayList<>();
    private static TvList.Item pendingSelection;
    private static String pendingName;
    private static Target bare;
    private static String bareKey;

    /**
     * 码里有多个地址时选哪一个：和手机在同一网段的优先（按手机各个 IPv4 的前缀比较），都不在时用第一个。
     *
     * @param phoneNets 手机的 IPv4 地址和前缀长度，每项 {ip（大端 int）, prefix}
     */
    static String pickHost(List<String> hosts, List<int[]> phoneNets) {
        if (hosts.isEmpty()) return null;
        if (phoneNets != null) {
            for (String h : hosts) {
                int ip = ipv4(h);
                for (int[] n : phoneNets) {
                    int prefix = Math.max(0, Math.min(32, n[1]));
                    int mask = prefix == 0 ? 0 : -1 << (32 - prefix);
                    if ((ip & mask) == (n[0] & mask)) return h;
                }
            }
        }
        return hosts.get(0);
    }

    static int ipv4(String h) {
        String[] p = h.split("\\.");
        int ip = 0;
        for (String s : p) ip = (ip << 8) | (Integer.parseInt(s) & 0xFF);
        return ip;
    }

    /** 记住扫到的电视（同 tvId 或同地址的旧记录换掉）并排上选中；返回这台的列表项。 */
    static synchronized TvList.Item add(DiscoveryQr.Info info, String host, long nowMs) {
        TvDelete.showAgain(info.hosts, info.port, info.tvId); // 刚删掉的，扫了它的码就再显示
        Target t = Target.of(info.name, host, info.port);
        for (int i = entries.size() - 1; i >= 0; i--) {
            Entry e = entries.get(i);
            if (info.tvId != null && info.tvId.equals(e.tvId) || e.target.sameAddress(t)) entries.remove(i);
        }
        entries.add(0, new Entry(t, info.tvId, nowMs));
        while (entries.size() > MAX) entries.remove(entries.size() - 1);
        TvList.Item item = new TvList.Item(t, info.tvId, false, true);
        pendingSelection = item;
        bare = info.tvId == null ? t : null;
        bareKey = null;
        // 码里没名字（新电视的紧凑码）时不拿地址冒充名字，首页按列表里的名字或通用说法提示
        pendingName = info.name != null ? t.name : null;
        return item;
    }

    /**
     * {@code ms} 之后扫到的：刚看着它的码，算在场，直到扫到以后才开始的那一轮搜完，由那一轮说了算。
     *
     * @param ms 最近搜完的那一轮开始搜的单调时钟毫秒
     */
    static synchronized List<Entry> since(long ms) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) if (e.atMs > ms) out.add(e);
        return out;
    }

    /** 这台后来不在了：刚扫过码也不再算在场（第 71 节）。 */
    static synchronized void gone(DeviceHistory.Entry tv) {
        entries.replaceAll(e -> TvDelete.same(tv, e.target.host, e.target.port, e.tvId) ? known(e, tv, Long.MIN_VALUE) : e);
    }

    /** 又搜了一轮，{@code was} 里原来搜到的、这次没有了的：同样记住它是谁。 */
    static synchronized void searched(List<DeviceDiscovery.Found> was, List<DeviceDiscovery.Found> now) {
        for (DeviceDiscovery.Found f : was) {
            DeviceHistory.Entry tv = new DeviceHistory.Entry(f.name, f.host, f.port, f.tvId);
            if (now.stream().anyMatch(n -> n.host.equalsIgnoreCase(f.host) || TvDelete.same(tv, n.host, n.port, n.tvId))) continue;
            entries.replaceAll(e -> TvDelete.same(tv, e.target.host, e.target.port, e.tvId) ? known(e, tv, e.atMs) : e);
        }
    }

    /** 现在的码只有地址：搜到时知道的名字和编号记下来，不在了还写得出是哪台，回来了也认得。 */
    private static Entry known(Entry e, DeviceHistory.Entry tv, long atMs) {
        return new Entry(tv.target().nameIsAddress() ? e.target : tv.target(), tv.tvId != null ? tv.tvId : e.tvId, atMs);
    }

    /** 把扫到、但列表里还没有的电视追加进去，标成不在场（在场的已经由搜索结果或 {@link #since} 放进列表了）。 */
    static synchronized void addTo(List<TvList.Item> list) {
        for (Entry e : entries) {
            if (find(list, e) == null) list.add(new TvList.Item(e.target, e.tvId, false, false));
        }
    }

    /** 扫到的每一台，按历史条目的样子给（{@link TvPresence#stillOpen} 用）。 */
    static synchronized List<DeviceHistory.Entry> known() {
        List<DeviceHistory.Entry> out = new ArrayList<>();
        for (Entry e : entries) out.add(new DeviceHistory.Entry(e.target.name, e.target.host, e.target.port, e.tvId));
        return out;
    }

    private static TvList.Item find(List<TvList.Item> list, Entry e) {
        for (TvList.Item it : list) {
            if (e.tvId != null && e.tvId.equals(it.tvId)) return it;
        }
        return TvList.at(list, e.target);
    }

    /**
     * 取走排着的选中（只取一次）。列表里同 tvId 的那一项优先（历史里有这台时用历史那一行，不出两行）。
     */
    static synchronized TvList.Item takeSelection(List<TvList.Item> list) {
        TvList.Item it = pick(list);
        if (it != null && bare != null) bareKey = it.key();
        return it;
    }

    /**
     * 扫的码不带编号、还没问出那里现在是哪台：选中的那一行（{@code key}）只是按地址认的，可能过时。用户正对着这台电视，
     * 投它就按扫到的地址连，不带编号，连上由电视说自己是谁（第 70 节）。别的目标原样返回。
     */
    static synchronized Target asScanned(Target t) {
        String key = t.tvId != null ? t.tvId : t.key();
        return bare == null || !key.equals(bareKey) ? t : Target.of(t.nameIsAddress() ? null : t.name, bare.host, bare.port);
    }

    /**
     * 搜完一轮，看刚扫的那个地址上答话的是哪台。{@code picked} 是首页现在选中的那一行：还是扫码选中的那一行才换，
     * 用户另选了的不抢。没问出来，或者不用换，原样返回。
     */
    static synchronized TvList.Item settle(Context ctx, List<DeviceDiscovery.Found> answers, TvList.Item picked) {
        for (DeviceDiscovery.Found f : answers) {
            if (bare == null || f.tvId == null || !bare.key().equals(Target.key(f.host, f.port))) continue;
            TvTrust.heard(ctx, f.host, f.port, f.tvId);
            boolean still = picked != null && picked.key().equals(bareKey);
            started();
            return still ? new TvList.Item(Target.of(f.name, f.host, f.port), f.tvId, false, true) : picked;
        }
        return picked;
    }

    /** 开始投了：之后由连上的那台说了算。 */
    static synchronized void started() {
        bare = null;
        bareKey = null;
    }

    /** 刚扫的码不带编号，那个地址上记着的又是有编号的：要再问一声那里现在是谁。返回要问的地址，不用问时 null。 */
    static synchronized String unsure(List<DeviceHistory.Entry> history) {
        for (DeviceHistory.Entry e : history) {
            if (bare != null && e.tvId != null && TvDelete.same(e, bare.host, bare.port, null)) return bare.host;
        }
        return null;
    }

    private static TvList.Item pick(List<TvList.Item> list) {
        TvList.Item p = pendingSelection;
        pendingSelection = null;
        if (p == null) return null;
        for (TvList.Item it : list) {
            if (p.tvId != null && p.tvId.equals(it.tvId)) return it;
        }
        TvList.Item at = TvList.at(list, p.target);
        return at != null ? at : p;
    }

    /** 刚扫到的电视名（首页轻提示用，只取一次）；没有（或码里没带名字）时 null。 */
    static synchronized String takeAddedName() {
        String n = pendingName;
        pendingName = null;
        return n;
    }

    /** 下一次搜索要单播的地址。 */
    static synchronized List<String> hosts() {
        List<String> out = new ArrayList<>();
        for (Entry e : entries) if (!out.contains(e.target.host)) out.add(e.target.host);
        return out;
    }

    /** 用户删了这几台：扫到时记的也去掉，返回去掉的（撤销用）。 */
    static synchronized List<Entry> remove(List<DeviceHistory.Entry> gone) {
        List<Entry> removed = new ArrayList<>();
        for (Entry e : entries) if (TvDelete.anySame(gone, e.target, e.tvId)) removed.add(e);
        entries.removeAll(removed);
        if (pendingSelection != null && TvDelete.anySame(gone, pendingSelection)) pendingSelection = null;
        return removed;
    }

    static synchronized void restore(List<Entry> removed) {
        for (Entry e : removed) {
            boolean again = false; // 这期间又扫了一次
            for (Entry now : entries) again |= e.tvId != null && e.tvId.equals(now.tvId) || now.target.sameAddress(e.target);
            if (!again && entries.size() < MAX) entries.add(e);
        }
    }

    /** 单测用。 */
    static synchronized void clear() {
        entries.clear();
        pendingSelection = null;
        pendingName = null;
        started();
    }
}
