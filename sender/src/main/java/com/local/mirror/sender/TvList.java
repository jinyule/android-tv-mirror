package com.local.mirror.sender;

import java.util.ArrayList;
import java.util.List;

/**
 * 首页电视列表（A19 / A21，纯 Java 便于单测）：把「最近使用」和这次搜索结果合并成一张表，并决定默认选中哪一台。
 * <ul>
 *   <li>按 tvId 或精确 host:port 合并。旧版无 tvId 且 host 唯一时，按 A19 沿用历史转发端口。</li>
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
        /** 这次搜索收到了它的应答（在场）。 */
        final boolean found;

        Item(Target target, String tvId, boolean inHistory, boolean found) {
            this.target = target;
            this.tvId = tvId;
            this.inHistory = inHistory;
            this.found = found;
        }

        String key() {
            return target.key();
        }
    }

    static List<Item> merge(List<DeviceHistory.Entry> history, List<DeviceDiscovery.Found> found) {
        List<Item> out = new ArrayList<>();
        List<DeviceDiscovery.Found> rest = new ArrayList<>(found);
        for (DeviceHistory.Entry e : history) {
            DeviceDiscovery.Found match = find(e, history, found, rest);
            if (match != null) {
                rest.remove(match);
                boolean identified = match.tvId != null;
                out.add(new Item(Target.of(match.name, match.host, identified ? match.port : e.port),
                        identified ? match.tvId : e.tvId, true, true));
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
        DeviceDiscovery.Found legacy = null;
        for (DeviceDiscovery.Found f : remaining) {
            if (!entry.host.equalsIgnoreCase(f.host)) continue;
            if (f.port == entry.port && (entry.tvId == null || f.tvId == null)) return f;
            if (f.tvId == null && entry.tvId == null) legacy = f;
        }
        if (legacy != null
                && history.stream().filter(e -> entry.host.equalsIgnoreCase(e.host)).count() == 1
                && found.stream().filter(f -> entry.host.equalsIgnoreCase(f.host)).count() == 1) {
            return legacy;
        }
        return null;
    }

    /** 默认选中（A19）；manualKey 是用户手动选中的 {@link Target#key()}，没有时为 null。 */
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
        for (Item it : items) {
            if (it.key().equals(manual.key())) return it;
        }
        Item kept = new Item(manual.target, manual.tvId, manual.inHistory, false);
        items.add(kept);
        return kept;
    }

    /** 列表里是否有手动选中的那一台（被选中的那台从列表消失时退回自动选中）。 */
    static boolean contains(List<Item> items, String key) {
        if (key == null) return false;
        for (Item it : items) {
            if (it.key().equals(key)) return true;
        }
        return false;
    }
}
