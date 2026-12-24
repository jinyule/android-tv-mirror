package com.jinyule.mirror.sender;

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
            this.target = target;
            this.tvId = tvId;
            this.atMs = atMs;
        }
    }

    private static final List<Entry> entries = new ArrayList<>();
    private static TvList.Item pendingSelection;
    private static String pendingName;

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
            if (it.target.sameAddress(e.target)) return it;
        }
        return null;
    }

    /**
     * 取走排着的选中（只取一次）。列表里同 tvId 的那一项优先（历史里有这台时用历史那一行，不出两行）。
     */
    static synchronized TvList.Item takeSelection(List<TvList.Item> list) {
        TvList.Item p = pendingSelection;
        pendingSelection = null;
        if (p == null) return null;
        for (TvList.Item it : list) {
            if (p.tvId != null && p.tvId.equals(it.tvId)) return it;
        }
        for (TvList.Item it : list) {
            if (it.target.sameAddress(p.target)) return it;
        }
        return p;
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
    }
}
