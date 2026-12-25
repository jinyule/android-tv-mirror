package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.jinyule.mirror.proto.DiscoveryQr;

import org.junit.After;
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

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/** 电视开着、搜索却听不到它时，首页写什么（第 65 节）。真 MainActivity，电视由 {@link FakeLan} 给。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xxhdpi")
@SuppressWarnings("deprecation") // Robolectric 用 NetworkInfo 设置默认网络。
public class TvPresenceTest {
    private static final String ID = "11111111-1111-1111-1111-111111111111";
    private static final String ID2 = "22222222-2222-2222-2222-222222222222";
    private static final String HOST = "10.0.0.96";
    private static final String KEY = HOST + ":27183";

    private ActivityController<MainActivity> controller;
    private TipSessionTest.Rig rig;

    @After public void tearDown() throws Exception {
        if (controller != null) controller.pause().stop().destroy();
        ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
        if (rig != null) rig.close();
    }

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private void launch() {
        controller = Robolectric.buildActivity(MainActivity.class, new Intent()).setup();
        idle(600);
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    /** 离开一会儿再回来：过了 10 秒会自动再搜。 */
    private void leaveAndReturn(long awayMs) {
        controller.pause();
        idle(awayMs);
        controller.resume();
        idle(100);
    }

    private static DiscoveryQr.Info compact() {
        return DiscoveryQr.parse(DiscoveryQr.build(Collections.singletonList(HOST), 27183, "ABCD2345"));
    }

    private static DiscoveryQr.Info named() {
        return DiscoveryQr.parse(DiscoveryQr.buildLegacy(Collections.singletonList(HOST), 27183, ID, "示例电视", "ABCD2345"));
    }

    /** 去扫码页扫到了，过 {@code awayMs} 回首页。 */
    private void scan(DiscoveryQr.Info info, long awayMs) {
        assertNotNull(info);
        controller.pause();
        idle(awayMs);
        ScanAdded.add(info, HOST, SystemClock.elapsedRealtime());
        if (info.tvId != null) DeviceHistory.onDiscovered(ctx(), HOST, info.port, info.tvId, info.name);
        idle(300);
        controller.resume();
        idle(100);
    }

    private static void collect(View v, StringBuilder out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof TextView) out.append(((TextView) v).getText().toString().replaceAll("[\u2060\u200b]", "")).append('\n');
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) collect(((ViewGroup) v).getChildAt(i), out);
        }
    }

    private String texts() {
        StringBuilder out = new StringBuilder();
        collect(controller.get().getWindow().getDecorView(), out);
        return out.toString().replace((char) 0xa0, ' ');
    }

    private void assertOnline(String when) {
        String t = texts();
        assertTrue(when + "，卡片：\n" + t, t.contains(Copy.P_SCREEN_READY));
        assertTrue(when + "，列表：\n" + t, t.contains(" · " + Copy.P_DEV_ONLINE));
        assertFalse(when + "：\n" + t, t.contains(Copy.P_DEV_MISSING));
    }

    private void assertMissing(String when) {
        String t = texts();
        assertTrue(when + "，卡片：\n" + t, t.contains(Copy.P_SCREEN_MISSING));
        assertFalse(when + "，列表：\n" + t, t.contains(" · " + Copy.P_DEV_ONLINE));
    }

    // ---------------- 扫码 ----------------

    @Test public void scannedTvThatSearchCannotHearStaysOnline() {
        FakeLan.get().open(KEY);
        launch();
        scan(compact(), 12_000);
        assertEquals("扫完回来搜过一轮", 2, FakeLan.get().searches());
        assertOnline("搜索没听到，端口连得上");
        leaveAndReturn(12_000);
        assertOnline("以后每一轮都一样");
        FakeLan.get().open();
        leaveAndReturn(12_000);
        assertMissing("电视关了，下一轮就改回来");
    }

    @Test public void rescanningAnOldTvShowsOnlineRightAway() {
        DeviceHistory.remember(ctx(), "示例电视", HOST, 27183, ID);
        launch();
        assertMissing("还没开机");
        scan(named(), 1_000);
        assertEquals("离上次搜索不到 10 秒，没有再搜", 1, FakeLan.get().searches());
        assertOnline("刚扫了它的码");
    }

    /** 新电视的码不带名字：不能把历史里的名字换成地址。 */
    @Test public void codeWithoutNameKeepsTheKnownName() {
        DeviceHistory.remember(ctx(), "示例电视", HOST, 27183, ID);
        launch();
        scan(compact(), 1_000);
        assertOnline("刚扫了它的码");
        assertTrue(texts(), texts().contains("示例电视"));
    }

    @Test public void oldScanDoesNotFlashOnlineWhileSearchingAgain() {
        launch();
        scan(compact(), 12_000);
        assertMissing("扫的是一张旧图，电视没开");
        FakeLan.get().hold();
        leaveAndReturn(12_000);
        assertFalse(texts(), texts().contains(Copy.P_SCREEN_READY));
        FakeLan.get().release();
        idle(100);
        assertMissing("搜完还是没有");
    }

    // ---------------- 投成功再停下 ----------------

    private void cast() throws Exception {
        rig = new TipSessionTest.Rig();
        ReflectionHelpers.setStaticField(MirrorService.class, "session", rig.session);
        rig.start();
        Target t = rig.session.status().target;
        DeviceHistory.remember(ctx(), t.name, t.host, t.port, null);
        idle(600);
    }

    @Test public void tvStaysOnlineAfterStoppingACast() throws Exception {
        launch();
        cast();
        String key = rig.session.status().target.key();
        FakeLan.get().open(key).hold();
        rig.session.stopByUser("测试");
        TipSessionTest.await("停下", () -> !rig.session.status().running());
        idle(600);
        assertOnline("刚停下");
        assertEquals("停下马上再搜一轮", 2, FakeLan.get().searches());
        FakeLan.get().release();
        idle(100);
        assertOnline("搜完，端口连得上");
        assertEquals(Collections.singletonList(key), FakeLan.get().knocked());
        idle(5_000);
        assertEquals("只在停下时多搜这一轮", 2, FakeLan.get().searches());
    }

    @Test public void neverKnocksOnTheTvBeingCastTo() throws Exception {
        launch();
        cast();
        leaveAndReturn(12_000);
        assertEquals("投着的时候回来也搜一轮", 2, FakeLan.get().searches());
        assertEquals(Collections.emptyList(), FakeLan.get().knocked());
    }

    @Test public void tvSwitchedOffAfterACastBecomesMissing() throws Exception {
        launch();
        cast();
        rig.session.stopByUser("测试");
        TipSessionTest.await("停下", () -> !rig.session.status().running());
        idle(1_200);
        assertMissing("停下以后电视不在了");
    }

    /** 从别的 App 切回来会搜一轮，这时点停止：那一轮说了不算，搜完要马上补一轮。 */
    @Test public void stoppingWhileASearchIsRunningSearchesAgain() throws Exception {
        launch();
        cast();
        FakeLan.get().hold();
        leaveAndReturn(12_000);
        assertEquals(2, FakeLan.get().searches());
        rig.session.stopByUser("测试");
        TipSessionTest.await("停下", () -> !rig.session.status().running());
        idle(600);
        assertOnline("刚停下");
        FakeLan.get().release();
        idle(600);
        assertEquals("补搜一轮", 3, FakeLan.get().searches());
        assertMissing("电视其实已经关了");
        idle(5_000);
        assertEquals("只补一轮", 3, FakeLan.get().searches());
    }

    // ---------------- 自动更新：镜投先开着，电视后来才开 ----------------

    private static final DeviceDiscovery.Found TV = new DeviceDiscovery.Found("示例电视", HOST, 27183, ID);

    private void launchWithMissingTv() {
        DeviceHistory.remember(ctx(), "示例电视", HOST, 27183, ID);
        launch();
        assertMissing("电视还没开");
    }

    private static int looks() {
        return FakeLan.get().looks().size();
    }

    @Test public void tvSwitchedOnLaterTurnsOnlineByItself() {
        launchWithMissingTv();
        idle(4_000);
        assertEquals("离搜索不到 5 秒", 0, looks());
        idle(1_500);
        assertEquals("每 5 秒一次", 1, looks());
        assertEquals("只问这一台", Collections.singletonList(HOST), FakeLan.get().looks().get(0));
        assertMissing("还没开");
        FakeLan.get().answer(TV);
        idle(5_000);
        assertOnline("自己变过来");
        int n = looks();
        idle(30_000);
        assertEquals("在线了也接着问，改了名才知道", n + 6, looks());
        assertEquals("不是靠重新搜索", 1, FakeLan.get().searches());
        assertEquals("只有正常那轮连过端口", 1, FakeLan.get().knocked().size());
    }

    @Test public void lookingNeverTakesOnlineAway() {
        DeviceHistory.remember(ctx(), "另一台", "10.0.0.12", 27183, ID2);
        DeviceHistory.remember(ctx(), "示例电视", HOST, 27183, ID);
        FakeLan.get().answer(TV);
        launch();
        FakeLan.get().answer();
        idle(25_000);
        assertTrue("问了 " + looks() + " 次", looks() >= 4);
        assertEquals("在线的也问", Arrays.asList(HOST, "10.0.0.12"), FakeLan.get().looks().get(0));
        assertTrue("没答的什么都不改：" + texts(), texts().contains(HOST + " · " + Copy.P_DEV_ONLINE));
    }

    private static String saved() {
        StringBuilder out = new StringBuilder();
        for (DeviceHistory.Entry e : DeviceHistory.load(ctx())) {
            out.append(e.name).append(' ').append(e.address()).append(' ').append(e.tvId).append('\n');
        }
        return out.toString();
    }

    /** 编号对不上（或答话的没带编号）：不变在线，记录一个字不改，也不显示出来。 */
    @Test public void anotherTvAnsweringOnThatAddressChangesNothing() {
        DeviceHistory.remember(ctx(), "另一台", "10.0.0.12", 27183, ID2);
        launchWithMissingTv();
        String before = saved();
        FakeLan.get().answer(new DeviceDiscovery.Found("别的电视", HOST, 27183, ID2));
        idle(25_000);
        assertTrue(looks() >= 2);
        assertMissing("答话的是另一台");
        FakeLan.get().answer(new DeviceDiscovery.Found("没编号的", HOST, 27183, null));
        idle(20_000);
        assertMissing("答话的没有编号");
        assertFalse(texts(), texts().contains("别的电视") || texts().contains("没编号的"));
        assertEquals(before, saved());
    }

    /** 记录里没有编号：认不准是不是它，不问也不动，等正常搜索。 */
    @Test public void recordWithoutIdIsLeftAlone() {
        DeviceHistory.remember(ctx(), "老记录", HOST, 27183, null);
        launch();
        String before = saved();
        FakeLan.get().answer(TV);
        idle(25_000);
        assertMissing("没有编号");
        assertEquals("问了也没用，不发包", 0, looks());
        assertEquals(before, saved());
        assertNull(DeviceHistory.load(ctx()).get(0).tvId);
    }

    /** 编号对得上、却是从别的地址答的：先不动，等正常搜索改好地址再写在线。 */
    @Test public void sameTvAnsweringFromAnotherAddressWaitsForTheNextSearch() {
        launchWithMissingTv();
        String before = saved();
        FakeLan.get().holdLooks();
        idle(6_000);
        FakeLan.get().releaseLook(new DeviceDiscovery.Found("示例电视", "10.0.0.77", 27183, ID));
        idle(100);
        assertMissing("地址变了");
        assertEquals(before, saved());
        FakeLan.get().answer(new DeviceDiscovery.Found("示例电视", "10.0.0.77", 27183, ID));
        leaveAndReturn(12_000);
        assertOnline("正常搜索认出来了");
        assertEquals("10.0.0.77", DeviceHistory.load(ctx()).get(0).host);
    }

    /**
     * 随便什么记录碰上随便什么应答：只有编号和地址都对得上的那条换名字，换成应答里的；条数、次序、地址、端口、编号，
     * 还有同一个文件里别的东西、信任凭证、起的名字，一个字节都不变。
     */
    @Test public void lookingOnlyEverTouchesTheMatchingName() {
        String[] ids = {ID, ID2, "33333333-3333-3333-3333-333333333333", "44444444-4444-4444-4444-444444444444"};
        Random r = new Random(20261224);
        int looks = 0;
        int renamed = 0;
        for (int c = 0; c < 200; c++) {
            if (controller != null) controller.pause().stop().destroy();
            controller = null;
            android.content.SharedPreferences p = ctx().getSharedPreferences(DeviceHistory.PREFS, Context.MODE_PRIVATE);
            p.edit().clear().commit();
            FakeLan.install();
            HermeticTestApp.resetDiscoveryState();
            TvNames.clear();
            for (int i = 1 + r.nextInt(4); i > 0; i--) {
                DeviceHistory.remember(ctx(), "电视" + i, "10.0.0." + (11 + r.nextInt(4)), r.nextInt(6) == 0 ? 27190 : 27183,
                        r.nextInt(4) == 0 ? null : ids[r.nextInt(3)]);
            }
            DeviceHistory.saveManualAddress(ctx(), "10.0.0.11");
            List<DeviceHistory.Entry> before = DeviceHistory.load(ctx());
            controller = Robolectric.buildActivity(MainActivity.class, new Intent()).setup();
            idle(100);
            Map<String, Object> rest = othersThanHistory();
            DeviceDiscovery.Found[] answers = new DeviceDiscovery.Found[1 + r.nextInt(3)];
            for (int i = 0; i < answers.length; i++) {
                answers[i] = new DeviceDiscovery.Found(r.nextInt(5) == 0 ? null : "新名" + i, "10.0.0." + (11 + r.nextInt(4)),
                        r.nextInt(6) == 0 ? 27190 : 27183, r.nextInt(4) == 0 ? null : ids[r.nextInt(4)]);
            }
            FakeLan.get().answer(answers);
            idle(5_600);
            looks += FakeLan.get().looks().size();
            StringBuilder want = new StringBuilder();
            for (DeviceHistory.Entry e : before) {
                String name = e.name;
                for (DeviceDiscovery.Found f : answers) {
                    if (e.tvId == null || !e.tvId.equals(f.tvId) || !e.host.equals(f.host)) continue;
                    if (!f.name.startsWith("10.")) name = f.name;
                    break;
                }
                if (!name.equals(e.name)) renamed++;
                want.append(name).append(' ').append(e.address()).append(' ').append(e.tvId).append('\n');
            }
            assertEquals("第 " + c + " 组", want.toString(), saved());
            assertEquals("第 " + c + " 组", rest, othersThanHistory());
        }
        assertTrue("真的问过：" + looks, looks > 100);
        assertTrue("真的换过：" + renamed, renamed > 10);
    }

    /** 历史以外存着的：信任凭证、起的名字、手填地址、模式。 */
    private static Map<String, Object> othersThanHistory() {
        Map<String, Object> out = new HashMap<>();
        for (String file : new String[] {DeviceHistory.PREFS, "tv_names", "tv_trust"}) {
            out.put(file, new HashMap<>(ctx().getSharedPreferences(file, Context.MODE_PRIVATE).getAll()));
        }
        ((Map<?, ?>) out.get(DeviceHistory.PREFS)).remove(DeviceHistory.KEY);
        return out;
    }

    /** 改了名的换名字；端口留给正常搜索去改。 */
    @Test public void lookingTakesTheNameButNotThePort() {
        launchWithMissingTv();
        FakeLan.get().answer(new DeviceDiscovery.Found("改过名的", HOST, 27199, ID));
        idle(6_000);
        assertOnline("是它");
        assertEquals("改过名的 " + KEY + " " + ID + "\n", saved());
        assertTrue("地址还是记录里的：" + texts(), texts().contains("改过名的") && texts().contains(HOST + " · "));
    }

    @Test public void lookingStopsInBackground() {
        launchWithMissingTv();
        idle(6_000);
        assertEquals(1, looks());
        controller.pause();
        idle(60_000);
        assertEquals("进了后台就停", 1, looks());
    }

    @Test public void answerArrivingAfterLeavingIsDropped() {
        launchWithMissingTv();
        FakeLan.get().holdLooks();
        idle(6_000);
        controller.pause();
        FakeLan.get().releaseLook(TV);
        idle(100);
        assertMissing("人都走了，晚到的不算");
    }

    @Test public void lookingStopsOnOtherPages() {
        launchWithMissingTv();
        VdPages pages = ReflectionHelpers.getField(controller.get(), "vdPages");
        pages.openApps(true, null, "");
        assertTrue(pages.open());
        idle(30_000);
        assertEquals("离开首页就停", 0, looks());
    }

    @Test public void lookingStopsWhileStartingAndCasting() throws Exception {
        launchWithMissingTv();
        ReflectionHelpers.setField(controller.get(), "pendingHost", HOST);
        ReflectionHelpers.setField(controller.get(), "pendingPort", 27183);
        idle(20_000);
        assertEquals("等系统授权", 0, looks());
        ReflectionHelpers.setField(controller.get(), "pendingHost", null);
        ReflectionHelpers.setStaticField(MirrorService.class, "starting", Target.of("示例电视", HOST, 27183));
        ReflectionHelpers.setStaticField(MirrorService.class, "startingAtMs", SystemClock.elapsedRealtime() + 20_000);
        idle(20_000);
        assertEquals("正在开始", 0, looks());
        ReflectionHelpers.setStaticField(MirrorService.class, "starting", null);
        cast();
        idle(20_000);
        assertEquals("投着的时候", 0, looks());
    }

    @Test public void nothingToLookForWithoutHistory() {
        launch();
        scan(compact(), 12_000);
        assertMissing("扫过、没投过");
        idle(30_000);
        assertEquals("只管用过的电视", 0, looks());
    }

    // ---------------- 连端口 ----------------

    @Test public void knocksOnlyKnownQuietTvsOncePerRound() {
        DeviceHistory.remember(ctx(), "搬走的", "10.0.0.14", 27183, "id-moved");
        DeviceHistory.remember(ctx(), "地址被占的", "10.0.0.13", 27183, "id-gone");
        DeviceHistory.remember(ctx(), "不吭声的", "10.0.0.12", 27183, ID2);
        DeviceHistory.remember(ctx(), "应答的", "10.0.0.11", 27183, ID);
        FakeLan.get().answer(new DeviceDiscovery.Found("应答的", "10.0.0.11", 27183, ID),
                new DeviceDiscovery.Found("占地址的", "10.0.0.13", 27183, "id-other"),
                new DeviceDiscovery.Found("搬走的", "10.0.0.24", 27183, "id-moved"));
        launch();
        assertEquals(Collections.singletonList("10.0.0.12:27183"), FakeLan.get().knocked());
        idle(5_000);
        assertEquals("不会自己反复连", 1, FakeLan.get().knocked().size());
    }

    /** 真的按时间走：0.7 秒还没应答的才连，和搜索并行；早答了话的不连。 */
    @Test public void knocksRunAlongsideTheSearch() throws Exception {
        List<DeviceHistory.Entry> known = Arrays.asList(new DeviceHistory.Entry("答了的", "10.0.0.11", 27183, ID),
                new DeviceHistory.Entry("不吭声的", "10.0.0.12", 27183, ID2));
        FakeLan.get().open("10.0.0.11:27183", "10.0.0.12:27183");
        List<DeviceDiscovery.Found> told = Collections.synchronizedList(new ArrayList<>());
        long t0 = System.nanoTime();
        TvPresence.Round round = new TvPresence.Round(ctx(), known, told::addAll);
        DeviceDiscovery.Found first = new DeviceDiscovery.Found("答了的", "10.0.0.11", 27183, ID);
        round.heard(first);
        Thread.sleep(300);
        assertEquals("还早", Collections.emptyList(), FakeLan.get().knocked());
        TipSessionTest.await("连上就说", () -> !told.isEmpty());
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("不等整轮搜完，用了 " + ms, ms >= TvPresence.KNOCK_AFTER_MS - 20 && ms < 1_400);
        assertEquals(Collections.singletonList("10.0.0.12:27183"), FakeLan.get().knocked());
        List<DeviceDiscovery.Found> open = round.finish(Collections.singletonList(first));
        assertEquals(1, open.size());
        assertEquals("10.0.0.12", open.get(0).host);
        assertEquals("搜完不再连一遍", 1, FakeLan.get().knocked().size());
    }

    /** 刚开始搜就点了开始投：到点时看的是那一刻，已经投上了就不去连它；停了才连。 */
    @Test public void tvBeingCastToByThenIsNotKnocked() throws Exception {
        launch();
        cast();
        Target t = rig.session.status().target;
        List<DeviceHistory.Entry> known = Collections.singletonList(new DeviceHistory.Entry(t.name, t.host, t.port, null));
        FakeLan.get().open(t.key());
        assertEquals(0, new TvPresence.Round(ctx(), known, null).finish(Collections.emptyList()).size());
        assertEquals(Collections.emptyList(), FakeLan.get().knocked());
        rig.session.stopByUser("测试");
        TipSessionTest.await("停下", () -> !rig.session.status().running());
        assertEquals(1, new TvPresence.Round(ctx(), known, null).finish(Collections.emptyList()).size());
    }

    /** 刚点了开始、还在连的那台也不去连。 */
    @Test public void tvBeingConnectedToIsNotKnocked() throws Exception {
        Target t = Target.of("示例电视", HOST, 27183);
        List<DeviceHistory.Entry> known = Collections.singletonList(new DeviceHistory.Entry(t.name, HOST, 27183, ID));
        ReflectionHelpers.setStaticField(MirrorService.class, "startingAtMs", SystemClock.elapsedRealtime());
        ReflectionHelpers.setStaticField(MirrorService.class, "starting", t);
        new TvPresence.Round(ctx(), known, null).finish(Collections.emptyList());
        ReflectionHelpers.setStaticField(MirrorService.class, "starting", null);
        rig = new TipSessionTest.Rig();
        ReflectionHelpers.setStaticField(MirrorService.class, "session", rig.session);
        assertEquals("还没连上", SessionStatus.Phase.CONNECTING, rig.session.status().phase);
        Target to = rig.session.status().target;
        new TvPresence.Round(ctx(), Collections.singletonList(new DeviceHistory.Entry(to.name, to.host, to.port)), null)
                .finish(Collections.emptyList());
        assertEquals(Collections.emptyList(), FakeLan.get().knocked());
    }

    /** 等电视上按确认：电视已经回话了，就是在；拒绝以后也不写「没找到」。只是在连、没回话的不算。 */
    @Test public void tvWaitingForConfirmCountsAsOnline() throws Exception {
        launchWithMissingTv();
        rig = new TipSessionTest.Rig();
        Target t = Target.of("示例电视", HOST, 27183);
        for (SessionStatus.Phase p : new SessionStatus.Phase[] {SessionStatus.Phase.CONNECTING, SessionStatus.Phase.WAIT_CONFIRM}) {
            ReflectionHelpers.callInstanceMethod(controller.get(), "watchCast",
                    ReflectionHelpers.ClassParameter.from(MirrorSession.class, rig.session),
                    ReflectionHelpers.ClassParameter.from(SessionStatus.class, new SessionStatus(p, t, 0, 120_000,
                            null, null, "low_latency", "contain", 1080, SessionStatus.Audio.ON, 0, false, null)));
            controller.get().refreshStatus();
            if (p == SessionStatus.Phase.CONNECTING) assertMissing("还没回话");
        }
        assertOnline("回话了");
    }

    private void seen(SessionStatus.Phase p, String name) {
        ReflectionHelpers.callInstanceMethod(controller.get(), "watchCast",
                ReflectionHelpers.ClassParameter.from(MirrorSession.class, rig.session),
                ReflectionHelpers.ClassParameter.from(SessionStatus.class, new SessionStatus(p,
                        Target.of(name, HOST, 27183), 0, 120_000, null, null, "low_latency", "contain", 1080,
                        SessionStatus.Audio.ON, 0, false, null)));
    }

    /** 首页列表用的那份，每台写什么。 */
    private String listed() {
        List<TvList.Item> items = ReflectionHelpers.callInstanceMethod(controller.get(), "items");
        StringBuilder out = new StringBuilder();
        for (TvList.Item it : items) out.append(TvNames.show(it)).append('\n');
        return out.toString();
    }

    private static void searched(String name) {
        ReflectionHelpers.setStaticField(MainActivity.class, "lastFound",
                new ArrayList<>(Arrays.asList(new DeviceDiscovery.Found(name, HOST, 27183, ID, 1),
                        new DeviceDiscovery.Found("另一台", "10.0.0.97", 27183, ID2))));
    }

    /** 第 67 节：电视改了名，手机没再搜、直接连上：列表马上是新名。投着的时候又改、又搜到的，不被连上时的名字盖回去。 */
    @Test public void nameFromConnectingReachesTheListAtOnce() throws Exception {
        DeviceHistory.remember(ctx(), "旧名字", HOST, 27183, ID);
        launch();
        rig = new TipSessionTest.Rig();
        searched("旧名字");
        seen(SessionStatus.Phase.CONNECTING, "旧名字");
        assertTrue(listed(), listed().contains("旧名字"));
        seen(SessionStatus.Phase.CONNECTED, "新名字");
        String t = listed();
        assertTrue(t, t.contains("新名字") && !t.contains("旧名字") && t.contains("另一台"));
        List<DeviceDiscovery.Found> now = ReflectionHelpers.getStaticField(MainActivity.class, "lastFound");
        assertEquals("别的都不动", 1, now.get(0).pairQr);
        assertEquals(ID, now.get(0).tvId);
        searched("更新的名字");
        seen(SessionStatus.Phase.CONNECTED, "新名字");
        assertTrue(listed(), listed().contains("更新的名字"));
        // 断线重连又问到一次名字
        seen(SessionStatus.Phase.RECONNECTING, "新名字");
        seen(SessionStatus.Phase.CONNECTED, "第三个名字");
        assertTrue(listed(), listed().contains("第三个名字"));
    }

    /** 自己在手机上起的名字永远排在前面，电视改名只改小字里的原名。 */
    @Test public void nameGivenOnThePhoneStaysFirst() throws Exception {
        DeviceHistory.remember(ctx(), "旧名字", HOST, 27183, ID);
        TvNames.rename(ctx(), Target.of("旧名字", HOST, 27183), ID, "我起的");
        launch();
        rig = new TipSessionTest.Rig();
        searched("旧名字");
        seen(SessionStatus.Phase.CONNECTED, "新名字");
        assertTrue(listed(), listed().contains("我起的") && !listed().contains("新名字"));
        assertEquals("我起的", TvNames.show(Target.of("新名字", HOST, 27183), ID));
    }

    @Test public void renamedMatchesByIdThenAddress() {
        List<DeviceDiscovery.Found> l = Arrays.asList(new DeviceDiscovery.Found("甲", HOST, 27183, ID),
                new DeviceDiscovery.Found("乙", "10.0.0.97", 27183, null));
        assertEquals("新", TvPresence.renamed(l, Target.of("新", "10.0.0.99", 1), ID).get(0).name);
        assertEquals("地址换了主人", "甲", TvPresence.renamed(l, Target.of("新", HOST, 27183), ID2).get(0).name);
        assertEquals("新", TvPresence.renamed(l, Target.of("新", "10.0.0.97", 27183), ID2).get(1).name);
        assertEquals("没报名字", "甲", TvPresence.renamed(l, Target.of(null, HOST, 27183), ID).get(0).name);
    }

    /** 连上以后它又应答了：以应答为准，不出两份。 */
    @Test public void lateAnswerWinsOverTheKnock() {
        FakeLan.get().open(KEY);
        TvPresence.Round round = new TvPresence.Round(ctx(),
                Collections.singletonList(new DeviceHistory.Entry("示例电视", HOST, 27183, ID)), null);
        assertEquals(1, round.finish(Collections.emptyList()).size());
        assertEquals(0, round.finish(Collections.singletonList(TV)).size());
    }

    @Test public void cancelledRoundNeverKnocks() throws Exception {
        FakeLan.get().open(KEY);
        TvPresence.Round round = new TvPresence.Round(ctx(),
                Collections.singletonList(new DeviceHistory.Entry("示例电视", HOST, 27183, ID)), f -> fail("已经不用连了"));
        round.cancel();
        assertEquals(Collections.emptyList(), round.finish(Collections.emptyList()));
        assertEquals(Collections.emptyList(), FakeLan.get().knocked());
    }

    @Test public void knockSendsNothingAndClosesAtOnce() throws Exception {
        vpnOver(true);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            assertTrue(TvPresence.connects(ctx(), "127.0.0.1", server.getLocalPort(), 800, (n, s) -> { }));
            server.setSoTimeout(2_000);
            try (Socket s = server.accept()) {
                s.setSoTimeout(2_000);
                assertEquals("一个字节都没发就关了", -1, s.getInputStream().read());
            }
        }
        int closed;
        try (ServerSocket tmp = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closed = tmp.getLocalPort();
        }
        assertFalse(TvPresence.connects(ctx(), "127.0.0.1", closed, 800, (n, s) -> { }));
    }

    // 开着代理 / VPN：默认网络连什么都「成功」，只有绑在 Wi-Fi 上连的才算数。下面的端口都是真的连得上的

    /** 当前网络是 VPN；{@code wifi} = 底下还有没有 Wi-Fi，返回它。 */
    private static Network vpnOver(boolean wifi) {
        ConnectivityManager cm = ctx().getSystemService(ConnectivityManager.class);
        ShadowConnectivityManager nets = Shadows.shadowOf(cm);
        nets.clearAllNetworks();
        nets.setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_VPN, 0, true, true));
        caps(nets, cm.getActiveNetwork(), NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.TRANSPORT_WIFI);
        if (!wifi) return null;
        Network n = ShadowNetwork.newInstance(ConnectivityManager.TYPE_WIFI);
        nets.addNetwork(n, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
                ConnectivityManager.TYPE_WIFI, 0, true, true));
        caps(nets, n, NetworkCapabilities.TRANSPORT_WIFI);
        return n;
    }

    private static void caps(ShadowConnectivityManager nets, Network n, int... transports) {
        NetworkCapabilities c = ShadowNetworkCapabilities.newInstance();
        for (int t : transports) Shadows.shadowOf(c).addTransportType(t);
        nets.setNetworkCapabilities(n, c);
    }

    @Test public void knockGoesOverWifiEvenUnderVpn() throws Exception {
        Network wifi = vpnOver(true);
        List<Network> bound = new ArrayList<>();
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            assertTrue(TvPresence.connects(ctx(), "127.0.0.1", server.getLocalPort(), 800, (n, s) -> {
                assertFalse("先绑再连", s.isConnected());
                bound.add(n);
            }));
        }
        assertEquals("绑在 Wi-Fi 上，不是 VPN", Collections.singletonList(wifi), bound);
    }

    @Test public void knockCountsAsClosedWhenWifiCannotBeUsed() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            vpnOver(true);
            assertFalse("绑不上", TvPresence.connects(ctx(), "127.0.0.1", port, 800, (n, s) -> {
                throw new IOException("VPN 不让绕过");
            }));
            assertFalse("绑的时候出别的错", TvPresence.connects(ctx(), "127.0.0.1", port, 800, (n, s) -> {
                throw new SecurityException("不让绑");
            }));
            vpnOver(false);
            assertFalse("没有 Wi-Fi，不退回默认网络", TvPresence.connects(ctx(), "127.0.0.1", port, 800, (n, s) -> { }));
            server.setSoTimeout(200);
            try {
                server.accept();
                fail("一次都不该真的去连");
            } catch (java.net.SocketTimeoutException expected) {
            }
        }
    }

    @Test public void homeDoesNotSayOnlineWhenWifiCannotBeUsed() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress())) {
            DeviceHistory.remember(ctx(), "示例电视", "127.0.0.1", server.getLocalPort(), ID);
            vpnOver(true);
            TvPresence.knocker = (c, host, port, ms) -> TvPresence.connects(c, host, port, ms, (n, s) -> {
                throw new IOException("VPN 不让绕过");
            });
            launch();
            assertMissing("绑不上");
        }
    }

    /** 几台都不通：一起连，加起来也不超过一次的时间多一点。 */
    @Test public void slowKnocksRunTogether() {
        TvPresence.knocker = (ctx, host, port, timeoutMs) -> {
            try {
                Thread.sleep(timeoutMs * 10L);
            } catch (InterruptedException ignored) {
            }
            return true;
        };
        List<DeviceHistory.Entry> known = new ArrayList<>();
        for (int i = 1; i <= 8; i++) known.add(new DeviceHistory.Entry("电视" + i, "10.0.0." + i, 27183));
        long t0 = System.nanoTime();
        assertEquals(Arrays.asList(), TvPresence.stillOpen(ctx(), known, Collections.emptyList()));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("用了 " + ms + " 毫秒", ms < 2_500);
    }
}
