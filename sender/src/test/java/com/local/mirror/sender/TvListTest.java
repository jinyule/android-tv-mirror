package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** A19 / A21：列表合并（按 host / tvId）与默认选中。 */
public class TvListTest {
    private static final String ID_A = "11111111-1111-1111-1111-111111111111";
    private static final String ID_B = "22222222-2222-2222-2222-222222222222";

    private static List<DeviceHistory.Entry> hist(DeviceHistory.Entry... e) {
        return new ArrayList<>(Arrays.asList(e));
    }

    private static List<DeviceDiscovery.Found> found(DeviceDiscovery.Found... f) {
        return new ArrayList<>(Arrays.asList(f));
    }

    @Test
    public void mergeByHostNotPort() {
        // 历史里用的是中转端口，搜到的是老电视（没有 tvId）的 27183：按 host 视为同一台，只出现一次。
        // 检视 m1 定论：带 tvId 的应答端口跟随应答（见 tvIdReplyPortReplacesLegacyPort）；老电视没有身份，沿用历史端口
        List<TvList.Item> l = TvList.merge(
                hist(new DeviceHistory.Entry("客厅", "192.168.1.96", 5555)),
                found(new DeviceDiscovery.Found("镜投-客厅电视", "192.168.1.96", 27183, null)));
        assertEquals(1, l.size());
        assertTrue(l.get(0).found);
        assertTrue(l.get(0).inHistory);
        assertEquals("名字用应答里的（去前缀）", "客厅电视", l.get(0).target.name);
        assertEquals("老电视沿用历史端口", 5555, l.get(0).target.port);
    }

    @Test
    public void historyNotFoundAndNewFound() {
        List<TvList.Item> l = TvList.merge(
                hist(new DeviceHistory.Entry("卧室", "192.168.1.12", 27183)),
                found(new DeviceDiscovery.Found("客厅", "192.168.1.11", 27183, null)));
        assertEquals(2, l.size());
        assertEquals("卧室", l.get(0).target.name);
        assertFalse(l.get(0).found);
        assertEquals("客厅", l.get(1).target.name);
        assertFalse(l.get(1).inHistory);
    }

    @Test
    public void mergeByTvIdFollowsNewAddress() {
        // 电视换了 IP：同 tvId，地址跟着应答
        List<TvList.Item> l = TvList.merge(
                hist(new DeviceHistory.Entry("客厅", "192.168.1.11", 27183, ID_A)),
                found(new DeviceDiscovery.Found("客厅", "192.168.1.96", 27183, ID_A)));
        assertEquals(1, l.size());
        assertEquals("192.168.1.96", l.get(0).target.host);
        assertTrue(l.get(0).found);
    }

    @Test
    public void sameHostDifferentTvIdIsDifferentTv() {
        List<TvList.Item> l = TvList.merge(
                hist(new DeviceHistory.Entry("旧电视", "192.168.1.11", 27183, ID_A)),
                found(new DeviceDiscovery.Found("新电视", "192.168.1.11", 27183, ID_B)));
        assertEquals(2, l.size());
        assertFalse("历史那台不在场", l.get(0).found);
    }

    @Test
    public void selectionRules() {
        List<TvList.Item> l = TvList.merge(
                hist(new DeviceHistory.Entry("上次", "10.0.0.1", 27183), new DeviceHistory.Entry("更早", "10.0.0.2", 27183)),
                found(new DeviceDiscovery.Found("新的", "10.0.0.3", 27183, null)));
        // 没有手动选择：上次用过的（不管在不在场）
        assertEquals("上次", TvList.select(l, null).target.name);
        // 手动选择优先
        assertEquals("新的", TvList.select(l, Target.key("10.0.0.3", 27183)).target.name);
        // 手动选中的那台不在列表里 → 退回自动选中
        assertEquals("上次", TvList.select(l, Target.key("10.0.0.9", 27183)).target.name);
    }

    @Test
    public void noHistory() {
        List<DeviceHistory.Entry> none = Collections.emptyList();
        assertNull("一台都没有 → 不选", TvList.select(TvList.merge(none, found()), null));
        assertEquals("只搜到一台 → 自动选中", "甲",
                TvList.select(TvList.merge(none, found(new DeviceDiscovery.Found("甲", "10.0.0.1", 27183, null))), null)
                        .target.name);
        assertNull("搜到多台 → 不选", TvList.select(TvList.merge(none, found(
                new DeviceDiscovery.Found("甲", "10.0.0.1", 27183, null),
                new DeviceDiscovery.Found("乙", "10.0.0.2", 27183, null))), null));
    }

