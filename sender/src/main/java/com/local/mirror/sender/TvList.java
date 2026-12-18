package com.local.mirror.sender;

import java.util.ArrayList;
import java.util.List;

/**
 * 首页电视列表（A19 / A21，纯 Java 便于单测）：把「最近使用」和这次搜索结果合并成一张表，并决定默认选中哪一台。
 * <ul>
 *   <li>合并：同一台电视只出现一次——双方都有 tvId 时按 tvId，否则按 host（不按 host:port，A19 单播细节）；
 *       名字用搜索应答里的（已去前缀），端口沿用历史条目（它是投屏成功过的）。</li>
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
            DeviceDiscovery.Found match = null;
            for (DeviceDiscovery.Found f : rest) {
                boolean sameId = e.tvId != null && e.tvId.equals(f.tvId);
                boolean sameHost = e.host.equalsIgnoreCase(f.host)
                        && (e.tvId == null || f.tvId == null || e.tvId.equals(f.tvId));
                if (sameId || sameHost) {
                    match = f;
                    break;
                }
            }
            if (match != null) {
                rest.remove(match);
                // tvId 相同但地址变了（电视换了 IP）：地址跟着应答走
                String host = match.host;
                out.add(new Item(Target.of(match.name, host, e.port), match.tvId != null ? match.tvId : e.tvId,
                        true, true));
            } else {
                out.add(new Item(e.target(), e.tvId, true, false));
            }
        }
        for (DeviceDiscovery.Found f : rest) {
            out.add(new Item(Target.of(f.name, f.host, f.port), f.tvId, false, true));
        }
        return out;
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
     * 列表里有同 key 的 → 用它；双方都有 tvId 且相同（电视换了地址）→ 用列表里那一项；都没有 → 追加一项。
     *
     * @return 手动选中项在列表里对应的那一项；manual 为 null 时返回 null
     */
    static Item keepManual(List<Item> items, Item manual) {
        if (manual == null) return null;
        for (Item it : items) {
            if (it.key().equals(manual.key())) return it;
        }
        if (manual.tvId != null) {
            for (Item it : items) {
                if (manual.tvId.equals(it.tvId)) return it;
            }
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
