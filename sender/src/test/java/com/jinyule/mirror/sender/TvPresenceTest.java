package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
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
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/** 电视开着、搜索却听不到它时，首页写什么（第 65 节）。真 MainActivity，电视由 {@link FakeLan} 给。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xxhdpi")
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

    @Test public void tvSwitchedOnLaterTurnsOnlineByItselfThenNoMorePackets() {
        launchWithMissingTv();
        idle(9_000);
        assertEquals("离搜索不到 10 秒", 0, looks());
        idle(12_000);
        assertEquals("每 10 秒一次", 2, looks());
        assertEquals("只问这一台", Collections.singletonList(HOST), FakeLan.get().looks().get(0));
        assertMissing("还没开");
        FakeLan.get().answer(TV);
        idle(10_000);
        assertOnline("自己变过来");
        int n = looks();
        idle(60_000);
        assertEquals("都在线了，一个包也不发", n, looks());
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
        assertEquals(2, looks());
        assertEquals("在线的不问", Collections.singletonList("10.0.0.12"), FakeLan.get().looks().get(0));
        assertTrue(texts(), texts().contains(" · " + Copy.P_DEV_ONLINE));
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
        idle(11_000);
        FakeLan.get().releaseLook(new DeviceDiscovery.Found("示例电视", "10.0.0.77", 27183, ID));
        idle(100);
        assertMissing("地址变了");
        assertEquals(before, saved());
        FakeLan.get().answer(new DeviceDiscovery.Found("示例电视", "10.0.0.77", 27183, ID));
        leaveAndReturn(12_000);
        assertOnline("正常搜索认出来了");
        assertEquals("10.0.0.77", DeviceHistory.load(ctx()).get(0).host);
    }

    /** 随便什么记录碰上随便什么应答，单独问以后记录一个字节都不变。 */
    @Test public void lookingLeavesEveryRecordUntouched() {
        String[] ids = {ID, ID2, "33333333-3333-3333-3333-333333333333", "44444444-4444-4444-4444-444444444444"};
        Random r = new Random(20261224);
        int looks = 0;
        for (int c = 0; c < 150; c++) {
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
            String before = p.getString(DeviceHistory.KEY, "");
            controller = Robolectric.buildActivity(MainActivity.class, new Intent()).setup();
            idle(100);
            DeviceDiscovery.Found[] answers = new DeviceDiscovery.Found[1 + r.nextInt(3)];
            for (int i = 0; i < answers.length; i++) {
                answers[i] = new DeviceDiscovery.Found("新名" + i, "10.0.0." + (11 + r.nextInt(4)),
                        r.nextInt(6) == 0 ? 27190 : 27183, r.nextInt(4) == 0 ? null : ids[r.nextInt(4)]);
            }
            FakeLan.get().answer(answers);
            idle(10_600);
            looks += FakeLan.get().looks().size();
            assertEquals("第 " + c + " 组", before, p.getString(DeviceHistory.KEY, ""));
        }
        assertTrue("真的问过：" + looks, looks > 100);
    }

    /** 就算对得上，询问也只管在不在：名字、端口留给正常搜索去改。 */
    @Test public void lookingNeverRewritesTheRecord() {
        launchWithMissingTv();
        String before = saved();
        FakeLan.get().answer(new DeviceDiscovery.Found("改过名的", HOST, 27199, ID));
        idle(11_000);
        assertOnline("是它");
        assertEquals(before, saved());
        assertTrue("写的还是记录里的名字和地址：" + texts(), texts().contains("示例电视") && texts().contains(HOST + " · "));
    }

    @Test public void lookingStopsInBackground() {
        launchWithMissingTv();
        idle(11_000);
        assertEquals(1, looks());
        controller.pause();
        idle(60_000);
        assertEquals("进了后台就停", 1, looks());
    }

    @Test public void answerArrivingAfterLeavingIsDropped() {
        launchWithMissingTv();
        FakeLan.get().holdLooks();
        idle(11_000);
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

    @Test public void knockSendsNothingAndClosesAtOnce() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            assertTrue(TvPresence.connects("127.0.0.1", server.getLocalPort(), 800));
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
        assertFalse(TvPresence.connects("127.0.0.1", closed, 800));
    }

    /** 几台都不通：一起连，加起来也不超过一次的时间多一点。 */
    @Test public void slowKnocksRunTogether() {
        TvPresence.knocker = (host, port, timeoutMs) -> {
            try {
                Thread.sleep(timeoutMs * 10L);
            } catch (InterruptedException ignored) {
            }
            return true;
        };
        List<DeviceHistory.Entry> known = new ArrayList<>();
        for (int i = 1; i <= 8; i++) known.add(new DeviceHistory.Entry("电视" + i, "10.0.0." + i, 27183));
        long t0 = System.nanoTime();
        assertEquals(Arrays.asList(), TvPresence.stillOpen(known, Collections.emptyList()));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("用了 " + ms + " 毫秒", ms < 2_500);
    }
}
