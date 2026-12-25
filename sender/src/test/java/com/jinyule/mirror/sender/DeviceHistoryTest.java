package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class DeviceHistoryTest {
    @Test
    public void mergeMovesToFrontAndKeepsName() {
        String raw = DeviceHistory.merge("", "示例电视", "192.168.1.11", 27183);
        raw = DeviceHistory.merge(raw, "备用电视", "192.168.1.12", 27183);
        // 手动输入地址时没有名字：沿用历史里的名字
        raw = DeviceHistory.merge(raw, null, "192.168.1.11", 27183);
        List<DeviceHistory.Entry> l = DeviceHistory.parse(raw);
        assertEquals(2, l.size());
        assertEquals("示例电视", l.get(0).name);
        assertEquals("192.168.1.11:27183", l.get(0).address());
        assertEquals("备用电视", l.get(1).name);
    }

    @Test
    public void mergeKeepsAtMost8() {
        String raw = "";
        for (int i = 1; i <= 10; i++) raw = DeviceHistory.merge(raw, "tv" + i, "10.0.0." + i, 27183);
        List<DeviceHistory.Entry> l = DeviceHistory.parse(raw);
        assertEquals(8, l.size());
        assertEquals("tv10", l.get(0).name);
    }

    @Test
    public void missingTargetLeavesHistoryUnchanged() {
        // S2：授权对话框期间 Activity 被重建，pendingHost/pendingName 丢失后以 null 调进来
        String raw = DeviceHistory.merge("", "示例电视", "192.168.1.11", 27183);
        assertEquals(raw, DeviceHistory.merge(raw, null, null, 0));
        assertEquals(raw, DeviceHistory.merge(raw, null, "", 27183));
    }

    @Test
    public void deviceIdValidation() {
        assertEquals(true, DeviceHistory.isDeviceId(java.util.UUID.randomUUID().toString()));
        assertEquals(false, DeviceHistory.isDeviceId(null));
        assertEquals(false, DeviceHistory.isDeviceId(""));
        assertEquals(false, DeviceHistory.isDeviceId("not-a-uuid"));
    }

    private static final String ID_A = "11111111-1111-1111-1111-111111111111";
    private static final String ID_B = "22222222-2222-2222-2222-222222222222";

    @Test
    public void displayNameStripsLegacyPrefix() {
        assertEquals("示例电视", DeviceHistory.displayName("镜投-示例电视"));
        assertEquals("示例电视", DeviceHistory.displayName("  镜投- 示例电视 "));
        assertEquals("示例电视", DeviceHistory.displayName("示例电视"));
        assertEquals(null, DeviceHistory.displayName("镜投-"));
        assertEquals(null, DeviceHistory.displayName(null));
        assertEquals(null, DeviceHistory.displayName("   "));
        assertEquals("a b", DeviceHistory.displayName("a\tb"));
    }

    @Test
    public void parseNormalizesOldNames() {
        // 老数据：名字带前缀、没有 tvId 列；读时规范化，不需要迁移
        List<DeviceHistory.Entry> l = DeviceHistory.parse("镜投-示例电视\t192.168.1.11\t27183\n镜投-\t192.168.1.12\t27183\n");
        assertEquals("示例电视", l.get(0).name);
        assertEquals(null, l.get(0).tvId);
        assertEquals("前缀去掉后为空用地址", "192.168.1.12", l.get(1).name);
    }

    @Test
    public void renameAfterTvAnswered() {
        // 手填地址：名字先写成地址，连上后用 HELLO_ACK 的名字回填（不改顺序）
        String raw = DeviceHistory.merge("", "备用电视", "192.168.1.12", 27183);
        raw = DeviceHistory.merge(raw, null, "192.168.1.11", 27183);
        assertEquals("192.168.1.11", DeviceHistory.parse(raw).get(0).name);
        raw = DeviceHistory.renamed(raw, "192.168.1.11", 27183, "镜投-示例电视");
        List<DeviceHistory.Entry> l = DeviceHistory.parse(raw);
        assertEquals("示例电视", l.get(0).name);
        assertEquals("备用电视", l.get(1).name);
        assertEquals(raw, DeviceHistory.renamed(raw, "10.0.0.1", 27183, "不存在"));
        // 之后不带名字再写入，沿用回填的名字
        raw = DeviceHistory.merge(raw, null, "192.168.1.11", 27183);
        assertEquals("示例电视", DeviceHistory.parse(raw).get(0).name);
    }

    @Test
    public void mergeStoresTvIdAndDedupsByIt() {
        String raw = DeviceHistory.merge("", "示例电视", "192.168.1.11", 27183, ID_A);
        assertEquals(ID_A, DeviceHistory.parse(raw).get(0).tvId);
        // 同 tvId 换了地址：只留一条
        raw = DeviceHistory.merge(raw, "示例电视", "10.0.0.96", 27183, ID_A);
        List<DeviceHistory.Entry> l = DeviceHistory.parse(raw);
        assertEquals(1, l.size());
        assertEquals("10.0.0.96", l.get(0).host);
        // 非法 tvId 不写
        raw = DeviceHistory.merge("", "x", "10.0.0.1", 27183, "bad\tid");
        assertEquals(null, DeviceHistory.parse(raw).get(0).tvId);
    }

    @Test
    public void discoveryFillsMissingTvId() {
        String raw = DeviceHistory.merge("", "示例电视", "192.168.1.11", 27183);
        raw = DeviceHistory.applyDiscovery(raw, "192.168.1.11", 27183, ID_A, "镜投-示例电视");
        DeviceHistory.Entry e = DeviceHistory.parse(raw).get(0);
        assertEquals(ID_A, e.tvId);
        assertEquals("示例电视", e.name);
    }

    @Test
    public void discoveryAddressNowBelongsToAnotherKnownTv() {
        // 历史：A 在 .11，B 在 .12；DHCP 后 B 拿到了 .11 → B 那一条换到 .11，A 是另一台，原样留着（第 70 节）
        String raw = DeviceHistory.merge("", "乙", "192.168.1.12", 27183, ID_B);
        raw = DeviceHistory.merge(raw, "甲", "192.168.1.11", 27183, ID_A);
        raw = DeviceHistory.applyDiscovery(raw, "192.168.1.11", 27183, ID_B, "乙");
        List<DeviceHistory.Entry> l = DeviceHistory.parse(raw);
        assertEquals(2, l.size());
        assertEquals(ID_A, l.get(0).tvId);
        assertEquals("192.168.1.11", l.get(0).host);
        assertEquals(ID_B, l.get(1).tvId);
        assertEquals("两台写着同一个地址", l.get(0).host, l.get(1).host);
    }

    @Test
    public void discoveryAddressNowBelongsToUnknownTv() {
        // 同一地址的 tvId 和历史不同，历史里没有这个 tvId → 以应答为准，换掉这一条的 tvId 和名字
        String raw = DeviceHistory.merge("", "甲", "192.168.1.11", 27183, ID_A);
        raw = DeviceHistory.applyDiscovery(raw, "192.168.1.11", 27183, ID_B, "丙");
        DeviceHistory.Entry e = DeviceHistory.parse(raw).get(0);
        assertEquals(ID_B, e.tvId);
        assertEquals("丙", e.name);
    }

    @Test
    public void discoveryTvMovedAddress() {
        String raw = DeviceHistory.merge("", "甲", "192.168.1.11", 27183, ID_A);
        raw = DeviceHistory.applyDiscovery(raw, "10.0.0.96", 27183, ID_A, "甲");
        List<DeviceHistory.Entry> l = DeviceHistory.parse(raw);
        assertEquals(1, l.size());
        assertEquals("10.0.0.96", l.get(0).host);
        // 不认识的地址和 tvId：不改
        assertEquals(raw, DeviceHistory.applyDiscovery(raw, "10.9.9.9", 27183, ID_B, "x"));
        // 没有 tvId（老电视）：不改
        assertEquals(raw, DeviceHistory.applyDiscovery(raw, "10.0.0.96", 27183, null, "x"));
    }
    @Test
    public void discoveryFollowsKnownIdToNewPortWithoutOverwritingOtherPort() {
        String raw = DeviceHistory.merge("", "甲", "192.0.2.40", 27187, ID_A);
        raw = DeviceHistory.merge(raw, "乙", "192.0.2.40", 27185, ID_B);
        raw = DeviceHistory.applyDiscovery(raw, "192.0.2.40", 27183, ID_A, "甲");
        List<DeviceHistory.Entry> entries = DeviceHistory.parse(raw);
        assertEquals(2, entries.size());
        assertEquals(27185, entries.get(0).port);
        assertEquals(ID_B, entries.get(0).tvId);
        assertEquals(27183, entries.get(1).port);
        assertEquals(ID_A, entries.get(1).tvId);
    }

    /** 检视 m1 第 1 种情况：老历史（没有 tvId）用的是别的端口，同 host 只有这一条 → 按 host 补上 tvId，端口跟随应答。 */
    @Test
    public void legacyEntryOnOtherPortLearnsTvIdAndFollowsReplyPort() {
        String raw = DeviceHistory.merge("", "示例电视", "10.0.0.96", 5555);
        String after = DeviceHistory.applyDiscovery(raw, "10.0.0.96", 27183, ID_A, "镜投-示例电视");
        List<DeviceHistory.Entry> l = DeviceHistory.parse(after);
        assertEquals(1, l.size());
        assertEquals(ID_A, l.get(0).tvId);
        assertEquals(27183, l.get(0).port);
        assertEquals("示例电视", l.get(0).name);
        // 列表里只出现一次，且在场
        List<TvList.Item> items = TvList.merge(l, new java.util.ArrayList<>(java.util.Arrays.asList(
                new DeviceDiscovery.Found("镜投-示例电视", "10.0.0.96", 27183, ID_A))));
        assertEquals(1, items.size());
        assertTrue(items.get(0).found);
    }

    /** 同 host 有两条没有 tvId 的历史（多个端口）时不猜，只按精确端口匹配。 */
    @Test
    public void legacyHostAmbiguousIsNotGuessed() {
        String raw = DeviceHistory.merge("", "甲", "192.0.2.40", 27185);
        raw = DeviceHistory.merge(raw, "乙", "192.0.2.40", 27187);
        assertEquals(raw, DeviceHistory.applyDiscovery(raw, "192.0.2.40", 27183, ID_A, "丙"));
    }

    /** 检视 m1 第 2 种情况（协调者定论「端口跟随电视应答」）：投屏成功用的转发端口被应答里的端口取代。 */
    @Test
    public void knownTvIdOnRelayPortFollowsReplyPort() {
        String raw = DeviceHistory.merge("", "示例电视", "10.0.0.96", 5555);
        raw = DeviceHistory.applyDiscovery(raw, "10.0.0.96", 5555, ID_A, null);   // 等同 learnTvId
        assertEquals(5555, DeviceHistory.parse(raw).get(0).port);
        raw = DeviceHistory.applyDiscovery(raw, "10.0.0.96", 27183, ID_A, "镜投-示例电视");
        assertEquals(27183, DeviceHistory.parse(raw).get(0).port);
        assertEquals(1, DeviceHistory.parse(raw).size());
    }

    /** 手填的地址（用户输入的 host:port）不被发现结果改写，只补 tvId 和名字。 */
    @Test
    public void manualAddressIsNotRewritten() {
        String pinned = Target.key("10.0.0.96", 5555);
        String raw = DeviceHistory.merge("", "10.0.0.96", "10.0.0.96", 5555);
        raw = DeviceHistory.applyDiscovery(raw, "10.0.0.96", 27183, ID_A, "镜投-示例电视", pinned);
        DeviceHistory.Entry e = DeviceHistory.parse(raw).get(0);
        assertEquals(5555, e.port);
        assertEquals(ID_A, e.tvId);
        assertEquals("示例电视", e.name);
        // 列表里同样保留手填的端口，按 tvId 标在场
        List<TvList.Item> items = TvList.merge(DeviceHistory.parse(raw), new java.util.ArrayList<>(
                java.util.Arrays.asList(new DeviceDiscovery.Found("示例电视", "10.0.0.96", 27183, ID_A))), pinned);
        assertEquals(1, items.size());
        assertEquals(5555, items.get(0).target.port);
        assertTrue(items.get(0).found);
    }
}