    @Test
    public void foundNameFallsBackToAddress() {
        DeviceDiscovery.Found f = new DeviceDiscovery.Found("镜投-", "10.0.0.5", 27183, null);
        assertEquals("10.0.0.5", f.name);
    }

    /** 检视 m8：手动选中的那台这次没应答 → 留在列表里（不在场），仍是选中项，不换回历史第一条。 */
    @Test
    public void manualSelectionSurvivesMissedSearch() {
        List<TvList.Item> first = TvList.merge(
                hist(new DeviceHistory.Entry("A", "192.168.1.10", 27183)),
                found(new DeviceDiscovery.Found("B", "192.168.1.20", 27183, null)));
        TvList.Item manual = first.get(1);
        assertEquals("B", manual.target.name);
        List<TvList.Item> again = TvList.merge(hist(new DeviceHistory.Entry("A", "192.168.1.10", 27183)), found());
        TvList.Item kept = TvList.keepManual(again, manual);
        assertEquals(2, again.size());
        assertFalse(kept.found);
        assertEquals("B", TvList.select(again, kept.key()).target.name);
    }

    @Test
    public void manualSelectionFollowsTvIdToNewAddress() {
        TvList.Item manual = new TvList.Item(Target.of("B", "192.168.1.20", 27183), ID_B, false, true);
        List<TvList.Item> now = TvList.merge(hist(),
                found(new DeviceDiscovery.Found("B", "192.168.1.21", 27183, ID_B)));
        TvList.Item kept = TvList.keepManual(now, manual);
        assertEquals(1, now.size());
        assertEquals("192.168.1.21", kept.target.host);
        assertNull(TvList.keepManual(now, null));
    }

    @Test
    public void manualSelectionStillPresentIsReused() {
        List<TvList.Item> l = TvList.merge(hist(new DeviceHistory.Entry("A", "192.168.1.10", 27183)), found());
        TvList.Item manual = new TvList.Item(Target.of("A", "192.168.1.10", 27183), null, true, false);
        assertTrue(TvList.keepManual(l, manual) == l.get(0));
        assertEquals(1, l.size());
    }
    @Test
    public void tvIdUpdatesPortButOtherPortsStayDistinct() {
        List<TvList.Item> l = TvList.merge(
                hist(new DeviceHistory.Entry("乙", "192.0.2.40", 27185),
                        new DeviceHistory.Entry("甲", "192.0.2.40", 27187, ID_A)),
                found(new DeviceDiscovery.Found("甲", "192.0.2.40", 27183, ID_A)));
        assertEquals(2, l.size());
        assertEquals(27185, l.get(0).target.port);
        assertFalse(l.get(0).found);
        assertEquals(27183, l.get(1).target.port);
        assertTrue(l.get(1).found);
    }

    @Test
    public void matchExactPortWhenLegacyHostIsAmbiguous() {
        List<TvList.Item> l = TvList.merge(
                hist(new DeviceHistory.Entry("甲", "192.0.2.40", 27185),
                        new DeviceHistory.Entry("乙", "192.0.2.40", 27183)),
                found(new DeviceDiscovery.Found("乙", "192.0.2.40", 27183, null)));
        assertFalse(l.get(0).found);
        assertTrue(l.get(1).found);
    }

    /** 检视 m1：老历史没有 tvId、同 host 只有一条，应答带 tvId → 同一台，端口跟随应答。 */
    @Test
    public void tvIdReplyPortReplacesLegacyPort() {
        List<TvList.Item> l = TvList.merge(
                hist(new DeviceHistory.Entry("客厅", "192.168.1.96", 5555)),
                found(new DeviceDiscovery.Found("镜投-客厅电视", "192.168.1.96", 27183, ID_A)));
        assertEquals(1, l.size());
        assertTrue(l.get(0).found);
        assertEquals(27183, l.get(0).target.port);
        assertEquals(ID_A, l.get(0).tvId);
    }

    /** 应答的 tvId 属于历史里另一条时，没有 tvId 的同 host 条目不抢它。 */
    @Test
    public void legacyEntryDoesNotStealKnownTvId() {
        List<TvList.Item> l = TvList.merge(
                hist(new DeviceHistory.Entry("旧", "192.0.2.40", 5555),
                        new DeviceHistory.Entry("甲", "192.0.2.41", 27183, ID_A)),
                found(new DeviceDiscovery.Found("甲", "192.0.2.40", 27183, ID_A)));
        assertEquals(2, l.size());
        assertFalse(l.get(0).found);
        assertTrue(l.get(1).found);
        assertEquals("192.0.2.40", l.get(1).target.host);
    }
}
