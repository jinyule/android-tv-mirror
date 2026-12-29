package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.jinyule.mirror.proto.DiscoveryQr;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.TrustProof;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/** 删掉用过的电视、撤销、晚到的写回（BEHAVIOR-SPEC §61）：存下来的东西。界面在 {@link TvDeleteUiTest}。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class TvDeleteTest {
    private static final String ID_A = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";
    private static final String ID_B = "b7c10000-0000-4000-8000-000000000002";
    private static final String ID_C = "c8d20000-0000-4000-8000-000000000003";
    private static final int PORT = 27183;
    private static final String KEY = TrustProof.newKey(new java.util.Random(1));

    private Context app;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        // 次序：A、B、老电视（没有 tvId）、C
        DeviceHistory.remember(app, "示例丙", "10.0.0.13", PORT, ID_C);
        DeviceHistory.remember(app, "老电视", "10.0.0.20", PORT);
        DeviceHistory.remember(app, "示例乙", "10.0.0.12", PORT, ID_B);
        DeviceHistory.remember(app, "示例甲", "10.0.0.11", PORT, ID_A);
        for (int i = 0; i < 4; i++) {
            DeviceHistory.Entry e = DeviceHistory.load(app).get(i);
            TvNames.rename(app, e.target(), e.tvId, "名字" + i);
        }
        trust("10.0.0.11", ID_A);
        trust("10.0.0.12", ID_B);
        DeviceHistory.saveManualAddress(app, "10.0.0.11");
    }

    private static KeyValues ack(String tvId) {
        KeyValues kv = new KeyValues().put("tvId", tvId);
        TrustProof.putKey(kv, KEY);
        return kv;
    }

    private void trust(String host, String tvId) {
        TvTrust.accepted(app, host, PORT, ack(tvId), TvDelete.seq());
    }

    private TvList.Item item(int i) {
        DeviceHistory.Entry e = DeviceHistory.load(app).get(i);
        return new TvList.Item(e.target(), e.tvId, true, false);
    }

    private TvDelete.Undo delete(Integer... rows) {
        List<TvList.Item> items = new ArrayList<>();
        for (int i : rows) items.add(item(i));
        return TvDelete.delete(app, items);
    }

    /** 存着的全部东西。 */
    private Map<String, Object> stored() {
        Map<String, Object> all = new HashMap<>();
        for (String f : new String[] {"mirror", "tv_names", "tv_trust"}) {
            for (Map.Entry<String, ?> e : app.getSharedPreferences(f, 0).getAll().entrySet()) {
                all.put(f + "/" + e.getKey(), e.getValue());
            }
        }
        return all;
    }

    private String names() {
        StringBuilder sb = new StringBuilder();
        for (DeviceHistory.Entry e : DeviceHistory.load(app)) sb.append(TvNames.show(e.target(), e.tvId)).append(' ');
        return sb.toString().trim();
    }

    /** 进程重新启动。 */
    private void restart() {
        TvNames.clear();
        TvDelete.clear();
        TvNames.load(app);
    }

    @Test public void deletingRemovesEveryTraceAndNothingElse() {
        assertNotNull(delete(0));
        assertEquals("名字1 名字2 名字3", names());
        for (Map.Entry<String, Object> e : stored().entrySet()) {
            String v = e.getKey() + "=" + e.getValue();
            assertFalse(v, v.contains(ID_A));
            assertFalse(v, v.contains("10.0.0.11"));
            assertFalse(v, v.contains("名字0"));
        }
        assertEquals("", DeviceHistory.loadManualAddress(app));
        assertTrue("别的电视的凭据还在", stored().get("tv_trust/tvs").toString().contains(ID_B));
        restart();
        assertEquals("名字1 名字2 名字3", names());
    }

    @Test public void deletingTvWithoutIdGoesByAddress() {
        assertNotNull(delete(2));
        assertEquals("名字0 名字1 名字3", names());
        assertFalse(stored().toString(), stored().toString().contains("名字2"));
        assertEquals("手填的不是它，留着", "10.0.0.11", DeviceHistory.loadManualAddress(app));
    }

    /** 手填的是另一个写法、但登记着就是这台。 */
    @Test public void manualAddressOfTheSameTvIsClearedToo() {
        TvNames.learn(app, "10.0.0.99", PORT, ID_B);
        DeviceHistory.saveManualAddress(app, "10.0.0.99");
        delete(1);
        assertEquals("", DeviceHistory.loadManualAddress(app));
    }

    /** 历史和「正在删哪几台」是一次写进去的，这时名字还没删：中途没了，下次才知道接着删谁。 */
    @Test public void whatIsBeingDeletedIsWrittenDownFirst() {
        List<String> seen = new ArrayList<>();
        android.content.SharedPreferences.OnSharedPreferenceChangeListener l = (p, key) -> {
            if (!"deleting".equals(key) || !p.contains(key)) return;
            seen.add(p.getString(key, ""));
            assertFalse("同一次写的", p.getString("history", "").contains(ID_A));
            assertTrue("名字还没动", stored().toString().contains("名字0"));
        };
        android.content.SharedPreferences prefs = app.getSharedPreferences("mirror", 0);
        prefs.registerOnSharedPreferenceChangeListener(l);
        delete(0);
        prefs.unregisterOnSharedPreferenceChangeListener(l);
        assertEquals(1, seen.size());
        assertTrue(seen.get(0), seen.get(0).contains(ID_A));
        assertFalse("删完就清掉", prefs.contains("deleting"));
    }

    /** 扫码留下的那一条也删，撤销时回来。 */
    @Test public void scannedEntryGoesTooAndComesBack() {
        ScanAdded.add(DiscoveryQr.parse(DiscoveryQr.buildLegacy(Collections.singletonList("10.0.0.11"), PORT, ID_A, "示例甲", null)), "10.0.0.11", 1);
        TvDelete.Undo u = delete(0);
        assertFalse(ScanAdded.hosts().contains("10.0.0.11"));
        TvDelete.restore(app, u);
        assertTrue(ScanAdded.hosts().contains("10.0.0.11"));
    }

    /** 撤销以后，三个文件和删之前一字不差。 */
    @Test public void undoRestoresExactlyWhatWasStored() {
        for (Integer[] rows : new Integer[][] {{0}, {1}, {2}, {3}, {0, 2}, {0, 1, 2, 3}}) {
            Map<String, Object> before = stored();
            TvDelete.Undo u = delete(rows);
            assertFalse(before.equals(stored()));
            TvDelete.restore(app, u);
            assertEquals(Arrays.toString(rows), before, stored());
            assertEquals("名字0 名字1 名字2 名字3", names());
            restart();
            assertEquals("名字0 名字1 名字2 名字3", names());
        }
    }

    @Test public void undoKeepsWhatCameBackMeanwhile() {
        TvDelete.Undo u = delete(0);
        DeviceHistory.remember(app, "新名", "10.0.0.50", PORT, ID_A);
        DeviceHistory.saveManualAddress(app, "10.0.0.77");
        TvDelete.restore(app, u);
        List<DeviceHistory.Entry> h = DeviceHistory.load(app);
        assertEquals("不出两条", 4, h.size());
        assertEquals("10.0.0.50", h.get(0).host);
        assertEquals("10.0.0.77", DeviceHistory.loadManualAddress(app));
    }

    @Test public void nothingToDeleteChangesNothing() {
        Map<String, Object> before = stored();
        assertNull(TvDelete.delete(app, Collections.singletonList(
                new TvList.Item(Target.of("别的", "10.0.0.66", PORT), null, false, true))));
        assertNull(TvDelete.delete(app, Collections.emptyList()));
        assertEquals(before, stored());
    }

    /** 删到一半（历史写好了，名字和凭据还没删）进程没了：下次启动接着删完。 */
    @Test public void interruptedDeleteFinishesOnNextStart() {
        List<DeviceHistory.Entry> all = DeviceHistory.load(app);
        DeviceHistory.write(app, all.subList(1, 4), "", all.subList(0, 1), true);
        assertTrue(stored().toString().contains(ID_A));
        restart();
        assertFalse(stored().toString(), stored().toString().contains(ID_A));
        assertFalse(stored().toString(), stored().toString().contains("名字0"));
        assertTrue(DeviceHistory.deleting(app).isEmpty());
        assertEquals("名字1 名字2 名字3", names());
    }

    // ---------------- 晚到的写回 ----------------

    private MirrorSession.Env env() {
        return ReflectionHelpers.callConstructor(MirrorSessionAndroid.class, ClassParameter.from(Context.class, app),
                ClassParameter.from(CaptureSources.class, null));
    }

    /** 删之前就在进行的那次连接，结果晚到：历史、凭据都不能又冒出来。之后重新连的照常记。 */
    @Test public void lateResultsOfAnOldConnectionDoNotBringItBack() {
        MirrorSession.Env env = env();
        Target a = Target.of("示例甲", "10.0.0.11", PORT);
        env.signHello(new KeyValues(), a);
        delete(0);
        Map<String, Object> after = stored();
        assertEquals(Connection.Acceptance.DELETED, env.tvAccepted(a.host, a.port, ack(ID_A)));
        env.tvRejected(a, new Connection.RejectedException("x", 0, null, true, ID_A));
        env.remember(a, ID_A);
        env.learnTvId(a, ID_A);
        env.rename(a.withName("电视回的名字"));
        DeviceHistory.onFound(app, Collections.singletonList(new DeviceDiscovery.Found("示例甲", "10.0.0.11", PORT, ID_A)));
        assertEquals(after, stored());

        env.signHello(new KeyValues(), a);
        assertEquals(Connection.Acceptance.ACCEPTED, env.tvAccepted(a.host, a.port, ack(ID_A)));
        env.remember(a, ID_A);
        assertEquals("10.0.0.11", DeviceHistory.load(app).get(0).host);
        assertTrue("电视只发一次的密钥要存下", stored().get("tv_trust/tvs").toString().contains(ID_A));
    }

    /** 删掉以后从另一个地址重新连上（手动输入）：密钥照样存，不然每次都要在电视上确认。 */
    @Test public void reconnectingFromAnotherAddressIsRemembered() {
        delete(0);
        MirrorSession.Env env = env();
        Target other = Target.of(null, "10.0.1.11", PORT);
        env.signHello(new KeyValues(), other);
        env.tvAccepted(other.host, other.port, ack(ID_A));
        assertTrue(stored().get("tv_trust/tvs").toString().contains(ID_A));
    }

    // ---------------- 删掉的先不显示 ----------------

    private static DeviceDiscovery.Found found(String host, int port, String id) {
        return new DeviceDiscovery.Found("示例", host, port, id);
    }

    @Test public void deletedTvStaysHiddenUntilAsked() {
        delete(0);
        DeviceDiscovery.Found a = found("10.0.0.11", PORT, ID_A);
        DeviceDiscovery.Found moved = found("10.0.0.61", PORT, ID_A);
        DeviceDiscovery.Found b = found("10.0.0.12", PORT, ID_B);
        assertEquals(Collections.singletonList(b), TvDelete.visible(app, Arrays.asList(a, b)));
        assertTrue("换了地址也认得", TvDelete.visible(app, Collections.singletonList(moved)).isEmpty());
        assertTrue(TvDelete.hosts().isEmpty());
        assertTrue(TvDelete.showAgain());
        assertEquals(Arrays.asList(a, b), TvDelete.visible(app, Arrays.asList(a, b)));
        assertEquals("跨网段的要单独问", Collections.singletonList("10.0.0.11"), TvDelete.hosts());
        assertFalse(TvDelete.showAgain());
    }

    /** 老电视换了端口、列表按同一个 host 认的，删了以后也按同样的认法藏起来。 */
    @Test public void hiddenUsesTheSameMatchingAsTheList() {
        delete(2);
        assertTrue(TvDelete.visible(app, Collections.singletonList(found("10.0.0.20", 27190, null))).isEmpty());
        // 同一个地址上另有一台还在列表里的：归它
        DeviceHistory.remember(app, "新来的", "10.0.0.20", 27190, null);
        assertEquals(1, TvDelete.visible(app, Collections.singletonList(found("10.0.0.20", 27190, null))).size());
    }

    @Test public void scanningOrTypingShowsOnlyThatTv() {
        delete(0, 1);
        TvDelete.showAgain(Arrays.asList("10.9.9.9", "10.0.0.11"), PORT, null);
        List<DeviceDiscovery.Found> both = Arrays.asList(found("10.0.0.11", PORT, ID_A), found("10.0.0.12", PORT, ID_B));
        assertEquals(both.subList(0, 1), TvDelete.visible(app, both));
        ScanAdded.add(DiscoveryQr.parse(DiscoveryQr.buildLegacy(Collections.singletonList("10.0.3.3"), PORT, ID_B, "示例乙", null)), "10.0.3.3", 1);
        assertEquals(both, TvDelete.visible(app, both));
    }

    @Test public void comingBackLaterCountsAsReopening() {
        delete(0);
        TvDelete.left(1000);
        assertFalse(TvDelete.returned(1000 + TvDelete.REOPEN_MS - 1));
        TvDelete.left(1000);
        assertTrue(TvDelete.returned(1000 + TvDelete.REOPEN_MS));
    }

    // ---------------- 撤销之前又有了变化 ----------------

    private String trustStored() {
        return String.valueOf(stored().get("tv_trust/tvs"));
    }

    private TvDelete.Undo offered(Integer... rows) {
        TvDelete.Undo u = delete(rows);
        TvDelete.offerUndo(u, 10_000);
        return u;
    }

    /** 撤销之前扫过它的码：新扫的令牌留着，电视只发一次的密钥也要回来，不然过一天又要在电视上确认。 */
    @Test public void undoAfterScanningKeepsBothTokenAndKey() {
        offered(0);
        TvTrust.scanned(app, DiscoveryQr.parse(DiscoveryQr.buildLegacy(Collections.singletonList("10.0.0.11"), PORT, ID_A, "示例甲", "ABCD2345")));
        assertFalse(trustStored(), line(ID_A).contains(KEY));
        assertNotNull(TvDelete.undoNow(app, 1));
        assertTrue(line(ID_A), line(ID_A).contains(KEY));
        assertTrue(line(ID_A), line(ID_A).contains("ABCD2345"));
        assertEquals("不出两条", trustStored().indexOf(ID_A), trustStored().lastIndexOf(ID_A));
    }

    /** 撤销之前重新连上、电视发了新密钥：用新的。 */
    @Test public void undoDoesNotReplaceNewerKey() {
        String newer = TrustProof.newKey(new java.util.Random(2));
        TvDelete.Undo u = delete(0);
        KeyValues kv = new KeyValues().put("tvId", ID_A);
        TrustProof.putKey(kv, newer);
        TvTrust.accepted(app, "10.0.0.11", PORT, kv, TvDelete.seq());
        TvDelete.restore(app, u);
        assertTrue(line(ID_A), line(ID_A).contains(newer));
        assertEquals("不出两条", trustStored().indexOf(ID_A), trustStored().lastIndexOf(ID_A));
    }

    private String line(String tvId) {
        for (String l : trustStored().split("\n")) if (l.startsWith(tvId)) return l;
        return "";
    }

    /** 删甲的时候丙正在连，连上以后排到最前：不能再撤销，不然甲又插回它前面。 */
    @Test public void anotherTvConnectingAfterwardsSettlesTheDelete() {
        MirrorSession.Env env = env();
        Target c = Target.of("示例丙", "10.0.0.13", PORT);
        env.signHello(new KeyValues(), c);
        offered(0);
        env.remember(c, ID_C);
        assertNull(TvDelete.undoNow(app, 1));
        assertEquals("名字3 名字1 名字2", names());
    }

    /** 正投着的那台本来就排最前，断线重连又记了一次：次序没变，照样能撤销。 */
    @Test public void reconnectingTheFirstTvKeepsTheUndo() {
        MirrorSession.Env env = env();
        Target first = Target.of("示例甲", "10.0.0.11", PORT);
        env.signHello(new KeyValues(), first);
        offered(1);
        env.remember(first, ID_A);
        assertNotNull(TvDelete.undoNow(app, 1));
        assertEquals("名字0 名字1 名字2 名字3", names());
        assertNull("只能撤销一次", TvDelete.undoNow(app, 1));
    }

    /** 撤销以后就和没删过一样：删之前开始的连接，结果照常记；也不再藏着。 */
    @Test public void afterUndoResultsAreRecordedAgain() {
        int before = TvDelete.seq();
        TvDelete.Undo u = delete(0);
        assertTrue(TvDelete.deletedSince(before, "10.0.0.11", PORT, ID_A));
        TvDelete.restore(app, u);
        assertFalse(TvDelete.deletedSince(before, "10.0.0.11", PORT, ID_A));
        assertEquals(1, TvDelete.visible(app, Collections.singletonList(found("10.0.0.11", PORT, ID_A))).size());
    }

    // ---------------- 不能牵连别的电视 ----------------

    /** 老电视没有编号，它的地址以前是另一台的：那台的凭据不删（哪怕那台已经不在历史里）。 */
    @Test public void deletingByAddressSparesCredentialsOfAnotherTv() {
        String other = "d9e30000-0000-4000-8000-000000000004";
        trust("10.0.0.20", other);
        TvNames.load(app);
        TvDelete.delete(app, Collections.singletonList(new TvList.Item(Target.of("老电视", "10.0.0.20", PORT), null, true, false)));
        assertEquals("名字0 名字1 名字3", names());
        assertTrue(trustStored(), trustStored().contains(other));
    }

    /** 只扫过码、还不知道是哪台的凭据：按地址跟着删。 */
    @Test public void deletingByAddressRemovesScannedTokenWithoutId() {
        TvTrust.scanned(app, DiscoveryQr.parse(DiscoveryQr.buildLegacy(Collections.singletonList("10.0.0.20"), PORT, null, "老电视", "ABCD2345")));
        assertTrue(trustStored().contains("10.0.0.20"));
        delete(2);
        assertFalse(trustStored(), trustStored().contains("10.0.0.20"));
    }

    /** 同一个地址上换了一台电视（编号不同）：不是删掉的那台，照常显示、照常记。 */
    @Test public void anotherTvAtTheSameAddressIsNotTheDeletedOne() {
        delete(0);
        String other = "d9e30000-0000-4000-8000-000000000004";
        assertEquals(1, TvDelete.visible(app, Collections.singletonList(found("10.0.0.11", PORT, other))).size());
        assertFalse(TvDelete.deletedSince(0, "10.0.0.11", PORT, other));
    }

    /** 老电视的地址登记成了乙：删老电视，乙起的名字不丢。 */
    @Test public void deletingByAddressSparesNameOfAnotherTv() {
        TvNames.learn(app, "10.0.0.20", PORT, ID_B);
        delete(2);
        assertEquals("名字0 名字1 名字3", names());
        restart();
        assertEquals("名字0 名字1 名字3", names());
    }

    /** 接着删的时候，已经又加回来的那台不动。 */
    @Test public void finishingLaterSparesTvsThatAreBack() {
        DeviceHistory.write(app, null, null, DeviceHistory.load(app).subList(0, 1), true);
        restart();
        assertEquals("名字0 名字1 名字2 名字3", names());
        assertTrue(trustStored().contains(ID_A));
        assertTrue(DeviceHistory.deleting(app).isEmpty());
    }

    /** 撤销写到一半没了：历史里没有编号的老条目，删的时候知道的编号也要记着，不然按编号存的名字留在那里。 */
    @Test public void undoWritesDownTheKnownIds() {
        TvDelete.Undo u = TvDelete.delete(app, Collections.singletonList(
                new TvList.Item(Target.of("老电视", "10.0.0.20", PORT), "d9e30000-0000-4000-8000-000000000004", true, true)));
        List<String> seen = new ArrayList<>();
        android.content.SharedPreferences prefs = app.getSharedPreferences("mirror", 0);
        android.content.SharedPreferences.OnSharedPreferenceChangeListener l = (p, key) -> {
            if ("deleting".equals(key) && p.contains(key)) seen.add(p.getString(key, ""));
        };
        prefs.registerOnSharedPreferenceChangeListener(l);
        TvDelete.restore(app, u);
        prefs.unregisterOnSharedPreferenceChangeListener(l);
        assertEquals(1, seen.size());
        assertTrue(seen.get(0), seen.get(0).contains("d9e30000"));
    }
}
