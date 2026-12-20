package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.local.mirror.proto.DiscoveryQr;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** WP-SCAN：扫码添加的电视怎么进列表、怎么选中、令牌带多久（纯 Java）。 */
public class ScanAddedTest {
    private static final String ID = "11111111-1111-1111-1111-111111111111";

    @Before public void setUp() { ScanAdded.clear(); }
    @After public void tearDown() { ScanAdded.clear(); }

    private static DiscoveryQr.Info info(String hosts, String id, String name, String token) {
        String qr = DiscoveryQr.buildLegacy(Arrays.asList(hosts.split(",")), 27183, id, name, token);
        DiscoveryQr.Info i = DiscoveryQr.parse(qr);
        assertNotNull(qr, i);
        return i;
    }

    @Test public void pickHostPrefersPhoneSubnet() {
        List<int[]> nets = Collections.singletonList(new int[] {ScanAdded.ipv4("192.168.6.20"), 24});
        assertEquals("192.168.6.11", ScanAdded.pickHost(Arrays.asList("10.0.0.96", "192.168.6.11"), nets));
        assertEquals("都不在同网段时用第一个", "10.0.0.2",
                ScanAdded.pickHost(Arrays.asList("10.0.0.2", "172.16.0.3"), nets));
        assertEquals("10.0.0.2", ScanAdded.pickHost(Arrays.asList("10.0.0.2"), null));
        assertNull(ScanAdded.pickHost(Collections.emptyList(), nets));
    }

    @Test public void scannedTvJoinsListAndIsSelectedOnce() {
        DiscoveryQr.Info i = info("10.0.0.96", ID, "示例电视", "ABCD2345");
        ScanAdded.add(i, "10.0.0.96", 1_000);
        List<TvList.Item> list = new ArrayList<>();
        ScanAdded.addTo(list, 0, false);
        assertEquals(1, list.size());
        TvList.Item it = list.get(0);
        assertEquals("示例电视", it.target.name);
        assertEquals(27183, it.target.port);
        assertEquals(ID, it.tvId);
        assertTrue("刚扫到，之后还没搜过 → 在场", it.found);
        assertFalse(it.inHistory);
        TvList.Item sel = ScanAdded.takeSelection(list);
        assertSame("选中列表里的那一项", it, sel);
        assertEquals("示例电视", ScanAdded.takeAddedName());
        assertNull("只取一次", ScanAdded.takeSelection(list));
        assertNull(ScanAdded.takeAddedName());
        assertEquals(TvList.select(list, sel.key()).key(), it.key());
    }

    @Test public void notDuplicatedWhenSearchOrHistoryAlreadyHasIt() {
        ScanAdded.add(info("10.0.0.96", ID, "示例电视", null), "10.0.0.96", 1_000);
        // 历史里同 tvId 的条目（地址旧了也算同一台）
        List<TvList.Item> list = new ArrayList<>();
        TvList.Item hist = new TvList.Item(Target.of("示例电视", "192.168.1.50", 27183), ID, true, false);
        list.add(hist);
        ScanAdded.addTo(list, 0, false);
        assertEquals(1, list.size());
        assertSame("同 tvId 选中历史那一行", hist, ScanAdded.takeSelection(list));
        // 老电视没有 tvId：按地址
        ScanAdded.clear();
        ScanAdded.add(info("10.0.0.97", null, null, null), "10.0.0.97", 1_000);
        List<TvList.Item> l2 = new ArrayList<>();
        l2.add(new TvList.Item(Target.of(null, "10.0.0.97", 27183), null, false, true));
        ScanAdded.addTo(l2, 0, false);
        assertEquals(1, l2.size());
    }

    @Test public void searchedAfterScanWithoutReplyMeansNotFound() {
        ScanAdded.add(info("10.0.0.96", ID, "示例电视", null), "10.0.0.96", 1_000);
        List<TvList.Item> list = new ArrayList<>();
        ScanAdded.addTo(list, 2_000, true);
        assertTrue("扫到以后的搜索还没出结果：仍算在场", list.get(0).found);
        list.clear();
        ScanAdded.addTo(list, 2_000, false);
        assertFalse(list.get(0).found);
    }

    @Test public void rescanReplacesSameTv() {
        ScanAdded.add(info("10.0.0.96", ID, "示例电视", "AAAA2222"), "10.0.0.96", 1_000);
        ScanAdded.add(info("192.168.1.11", ID, "示例电视", "BBBB3333"), "192.168.1.11", 2_000);
        List<TvList.Item> list = new ArrayList<>();
        ScanAdded.addTo(list, 0, false);
        assertEquals("同 id 只留一条，地址换成新的", 1, list.size());
        assertEquals("192.168.1.11", list.get(0).target.host);
        assertEquals(Arrays.asList("192.168.1.11"), ScanAdded.hosts());
    }

    @Test public void tokenOnlyForThatTvAndOnlyForAWhile() {
        ScanAdded.add(info("10.0.0.96", ID, "示例电视", "ABCD2345"), "10.0.0.96", 1_000);
        Target t = Target.of(null, "10.0.0.96", 27183);
        assertEquals("ABCD2345", ScanAdded.tokenFor(t, null, 2_000));
        assertEquals("ABCD2345", ScanAdded.tokenFor(t, null, 1_000 + ScanAdded.TOKEN_KEEP_MS));
        assertNull("过期不带", ScanAdded.tokenFor(t, null, 1_001 + ScanAdded.TOKEN_KEEP_MS));
        assertNull("别的电视不带", ScanAdded.tokenFor(Target.of(null, "10.0.0.97", 27183), null, 2_000));
        assertNull(ScanAdded.tokenFor(null, null, 2_000));
        ScanAdded.clear();
        ScanAdded.add(info("10.0.0.96", ID, "示例电视", null), "10.0.0.96", 1_000);
        assertNull("码里没令牌", ScanAdded.tokenFor(t, null, 2_000));
    }

    @Test public void keepsAtMostMax() {
        for (int i = 1; i <= ScanAdded.MAX + 3; i++) {
            ScanAdded.add(info("10.0.0." + i, null, null, null), "10.0.0." + i, i);
        }
        assertEquals(ScanAdded.MAX, ScanAdded.hosts().size());
        assertEquals("最新的在前", "10.0.0." + (ScanAdded.MAX + 3), ScanAdded.hosts().get(0));
    }

    @Test public void messagesForWrongCodes() {
        assertEquals(CopyScan.SC_WRONG_PAIR, ScanActivity.messageFor(DiscoveryQr.kindOf("WIFI:T:ADB;S:x;P:y;;")));
        assertEquals(CopyScan.SC_WRONG_OTHER, ScanActivity.messageFor(DiscoveryQr.kindOf("https://example.com")));
        assertEquals(CopyScan.SC_WRONG_OLD, ScanActivity.messageFor(DiscoveryQr.kindOf("jingtou://tv?v=9&h=1.2.3.4&p=1")));
    }

    @Test public void copyHasNoTechWords() {
        for (CopyClasses.Entry e : CopyClasses.entries(Collections.singletonList(CopyScan.class))) {
            for (String w : new String[] {"adb", "ADB", "shell", "端口", "Binder", "IP", "Camera"}) {
                assertFalse(e + " 含 " + w, e.value.contains(w));
            }
        }
    }
}
