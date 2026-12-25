package com.jinyule.mirror.sender;

import java.util.ArrayList;
import java.util.List;

/**
 * 首页电视列表（A19 / A21，纯 Java 便于单测）：把「最近使用」和这次搜索结果合并成一张表，并决定默认选中哪一台。
 * <ul>
 *   <li>按 tvId 或精确 host:port 合并；历史没有 tvId 且同 host 只有一条时按 host 合并。带 tvId 的应答：地址、端口跟随应答
 *       （手填地址除外）；老电视沿用历史端口（检视 m1 定论）。</li>
 *   <li>选中：用户手动选过 → 它（没应答也留在列表里，见 {@link #keepManual}）；否则有历史 → 历史第一条（上次用过，不管在不在场）；
 *       没有历史时只搜到一台 → 它；其他情况不选。</li>
 * </ul>
 */
final class TvList {
    private TvList() {
    }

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

        /** 是哪台：有编号用编号（两台可能记着同一个地址），没有用地址。 */
        String key() {
            return tvId != null ? tvId : target.key();
        }
    }

    static List<Item> merge(List<DeviceHistory.Entry> history, List<DeviceDiscovery.Found> found) {
        return merge(history, found, null);
    }

    /**
     * @param pinnedKey 上次手填的地址（{@link DeviceHistory#manualKey}），这一条在场照常标，但地址不跟着应答改
     */
    static List<Item> merge(List<DeviceHistory.Entry> history, List<DeviceDiscovery.Found> found, String pinnedKey) {
        List<Item> out = new ArrayList<>();
        List<DeviceDiscovery.Found> rest = new ArrayList<>(found);
        for (DeviceHistory.Entry e : history) {
            DeviceDiscovery.Found match = find(e, history, found, rest);
            if (match != null) {
                rest.remove(match);
                // 检视 m1 定论：端口跟随电视应答（带 tvId 的电视自报监听端口）；老电视（没有 tvId）沿用历史端口；
                // 手填的地址不改
                boolean follow = match.tvId != null
                        && !e.target().key().equals(DeviceHistory.pinnedFor(pinnedKey, match.tvId, found));
                // 应答里没有名字的（新电视的码不带名字）沿用历史里的
                String name = match.name.equals(match.host) ? e.name : match.name;
                out.add(new Item(Target.of(name, follow ? match.host : e.host, follow ? match.port : e.port),
                        match.tvId != null ? match.tvId : e.tvId, true, true));
            } else {
                out.add(new Item(e.target(), e.tvId, true, false));
            }
        }
        for (DeviceDiscovery.Found f : rest) {
            out.add(new Item(Target.of(f.name, f.host, f.port), f.tvId, false, true));
        }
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
        // 同 host 的历史只有一条、应答也只有一条：按 host 视为同一台（A19 单播细节；检视 m1 第 1 种情况）
        if (sameHost != null
                && history.stream().filter(e -> entry.host.equalsIgnoreCase(e.host)).count() == 1
                && found.stream().filter(f -> entry.host.equalsIgnoreCase(f.host)).count() == 1) {
            return sameHost;
        }
        return null;
    }

    /**
     * 搜到的里面去掉 {@code gone} 这几台（刚删掉的）。认法和 {@link #merge} 一样；历史里的先认，不会错拿走。
     */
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
        List<Item> same = new ArrayList<>(items);
        same.removeIf(it -> !it.target.sameAddress(t));
        if (same.size() < 2) return same.isEmpty() ? null : same.get(0);
        String here = TvNames.idAt(t.key());
        for (Item it : same) if (here != null && here.equals(it.tvId)) return it;
        for (Item it : same) if (it.tvId == null) return it;
        return null;
    }

    private static boolean ownedByHistory(List<DeviceHistory.Entry> history, String tvId) {
        for (DeviceHistory.Entry e : history) if (tvId.equals(e.tvId)) return true;
        return false;
    }

    /** 默认选中（A19）；manualKey 是用户手动选中的 {@link Item#key()}，没有时为 null。 */
    static Item select(List<Item> items, String manualKey) {
        if (manualKey != null) {
            for (Item it : items) {
                if (it.key().equals(manualKey)) return it;
            }
        }
        for (Item it : items) {
            if (it.inHistory) return it;
        }
        Item only = null;
        for (Item it : items) {
            if (it.found) {
                if (only != null) return null;
                only = it;
            }
        }
        return only;
    }

    /**
     * 检视 m8：手动选中的那台这次没应答也留在列表里（不在场，界面标「没找到」），选择不会悄悄换回历史第一条。
     * 先按 tvId 跟随新地址，再按同 key 关联；都没有 → 追加一项。
     *
     * @return 手动选中项在列表里对应的那一项；manual 为 null 时返回 null
     */
    static Item keepManual(List<Item> items, Item manual) {
        if (manual == null) return null;
        if (manual.tvId != null) {
            for (Item it : items) {
                if (manual.tvId.equals(it.tvId)) return it;
            }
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
        for (Item it : items) {
            if (it.target.key().equals(key)) return true;
        }
        return false;
    }

    /**
     * 首页选中的那台在 {@link #qrCandidates} 里用的键：有 tvId 用 tvId（扫码添加的电视码里可能有几个地址，应答可能从另一个地址回来，
     * 按地址认不上；今晚总集成接缝），否则地址加端口。
     */
    static String qrSelectKey(Item selected) {
        if (selected == null) return null;
        return selected.key();
    }

    /**
     * 能显示配对二维码的电视（DESIGN-qr-pairing §2.1）：这次应答带 pairQr ≥ 1 的才算，按「正在投屏的那台 → 首页选中的那台 →
     * 最近连过的（历史顺序）→ 其余按应答顺序」排。同一台按 tvId 或地址认（和首页列表一样）。
     *
     * @param casting  正在投屏的那台（没有为 null）
     * @param selected 首页选中的那台的键（{@link Item#key}；没有为 null）
     */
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
