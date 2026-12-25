package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.Network;
import android.os.SystemClock;
import android.widget.EditText;

import com.jinyule.mirror.proto.DiscoveryQr;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowConnectivityManager;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowNetwork;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.shadows.ShadowNetworkInfo;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 首页开着，电视关了或镜投退了，自己变成「没找到」（第 71 节）。真 MainActivity，电视由 {@link FakeLan} 给。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xhdpi")
@SuppressWarnings("deprecation") // Robolectric 用 NetworkInfo 设置默认网络。
public class TvOfflineTest {
    private static final int PORT = 27183;
    private static final String ID_A = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";
    private static final String ID_B = "b7c10000-0000-4000-8000-000000000002";
    private static final String ID_C = "c8d20000-0000-4000-8000-000000000003";
    private static final String HOST_A = "192.0.2.11";
    private static final String HOST_B = "192.0.2.12";
    private static final String HOST_C = "192.0.2.13";
    private static final String KEY_A = HOST_A + ":27183";
    private static final DeviceDiscovery.Found A = tv("示例甲", HOST_A, ID_A);
    private static final DeviceDiscovery.Found B = tv("示例乙", HOST_B, ID_B);
    /** 搜得到、没投过。 */
    private static final DeviceDiscovery.Found C = tv("示例丙", HOST_C, ID_C);

    private ActivityController<MainActivity> controller;
    private MainActivity a;

    private static DeviceDiscovery.Found tv(String name, String host, String id) {
        return new DeviceDiscovery.Found(name, host, PORT, id, 1);
    }

    @Before public void setUp() {
        ScreenCastReminder.markSeen(ctx());
        remember(B);
        remember(A);
    }

    @After public void tearDown() {
        if (controller != null) controller.pause().stop().destroy();
    }

