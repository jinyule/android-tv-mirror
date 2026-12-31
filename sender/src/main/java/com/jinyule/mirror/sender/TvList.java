package com.jinyule.mirror.sender;

import java.util.ArrayList;
import java.util.List;

/** 首页电视列表（A19 / A21）。按 tvId 或精确地址合并；没有编号时可用唯一 host 匹配。
 * 默认优先保留手选项，其次取最近历史；两者都没有时只自动选中唯一在场的电视。
 */
final class TvList {
    private TvList() {}

    static final class Item {
        final Target target;
        final String tvId;
        final boolean inHistory;
        /** 在场：这次搜索收到了它的应答，或 {@link TvPresence} 确认过。 */
        final boolean found;

        Item(Target target, String tvId, boolean inHistory, boolean found) {
            this.target = target.withId(tvId);
            this.tvId = tvId;
            this.inHistory = inHistory;
            this.found = found;
        }

        /** 两台可能记着同一个地址，优先用编号。 */
        String key() { return tvId != null ? tvId : target.key(); }

        DeviceHistory.Entry entry() {
            return new DeviceHistory.Entry(target.name, target.host, target.port, tvId);
        }
    }

    static List<Item> merge(List<DeviceHistory.Entry> history, List<DeviceDiscovery.Found> found) {
        return merge(history, found, null);
    }

    /** 带编号时地址和端口跟随应答，手填地址 pinnedKey 和老电视例外。 */
    static List<Item> merge(List<DeviceHistory.Entry> history, List<DeviceDiscovery.Found> found, String pinnedKey) {
        List<Item> out = new ArrayList<>();
        List<DeviceDiscovery.Found> rest = new ArrayList<>(found);
        for (DeviceHistory.Entry e : history) {
            DeviceDiscovery.Found match = find(e, history, found, rest);
            if (match == null) {
                out.add(new Item(e.target(), e.tvId, true, false));
                continue;
            }
            rest.remove(match);
            boolean follow = match.tvId != null && !e.target().key().equals(DeviceHistory.pinnedFor(pinnedKey, match.tvId, found));
            // 新电视的码不带名字，应答只含地址时沿用历史名字。
            String name = match.name.equals(match.host) ? e.name : match.name;
            out.add(new Item(Target.of(name, follow ? match.host : e.host, follow ? match.port : e.port),
                    match.tvId != null ? match.tvId : e.tvId, true, true));
        }
        for (DeviceDiscovery.Found f : rest) out.add(new Item(Target.of(f.name, f.host, f.port), f.tvId, false, true));
        return out;
    }

    private static DeviceDiscovery.Found find(DeviceHistory.Entry entry, List<DeviceHistory.Entry> history,
            List<DeviceDiscovery.Found> found, List<DeviceDiscovery.Found> remaining) {
        if (entry.tvId != null) {
            for (DeviceDiscovery.Found f : remaining) if (entry.tvId.equals(f.tvId)) return f;
        }
        DeviceDiscovery.Found sameHost = null;
        for (DeviceDiscovery.Found f : remaining) {
            if (!entry.host.equalsIgnoreCase(f.host)) continue;
            if (f.port == entry.port && (entry.tvId == null || f.tvId == null && isAt(entry, history))) return f;
            if (entry.tvId == null && (f.tvId == null || !ownedByHistory(history, f.tvId))) sameHost = f;
        }
        return sameHost != null && history.stream().filter(e -> entry.host.equalsIgnoreCase(e.host)).count() == 1
                && found.stream().filter(f -> entry.host.equalsIgnoreCase(f.host)).count() == 1 ? sameHost : null;
    }

    /** 从搜索结果去掉刚删除的电视，沿用 merge 的匹配规则，保留的历史项优先认领。 */
    static List<DeviceDiscovery.Found> without(List<DeviceHistory.Entry> gone, List<DeviceHistory.Entry> history,
            List<DeviceDiscovery.Found> found) {
        List<DeviceHistory.Entry> all = new ArrayList<>(history);
        all.addAll(gone);
        List<DeviceDiscovery.Found> free = new ArrayList<>(found);
        for (DeviceHistory.Entry e : history) free.remove(find(e, all, found, free));
        List<DeviceDiscovery.Found> out = new ArrayList<>(found);
        for (DeviceHistory.Entry e : gone) {
            DeviceDiscovery.Found f = find(e, all, found, free);
            free.remove(f);
            out.remove(f);
        }
        return out;
    }

    /** 只知道地址、不知道编号的那台能不能算是 {@code e}：那个地址还记着别的电视时，只认刚在那里答过话的（第 70 节）。 */
    private static boolean isAt(DeviceHistory.Entry e, List<DeviceHistory.Entry> history) {
        return DeviceHistory.countAt(history, e.host, e.port) < 2 || e.tvId.equals(TvNames.idAt(Target.key(e.host, e.port)));
    }