    private static void remember(DeviceDiscovery.Found f) {
        DeviceHistory.remember(ctx(), f.name, f.host, f.port, f.tvId);
    }

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private static FakeLan lan() {
        return FakeLan.get();
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    private void launch(DeviceDiscovery.Found... on) {
        lan().answer(on);
        controller = Robolectric.buildActivity(MainActivity.class, new Intent()).setup();
        a = controller.get();
        idle(600);
    }

    private <T> T field(String name) {
        return ReflectionHelpers.getField(a, name);
    }

    private List<TvList.Item> items() {
        return ReflectionHelpers.callInstanceMethod(a, "items");
    }

    private TvList.Item item(String id) {
        for (TvList.Item it : items()) if (id.equals(it.tvId)) return it;
        return null;
    }

    private boolean online(String id) {
        TvList.Item it = item(id);
        assertNotNull("列表里没有它", it);
        return it.found;
    }

    private TvList.Item selected() {
        return ReflectionHelpers.callInstanceMethod(a, "selected", ReflectionHelpers.ClassParameter.from(List.class, items()));
    }

    /** 过多久变成「没找到」；{@code limit} 毫秒内没变为 -1。 */
    private long untilOffline(String id, long limit) {
        for (long t = 0; t <= limit; t += 100) {
            TvList.Item it = item(id);
            if (it == null || !it.found) return t;
            idle(100);
        }
        return -1;
    }

    /** 走到下一次问发出去为止；返回这次问了谁。 */
    private List<String> nextLook() {
        int n = lan().looks().size();
        for (int i = 0; i < 80 && lan().looks().size() == n; i++) idle(100);
        assertEquals("问了一次", n + 1, lan().looks().size());
        return lan().looks().get(n);
    }

    private static Map<String, Object> stored() {
        Map<String, Object> out = new HashMap<>();
        for (String file : new String[] {DeviceHistory.PREFS, "tv_names", "tv_trust"}) {
            out.put(file, new HashMap<>(ctx().getSharedPreferences(file, Context.MODE_PRIVATE).getAll()));
        }
        return out;
    }

    // ---------------- 关了 ----------------

    /** 从刚答完一次的那一刻起算，是最久的情形。界面上还要加等应答的 1.2 秒和连端口的 0.8 秒。 */
    @Test public void switchedOffTvBecomesMissing() {
        launch(A, B);
        TvNames.rename(ctx(), A2(), ID_A, "我起的");
        nextLook();
        Map<String, Object> before = stored();
        lan().answer(B);
        long ms = untilOffline(ID_A, 20_000);
        assertTrue("用了 " + ms, ms > 0 && ms <= 11_000);
        assertEquals("连了一次端口", 1, Collections.frequency(lan().knocked(), KEY_A));
        assertTrue("答了的不变", online(ID_B));
        assertEquals("不靠重新搜索", 1, lan().searches());
        assertEquals("记录、名字、凭证一个字没动", before, stored());
        assertEquals("次序没动", ID_A, items().get(0).tvId);
        assertEquals("选中没动", ID_A, selected().tvId);
        lan().answer(A, B);
        idle(5_600);
        assertTrue("回来了自己变回在线", online(ID_A));
    }

    private static Target A2() {
        return Target.of(A.name, HOST_A, PORT);
    }

    @Test public void onlyTheSilentOneIsAskedAgainSooner() {
        launch(A, B);
        nextLook();
        lan().answer(B);
        assertEquals(Arrays.asList(HOST_A, HOST_B), nextLook());
        long t0 = SystemClock.elapsedRealtime();
        assertEquals(Collections.singletonList(HOST_A), nextLook());
        assertEquals("2 秒后", 2_000, SystemClock.elapsedRealtime() - t0, 550);
        assertEquals(Collections.singletonList(HOST_A), nextLook());
        assertFalse(online(ID_A));
        assertEquals("定下来以后，和别的一起 5 秒一次", Arrays.asList(HOST_A, HOST_B), nextLook());
        int n = lan().looks().size();
        idle(30_000);
        assertEquals(n + 6, lan().looks().size());
        assertEquals("写着没找到的不再连端口", 1, lan().knocked().size());
    }

    @Test public void oneOrTwoLostPacketsChangeNothing() {
        launch(A, B);
        for (int lost = 1; lost <= 2; lost++) {
            for (int again = 0; again < 3; again++) {
                lan().answer(B);
                for (int i = 0; i < lost; i++) nextLook();
                assertTrue(online(ID_A));
                lan().answer(A, B);
                nextLook();
                assertTrue("丢 " + lost + " 个", online(ID_A));
            }
        }
        assertEquals("没到三轮，不连端口", Collections.emptyList(), lan().knocked());
    }

    // ---------------- 路由器挡了搜索包 ----------------

    @Test public void openPortMeansStillOnline() {
        lan().open(KEY_A);
        launch(A, B);
        lan().answer(B);
        int n = lan().knocked().size();
        for (int i = 0; i < 3; i++) nextLook();
        assertEquals(n + 1, lan().knocked().size());
        assertTrue(online(ID_A));
        int looks = lan().looks().size();
        idle(28_000);
        assertEquals("30 秒内不再连", n + 1, lan().knocked().size());
        assertTrue("也不用 2 秒一问：" + (lan().looks().size() - looks), lan().looks().size() - looks <= 6);
        assertTrue(online(ID_A));
        lan().open();
        assertTrue("过了 30 秒再连，发现关了", untilOffline(ID_A, 12_000) >= 0);
        assertEquals(n + 2, lan().knocked().size());
    }

    // ---------------- 端口分不出是哪台 ----------------

    @Test public void twoRecordsOnOneAddressAreNotKnocked() {
        remember(tv("示例丙", HOST_A, ID_C));
        lan().open(KEY_A);
        launch(A, B);
        int n = lan().knocked().size();
        lan().answer(B);
        assertTrue(untilOffline(ID_A, 15_000) >= 0);
        assertEquals(n, lan().knocked().size());
    }

    @Test public void anotherTvAnsweringThereIsNotKnocked() {
        lan().open(KEY_A);
        launch(A, B);
        nextLook();
        lan().answer(B, tv("陌生的", HOST_A, ID_C));
        nextLook();
        lan().answer(B); // 占了地址的那台后两轮正好丢包
        nextLook();
        nextLook();
        assertFalse(online(ID_A));
        assertEquals(Collections.emptyList(), lan().knocked());
        assertEquals("占了地址的不显示出来", 2, items().size());
    }

    // ---------------- 没投过的 ----------------

    @Test public void neverCastTvIsTakenOffTheList() {
        launch(A, B, C);
        assertTrue(online(ID_C));
        lan().answer(A, B);
        assertTrue(untilOffline(ID_C, 15_000) >= 0);
        assertEquals("收掉了", null, item(ID_C));
        assertEquals(ID_A, selected().tvId);
    }

    @Test public void selectedNeverCastTvStaysAndComesBack() {
        launch(A, B, C);
        ReflectionHelpers.setStaticField(MainActivity.class, "manualItem", item(ID_C));
        lan().answer(A, B);
        assertTrue(untilOffline(ID_C, 15_000) >= 0);
        assertFalse(online(ID_C));
        assertEquals(ID_C, selected().tvId);
        lan().answer(A, B, C);
        idle(5_600);
        assertTrue(online(ID_C));
        assertEquals(ID_C, selected().tvId);
    }

    /** 一台都没投过、只搜到一台，默认选中的也是它：同样留着。 */
    @Test public void theOnlyTvFoundStaysSelected() {
        ctx().getSharedPreferences(DeviceHistory.PREFS, Context.MODE_PRIVATE).edit().remove(DeviceHistory.KEY).commit();
        launch(C);
        assertEquals(ID_C, selected().tvId);
        lan().answer();
        assertTrue(untilOffline(ID_C, 15_000) >= 0);
        assertEquals(ID_C, selected().tvId);
        assertFalse(online(ID_C));
    }

    /** 老电视应答里没有编号：按地址认。 */
    @Test public void neverCastTvWithoutIdIsJudgedByAddress() {
        DeviceDiscovery.Found old = tv("老电视", HOST_C, null);
        launch(A, B, old);
        idle(30_000);
        assertEquals(3, items().size());
        lan().answer(A, B);
        idle(12_000);
        assertEquals(2, items().size());
    }

    /** 老电视关了，它的地址归了列表里的甲：甲在那里答话，不能算它答。 */
    @Test public void anotherListedTvAnsweringThereIsNotTheOldOne() {
        launch(A, B, tv("老电视", HOST_C, null));
        assertEquals(3, items().size());
        lan().answer(tv(A.name, HOST_C, ID_A), B);
        idle(12_000);
        assertEquals("收掉了", 2, items().size());
    }

    /** 刚扫了码、还没再搜过：在线是按扫码算的，关了也要变。 */
    @Test public void justScannedTvAlsoGoesMissing() {
        launch(A, B);
        controller.pause();
        ScanAdded.add(DiscoveryQr.parse(DiscoveryQr.buildLegacy(Collections.singletonList(HOST_C), PORT, ID_C,
                C.name, "ABCD2345")), HOST_C, SystemClock.elapsedRealtime());
        controller.resume();
        idle(100);
        assertTrue(online(ID_C));
        assertTrue(untilOffline(ID_C, 15_000) >= 0);
        assertFalse("自己扫进来的留在列表里", online(ID_C));
        assertEquals("没有重新搜", 1, lan().searches());
    }

    /** 现在的码只有地址和令牌，不带编号和名字。 */
    private void scanBareCode() {
        controller.pause();
        ScanAdded.add(DiscoveryQr.parse(DiscoveryQr.build(Collections.singletonList(HOST_C), PORT, "ABCD2345")),
                HOST_C, SystemClock.elapsedRealtime());
        controller.resume();
        idle(100);
    }

    private void keepsItsNameAndComesBack() {
        TvList.Item it = item(ID_C);
        assertNotNull("还认得是哪台", it);
        assertFalse(it.found);
        assertEquals(C.name, it.target.name);
        assertEquals("没有多出一行", 3, items().size());
        assertEquals(Copy.P_DEV_MISSING, SessionUi.rowMeta(it, false, true).text);
        lan().answer(A, B, C);
        idle(6_000);
        assertTrue("自己回来", online(ID_C));
        assertEquals(3, items().size());
    }

    @Test public void tvAddedByABareCodeKeepsItsNameAndComesBack() {
        launch(A, B, C);
        scanBareCode();
        assertTrue(online(ID_C));
        lan().answer(A, B);
        assertTrue(untilOffline(ID_C, 15_000) >= 0);
        keepsItsNameAndComesBack();
    }

    /** 同上，但不在了是正常那轮搜索发现的。 */
    @Test public void searchAlsoKeepsTheNameOfATvAddedByABareCode() {
        launch(A, B, C);
        scanBareCode();
        lan().answer(A, B);
        ReflectionHelpers.callInstanceMethod(a, "discover");
        idle(100);
        keepsItsNameAndComesBack();
    }

    /** 在线是因为刚投过：判了不在，也要清掉。 */
    @Test public void justCastTvAlsoGoesMissing() {
        launch(B);
        assertFalse(online(ID_A));
        ReflectionHelpers.setStaticField(MainActivity.class, "castSeen",
                new ScanAdded.Entry(A2(), ID_A, SystemClock.elapsedRealtime()));
        assertTrue(online(ID_A));
        assertTrue(untilOffline(ID_A, 15_000) >= 0);
    }

    // ---------------- 弹着框 ----------------

    @Test public void nothingMovesWhileItsRenameBoxIsOpen() {
        launch(A, B, C);
        ReflectionHelpers.callInstanceMethod(a, "showRename",
                ReflectionHelpers.ClassParameter.from(TvList.Item.class, item(ID_C)),
                ReflectionHelpers.ClassParameter.from(String.class, null));
        EditText input = ((HomePanels.Rename) field("rename")).field;
        input.setText("写一半");
        lan().answer();
        idle(20_000);
        assertTrue("正给它起名", online(ID_C));
        assertFalse("别的照样变", online(ID_A));
        assertEquals("写一半", input.getText().toString());
        ((Dialog) field("sheet")).dismiss();
        idle(600);
        assertEquals("关了再收", null, item(ID_C));
    }

    @Test public void answerWhileTheBoxIsOpenKeepsItOnline() {
        launch(A, B, C);
        ReflectionHelpers.callInstanceMethod(a, "showRename",
                ReflectionHelpers.ClassParameter.from(TvList.Item.class, item(ID_C)),
                ReflectionHelpers.ClassParameter.from(String.class, null));
        lan().answer(A, B);
        idle(20_000);
        lan().answer(A, B, C);
        idle(6_000);
        ((Dialog) field("sheet")).dismiss();
        idle(600);
        assertTrue(online(ID_C));
    }

    @Test public void nothingMovesWhileAskingToDeleteOrSwitch() {
        launch(A, B);
        a.confirmDelete("标题", "正文", () -> { }, () -> { });
        lan().answer();
        idle(20_000);
        assertTrue("正问要不要删", online(ID_A) && online(ID_B));
        ReflectionHelpers.setField(a, "switchTarget", Target.of(B.name, HOST_B, PORT).withId(ID_B));
        idle(600);
        assertTrue("正问要不要换到乙", online(ID_B));
        assertFalse("说的不是甲", online(ID_A));
        ((Dialog) field("confirmation")).dismiss();
        idle(600);
        assertFalse(online(ID_B));
    }

    // ---------------- 从头数 ----------------

    /** 已经两轮没答，{@code interrupt} 以后要重新数满三轮。 */
    private void startsOver(String when, Runnable interrupt) {
        launch(A, B);
        nextLook();
        lan().answer(B);
        nextLook();
        nextLook();
        interrupt.run();
        int looks = lan().looks().size();
        nextLook();
        nextLook();
        assertTrue(when + "：又两轮，还不够", online(ID_A));
        assertEquals(Collections.emptyList(), lan().knocked());
        nextLook();
        assertFalse(when + "：第三轮", online(ID_A));
        assertEquals(looks + 3, lan().looks().size());
    }

    /** 刚搜过不到 10 秒的样子：回来不会马上又搜一轮。 */
    private void leaveAndReturn() {
        ReflectionHelpers.setStaticField(MainActivity.class, "lastDiscoverStartMs", SystemClock.elapsedRealtime());
        controller.pause();
        controller.resume();
    }

    @Test public void leavingHomeStartsOver() {
        startsOver("离开再回来", () -> {
            leaveAndReturn();
        });
    }

    @Test public void startingACastStartsOver() {
        startsOver("点了开始又取消", () -> {
            ReflectionHelpers.setField(a, "pendingHost", HOST_A);
            ReflectionHelpers.setField(a, "pendingPort", PORT);
            idle(600);
            ReflectionHelpers.setField(a, "pendingHost", null);
        });
    }

    @Test public void searchingStartsOver() {
        startsOver("搜了一轮", () -> {
            lan().answer(A, B);
            ReflectionHelpers.callInstanceMethod(a, "discover");
            idle(100);
            lan().answer(B);
        });
    }

    @Test public void changingNetworkStartsOver() {
        startsOver("换了 Wi-Fi", () -> wifi(7));
    }

    @Test public void packetsThatCannotBeSentAreNotCounted() {
        startsOver("有一轮没发出去", () -> {
            lan().cannotSend(true);
            nextLook();
            lan().cannotSend(false);
        });
        lan().answer(A, B);
        idle(6_000);
        lan().cannotSend(true);
        idle(40_000);
        assertTrue("一直发不出去也不判", online(ID_A));
    }

    /** 真的 {@link DeviceDiscovery#ask}：主机名解析不出来，算没人答，不算没问成。 */
    @Test public void unresolvedHostNameCountsAsUnanswered() throws Exception {
        try (java.net.DatagramSocket ds = new java.net.DatagramSocket()) {
            assertEquals(Collections.emptyList(),
                    DeviceDiscovery.ask(ctx(), 150, Collections.singletonList("[解析不了"), ds, (n, s) -> { }));
        }
    }

    /** 真的 {@link DeviceDiscovery#ask}：发包报错是 null，发出去了没人答是空的。 */
    @Test public void askTellsUnsentFromUnanswered() throws Exception {
        for (boolean broken : new boolean[] {true, false}) {
            try (java.net.DatagramSocket ds = new java.net.DatagramSocket() {
                @Override public void send(java.net.DatagramPacket p) throws java.io.IOException {
                    if (broken) throw new java.io.IOException("没有权限");
                }
            }) {
                assertEquals(broken ? null : Collections.emptyList(),
                        DeviceDiscovery.ask(ctx(), 50, Collections.singletonList(HOST_A), ds, (n, s) -> { }));
            }
        }
    }

    @Test public void losingNetworkStartsOver() {
        launch(A, B);
        nextLook();
        lan().answer(B);
        nextLook();
        nextLook();
        ShadowConnectivityManager nets = Shadows.shadowOf(ctx().getSystemService(ConnectivityManager.class));
        nets.setDefaultNetworkActive(false);
        nets.setActiveNetworkInfo(null);
        int n = lan().looks().size();
        idle(20_000);
        assertEquals("没网不问", n, lan().looks().size());
        assertTrue("也不判", online(ID_A));
    }

    // ---------------- 只剩蜂窝数据 ----------------

    private static void cellularOnly() {
        ConnectivityManager cm = ctx().getSystemService(ConnectivityManager.class);
        ShadowConnectivityManager nets = Shadows.shadowOf(cm);
        nets.clearAllNetworks();
        nets.setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_MOBILE, 0, true, true));
        NetworkCapabilities c = ShadowNetworkCapabilities.newInstance();
        Shadows.shadowOf(c).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR);
        nets.setNetworkCapabilities(cm.getActiveNetwork(), c);
    }

    private static void noNetworkAtAll() {
        Shadows.shadowOf(ctx().getSystemService(ConnectivityManager.class)).setActiveNetworkInfo(null);
    }

    @Test public void cellularOnlyJudgesNothingAndWifiBackSearchesOnce() {
        wifi(7);
        launch(A, B, C);
        lan().answer();
        nextLook();
        nextLook();
        noNetworkAtAll(); // 路由器重启：先是一张网都没有，再退到蜂窝数据
        idle(1_000);
        cellularOnly();
        int looks = lan().looks().size();
        idle(60_000);
        assertEquals("照旧 5 秒一次，不提前问", looks + 12, lan().looks().size(), 1);
        assertEquals("不连端口", Collections.emptyList(), lan().knocked());
        assertTrue("显示原样", online(ID_A) && online(ID_B) && online(ID_C));
        assertEquals("也不在蜂窝上搜", 1, lan().searches());
        lan().answer(A, C);
        wifi(8);
        idle(1_000);
        assertEquals("Wi-Fi 回来搜一轮", 2, lan().searches());
        assertTrue(online(ID_A) && online(ID_C));
        assertFalse("搜的结果说了算", online(ID_B));
        idle(30_000);
        assertEquals("只搜一轮", 2, lan().searches());
    }

    /** 手机开热点给电视用：系统看来只有蜂窝数据。电视开了、改了名照旧自己变，回到首页、自己点的搜索照旧搜。 */
    @Test public void phoneHotspotStillWorks() {
        cellularOnly();
        launch(B);
        assertEquals("打开就搜", 1, lan().searches());
        assertFalse(online(ID_A));
        lan().answer(tv("新甲", HOST_A, ID_A), B);
        idle(6_000);
        assertTrue("自己变回在线", online(ID_A));
        assertEquals("新甲", item(ID_A).target.name);
        lan().answer(B, C);
        ReflectionHelpers.callInstanceMethod(a, "searchAgain");
        idle(100);
        assertEquals("自己点的搜索", 2, lan().searches());
        assertFalse("搜的结果说了算", online(ID_A));
        assertTrue(online(ID_C));
        controller.pause();
        idle(12_000);
        controller.resume();
        idle(100);
        assertEquals("回到首页", 3, lan().searches());
    }

    /** 断着网打开，先回来的是蜂窝数据：还一次都没搜过，要搜。 */
    @Test public void firstSearchRunsOnCellularToo() {
        noNetworkAtAll();
        launch(A, B);
        assertEquals(0, lan().searches());
        cellularOnly();
        idle(1_000);
        assertEquals(1, lan().searches());
        assertTrue(online(ID_A));
    }

    @Test public void flappingWifiDoesNotSearchOverAndOver() {
        wifi(7);
        launch(A, B);
        idle(12_000);
        for (int i = 0; i < 10; i++) {
            cellularOnly();
            idle(1_000);
            wifi(10 + i);
            idle(1_000);
        }
        assertTrue("20 秒里搜了 " + (lan().searches() - 1) + " 轮", lan().searches() - 1 <= 2);
        idle(12_000);
        int n = lan().searches();
        idle(30_000);
        assertEquals("稳住以后不再搜", n, lan().searches());
    }

    @Test public void wifiBackWhilePreparingToCastDoesNotSearch() {
        wifi(7);
        launch(A, B);
        idle(12_000);
        cellularOnly();
        idle(1_000);
        ReflectionHelpers.setField(a, "pendingHost", HOST_A);
        ReflectionHelpers.setField(a, "pendingPort", PORT);
        wifi(8);
        idle(20_000);
        assertEquals(1, lan().searches());
        ReflectionHelpers.setField(a, "pendingHost", null);
    }

    /** 换了网络，「端口连得上」就过时了：不等 30 秒，数满三轮就再连。 */
    @Test public void newNetworkForgetsThePortWasOpen() {
        wifi(7);
        lan().open(KEY_A);
        launch(A, B);
        lan().answer(B);
        for (int i = 0; i < 3; i++) nextLook();
        assertEquals(1, lan().knocked().size());
        lan().open();
        wifi(8);
        for (int i = 0; i < 3; i++) nextLook();
        assertEquals("又连了一次", 2, lan().knocked().size());
        assertFalse(online(ID_A));
    }

    private static void wifi(int netId) {
        ConnectivityManager cm = ctx().getSystemService(ConnectivityManager.class);
        ShadowConnectivityManager nets = Shadows.shadowOf(cm);
        nets.clearAllNetworks();
        nets.setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_VPN, 0, true, true));
        Network n = ShadowNetwork.newInstance(netId);
        nets.addNetwork(n, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_WIFI, 0, true, true));
        NetworkCapabilities c = ShadowNetworkCapabilities.newInstance();
        Shadows.shadowOf(c).addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
        nets.setNetworkCapabilities(n, c);
    }

    /** 问出去、还没等到，或者正连着端口时离开、换网络：这一次的结果不要。 */
    @Test public void resultFromBeforeAnInterruptionIsDropped() {
        List<Runnable> held = new ArrayList<>();
        MainActivity.knocks = held::add;
        launch(A, B);
        lan().answer(B);
        for (int i = 0; i < 3; i++) nextLook();
        assertEquals("正连着", 1, held.size());
        wifi(8);
        held.remove(0).run();
        idle(50);
        assertTrue("换网络前连的不算", online(ID_A));
        for (int i = 0; i < 3; i++) nextLook();
        assertEquals(1, held.size());
        leaveAndReturn();
        held.remove(0).run();
        idle(50);
        assertTrue("离开前连的不算", online(ID_A));
    }

    // ---------------- 说不准的 ----------------

    /** 手填的地址不跟着搜索改：电视是从别的地址搜到的，记着的那里没人答，说明不了什么。 */
    @Test public void tvFoundAtAnotherAddressIsNotJudged() {
        DeviceHistory.saveManualAddress(ctx(), HOST_A);
        launch(tv("示例甲", HOST_C, ID_A), B);
        assertTrue(online(ID_A));
        assertEquals("地址没跟着改", HOST_A, item(ID_A).target.host);
        idle(30_000);
        assertTrue(online(ID_A));
    }

    @Test public void recordWithoutIdIsNotJudged() {
        DeviceHistory.remember(ctx(), "老记录", HOST_C, PORT, null);
        launch(A, B, tv("老记录", HOST_C, null));
        lan().answer(A, B);
        idle(30_000);
        for (TvList.Item it : items()) assertTrue(it.target.name, it.found);
    }
}