    /**
     * 列表里哪一行是 {@code t}（没有编号的只按地址）。几台写着同一个地址时：刚在那里答过话的 → 不知道编号的那一行；都没有就是
     * 认不准，返回 null。写着「在线」不算：没听到应答时，那是端口连得上、再照凭证猜的，可能是另一台。
     */
    static Item at(List<Item> items, Target t) {
        Item first = null, anonymous = null;
        String here = null;
        boolean multiple = false;
        for (Item it : items) {
            if (!it.target.sameAddress(t)) continue;
            if (first == null) first = it;
            else if (!multiple) {
                multiple = true;
                here = TvNames.idAt(t.key());
                if (here != null && here.equals(first.tvId)) return first;
            }
            if (here != null && here.equals(it.tvId)) return it;
            if (it.tvId == null && anonymous == null) anonymous = it;
        }
        return multiple ? anonymous : first;
    }

    private static boolean ownedByHistory(List<DeviceHistory.Entry> history, String tvId) {
        for (DeviceHistory.Entry e : history) if (tvId.equals(e.tvId)) return true;
        return false;
    }

    /** 默认选中（A19）；manualKey 是用户手动选中的 {@link Item#key()}，没有时为 null。 */
    static Item select(List<Item> items, String manualKey) {
        if (manualKey != null) {
            for (Item it : items) if (it.key().equals(manualKey)) return it;
        }
        Item only = null;
        int found = 0;
        for (Item it : items) {
            if (it.inHistory) return it;
            if (!it.found) continue;
            only = it;
            found++;
        }
        return found == 1 ? only : null;
    }

    /** 先按 tvId 跟随新地址，再按地址找；未应答的手选项仍留在列表，不能悄悄改选历史首项。 */
    static Item keepManual(List<Item> items, Item manual) {
        if (manual == null) return null;
        if (manual.tvId != null) {
            for (Item it : items) if (manual.tvId.equals(it.tvId)) return it;
        }
        Item at = at(items, manual.target);
        if (at != null) return at;
        Item kept = new Item(manual.target, manual.tvId, manual.inHistory, false);
        items.add(kept);
        return kept;
    }

    /** 列表里有没有这个地址（{@link Target#key}）。 */
    static boolean contains(List<Item> items, String key) {
        if (key == null) return false;
        for (Item it : items) if (it.target.key().equals(key)) return true;
        return false;
    }

    /** 扫码时可能有多个地址，应答地址不同时优先用 tvId。 */
    static String qrSelectKey(Item selected) { return selected == null ? null : selected.key(); }

    /** 只收 pairQr ≥ 1 的应答。先排正在投屏、手选、最近历史，再排其余应答（DESIGN-qr-pairing §2.1）。 */
    static List<VdBuiltinUi.QrTv> qrCandidates(List<DeviceDiscovery.Found> found, Target casting, String selected,
            List<DeviceHistory.Entry> history) {
        List<DeviceDiscovery.Found> left = new ArrayList<>();
        for (DeviceDiscovery.Found f : found) if (f.pairQr >= 1) left.add(f);
        List<DeviceDiscovery.Found> out = new ArrayList<>();
        if (casting != null) take(left, out, f -> casting.sameAddress(Target.of(f.name, f.host, f.port)));
        if (selected != null) take(left, out, f -> selected.equals(Target.key(f.host, f.port))
                || f.tvId != null && selected.equals(f.tvId));
        for (DeviceHistory.Entry e : history) {
            take(left, out, f -> e.tvId != null && e.tvId.equals(f.tvId)
                    || Target.key(e.host, e.port).equals(Target.key(f.host, f.port)));
        }
        out.addAll(left);
        List<VdBuiltinUi.QrTv> tvs = new ArrayList<>();
        for (DeviceDiscovery.Found f : out) {
            // 这个名字只给人看（选电视、「请在某某上…」），不发给电视
            tvs.add(new VdBuiltinUi.QrTv(TvNames.show(Target.of(f.name, f.host, f.port), f.tvId), f.host, f.port, f.tvId));
        }
        return tvs;
    }

    private static void take(List<DeviceDiscovery.Found> from, List<DeviceDiscovery.Found> to,
            java.util.function.Predicate<DeviceDiscovery.Found> match) {
        for (java.util.Iterator<DeviceDiscovery.Found> it = from.iterator(); it.hasNext(); ) {
            DeviceDiscovery.Found f = it.next();
            if (match.test(f)) {
                to.add(f);
                it.remove();
                return;
            }
        }
    }
}
