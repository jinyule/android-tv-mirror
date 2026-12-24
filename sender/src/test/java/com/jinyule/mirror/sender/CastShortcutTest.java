package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.net.ConnectivityManager;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowToast;
import org.robolectric.util.ReflectionHelpers;

/** day4-shortcut（BEHAVIOR-SPEC §54）：长按图标的菜单、桌面图标、点了以后的入口、首页的提示和「放到桌面」。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class CastShortcutTest {
    private static final String ID_A = "7f3a41c8-0000-4000-8000-000000000001";
    private static final String ID_B = "b21c41c8-0000-4000-8000-000000000002";
    private static final int PORT = 27183;

    /** HermeticTestApp 在每个测试前把它换成「跳过」；这个类加载时可能已经换过，所以照产品那样重新取。 */
    private static final CastShortcutActivity.BeforeWholeScreen REAL_REMINDER = CastShortcutActivity::remind;

    private Object realEngine;
    private boolean engineSwapped;

    /** 只投一个 App 的引擎换成固定状态（真的在后台读系统设置，进程里只有一份，测试之间会串）。 */
    private void engine(boolean noWirelessDebugging) {
        if (!engineSwapped) realEngine = ReflectionHelpers.getStaticField(VdBuiltin.class, "instance");
        engineSwapped = true;
        VdBuiltinSnapshot snap = new VdBuiltinSnapshot.Builder().noWd(noWirelessDebugging).build();
        ReflectionHelpers.setStaticField(VdBuiltin.class, "instance", java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {VdBuiltinActions.class}, (p, m, a) -> {
                    Class<?> r = m.getReturnType();
                    if (r == VdBuiltinSnapshot.class) return snap;
                    if (r == boolean.class) return false;
                    if (r == int.class) return 0;
                    return r == long.class ? (Object) 0L : null;
                }));
    }

    private Application app;
    private ShortcutManager sm;
    private ActivityController<MainActivity> home;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        sm = app.getSystemService(ShortcutManager.class);
        shadowOf(sm).setIsRequestPinShortcutSupported(true);
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS);
        ReflectionHelpers.setStaticField(MainActivity.class, "manualItem", null);
        ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
        ReflectionHelpers.setStaticField(MirrorService.class, "lastEnd", null);
    }

    @After public void tearDown() {
        ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
        ReflectionHelpers.setStaticField(MainActivity.class, "manualItem", null);
        if (home != null) home.pause().stop().destroy();
        if (engineSwapped) ReflectionHelpers.setStaticField(VdBuiltin.class, "instance", realEngine);
    }

    // ---------------- 辅助 ----------------

    /** 投过示例甲：在历史最前。 */
    private void castedA() {
        DeviceHistory.remember(app, "示例甲", "10.0.0.8", PORT, ID_A);
    }

    private static DeviceDiscovery.Found tv(String name, String host, String id) {
        return new DeviceDiscovery.Found(name, host, PORT, id);
    }

    private static CastShortcuts.Ref ref(String tvId) {
        return CastShortcuts.Ref.of(new DeviceHistory.Entry("x", "10.9.9.9", PORT, tvId));
    }

    private ActivityController<CastShortcutActivity> tap(CastShortcuts.Ref ref) {
        ActivityController<CastShortcutActivity> c = Robolectric.buildActivity(CastShortcutActivity.class,
                CastShortcuts.intent(app, ref)).setup();
        ShadowLooper.idleMainLooper();
        return c;
    }

    private MainActivity openHome() {
        home = Robolectric.buildActivity(MainActivity.class, new Intent()).setup();
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        return home.get();
    }

    private void runningSession() {
        MirrorSession.Env env = (MirrorSession.Env) java.lang.reflect.Proxy.newProxyInstance(
                MirrorSession.Env.class.getClassLoader(), new Class<?>[] {MirrorSession.Env.class}, (p, m, a) -> {
                    Class<?> r = m.getReturnType();
                    return r == long.class ? (Object) 0L : r == int.class ? (Object) 0 : r == boolean.class ? false : null;
                });
        MirrorSession s = new MirrorSession(env, Target.of("示例甲", "10.0.0.8", PORT), Protocol.MODE_LOW_LATENCY,
                Protocol.FIT_CONTAIN, 1080, true, null);
        ReflectionHelpers.setField(s, "audio", new AudioSlot(null));
        ReflectionHelpers.setStaticField(MirrorService.class, "session", s);
        assertTrue(s.status().running());
    }

    private static void assertOpenedMain(Activity a) {
        Intent main = startedMain(a);
        assertNotNull("打开了首页 / 投屏页", main);
        assertNull("外面能看到的 Intent 里不带任何东西", main.getExtras());
        assertTrue(a.isFinishing());
    }

    /** 系统的录屏询问；没弹过时 null（打开首页也记在同一个队列里，跳过）。 */
    private static ShadowActivity.IntentForResult prompt(Activity a) {
        for (ShadowActivity.IntentForResult i = shadowOf(a).getNextStartedActivityForResult(); i != null;
                i = shadowOf(a).getNextStartedActivityForResult()) {
            if (i.requestCode >= 0 && i.intent.getComponent() != null
                    && i.intent.getComponent().getClassName().contains("mediaprojection")) return i;
        }
        return null;
    }

    /** 打开首页的那个 Intent；没打开过时 null（系统的录屏询问也记在同一个队列里，跳过）。 */
    private static Intent startedMain(Activity a) {
        for (Intent i = shadowOf(a).getNextStartedActivity(); i != null; i = shadowOf(a).getNextStartedActivity()) {
            if (i.getComponent() != null && MainActivity.class.getName().equals(i.getComponent().getClassName())) return i;
        }
        return null;
    }

    private static boolean shows(View v, String text) {
        if (v.getVisibility() != View.VISIBLE) return false;
        if (v instanceof TextView && plain(((TextView) v).getText()).contains(plain(text))) return true;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) if (shows(g.getChildAt(i), text)) return true;
        }
        return false;
    }

    /** 去掉断行规则插进去的看不见的字符。 */
    private static String plain(CharSequence s) {
        return s.toString().replaceAll("[\\u200B\\u2060\\u00A0\\u202F]", "");
    }

    private static View clickable(View v, String text) {
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View hit = clickable(g.getChildAt(i), text);
                if (hit != null) return hit;
            }
        }
        return v.isClickable() && shows(v, text) ? v : null;
    }

    private static HomeShortcut shortcut(MainActivity a) {
        return ReflectionHelpers.getField(a, "shortcut");
    }

    // ---------------- 菜单和桌面图标的内容 ----------------

    @Test public void menuFollowsTheLastTvAndItsName() {
        CastShortcuts.watch(app);
        assertTrue("没投过就没有这一项", sm.getDynamicShortcuts().isEmpty());

        castedA();
        ShadowLooper.idleMainLooper();
        List<ShortcutInfo> menu = sm.getDynamicShortcuts();
        assertEquals(1, menu.size());
        assertEquals("投到 示例甲-7F3A", menu.get(0).getLongLabel().toString());

        DeviceHistory.remember(app, "示例乙", "10.0.0.9", PORT, ID_B);
        ShadowLooper.idleMainLooper();
        assertEquals("只有一项，换成上次的那台", 1, sm.getDynamicShortcuts().size());
        assertEquals("投到 示例乙-B21C", sm.getDynamicShortcuts().get(0).getLongLabel().toString());
    }

    @Test public void iconCarriesNoAddressWhenTvHasAnId() {
        castedA();
        CastShortcuts.watch(app);
        Intent i = sm.getDynamicShortcuts().get(0).getIntent();
        assertEquals(CastShortcutActivity.class.getName(), i.getComponent().getClassName());
        assertEquals(Collections.singleton(CastShortcuts.EXTRA_TV_ID), i.getExtras().keySet());
    }

    @Test public void addressIsNeverUsedAsTheName() {
        DeviceHistory.remember(app, null, "10.0.0.8", PORT, null);
        CastShortcuts.watch(app);
        assertEquals("投到 电视", sm.getDynamicShortcuts().get(0).getLongLabel().toString());
    }

    @Test public void pinnedIconKeepsItsOwnTvAndFollowsRename() {
        castedA();
        CastShortcuts.watch(app);
        Activity a = Robolectric.buildActivity(Activity.class).get();
        CastShortcuts.requestPin(a, DeviceHistory.load(app).get(0), ok -> assertTrue(ok));
        ShadowLooper.idleMainLooper();

        // 后来投了别的电视，又给甲改了名、换了地址
        DeviceHistory.remember(app, "示例乙", "10.0.0.9", PORT, ID_B);
        DeviceHistory.onDiscovered(app, "10.0.0.88", PORT, ID_A, "示例丙");
        ShadowLooper.idleMainLooper();

        assertEquals(1, sm.getPinnedShortcuts().size());
        ShortcutInfo p = sm.getPinnedShortcuts().get(0);
        assertLabels(p, "示例丙-7F3A", "示例丙-7F3A");
        assertEquals(ID_A, p.getIntent().getStringExtra(CastShortcuts.EXTRA_TV_ID));
        assertTrue(CastShortcuts.isPinned(ref(ID_A)));
        assertFalse(CastShortcuts.isPinned(ref(ID_B)));
    }

    private static void assertLabels(ShortcutInfo s, String shortLabel, String longLabel) {
        assertEquals(shortLabel, s.getShortLabel().toString());
        assertEquals(longLabel, s.getLongLabel().toString());
    }

    private void pinA() {
        Activity a = Robolectric.buildActivity(Activity.class).get();
        CastShortcuts.requestPin(a, DeviceHistory.load(app).get(0), ok -> assertTrue(ok));
        ShadowLooper.idleMainLooper();
    }

    /** 有的桌面在图标下面显示长标签：桌面图标的长短标签都只写电视名，菜单照旧写「投到」。同一台电视也互不影响。 */
    @Test public void deskIconShowsOnlyTheNameWhileTheMenuSaysCastTo() {
        castedA();
        CastShortcuts.watch(app);
        pinA();
        CastShortcuts.sync(app);
        assertLabels(sm.getPinnedShortcuts().get(0), "示例甲-7F3A", "示例甲-7F3A");
        assertEquals(1, sm.getDynamicShortcuts().size());
        assertLabels(sm.getDynamicShortcuts().get(0), "示例甲-7F3A", "投到 示例甲-7F3A");

        TvNames.rename(app, Target.of("示例甲", "10.0.0.8", PORT), ID_A, "客厅");
        CastShortcuts.sync(app);
        assertLabels(sm.getPinnedShortcuts().get(0), "客厅", "客厅");
        assertLabels(sm.getDynamicShortcuts().get(0), "客厅", "投到 客厅");
    }

    @Test public void longNameOnTheDeskKeepsTheCodeInBothLabels() {
        DeviceHistory.remember(app, "名字很长的示例电视", "10.0.0.8", PORT, ID_A);
        CastShortcuts.watch(app);
        pinA();
        assertLabels(sm.getPinnedShortcuts().get(0), "名字很长…-7F3A", "名字很长…-7F3A");
        assertLabels(sm.getDynamicShortcuts().get(0), "名字很长…-7F3A", "投到 名字很长的示例电视-7F3A");
    }

    /** 旧版放上去的图标（和菜单同一个编号，长标签带「投到」）：升级后原地改名，不用重新放，也不多出一个。 */
    @Test public void iconPinnedByTheOldVersionIsUpdatedInPlace() {
        castedA();
        String id = ref(ID_A).id();
        assertEquals("旧图标靠这个编号更新，不能改", "tv-" + ID_A, id);
        ShortcutInfo old = new ShortcutInfo.Builder(app, id).setShortLabel("示例甲-7F3A").setLongLabel("投到 示例甲-7F3A")
                .setIntent(CastShortcuts.intent(app, ref(ID_A))).build();
        sm.setDynamicShortcuts(Collections.singletonList(old));
        sm.requestPinShortcut(old, null);

        CastShortcuts.watch(app);
        assertEquals(1, sm.getPinnedShortcuts().size());
        ShortcutInfo p = sm.getPinnedShortcuts().get(0);
        assertEquals(id, p.getId());
        assertLabels(p, "示例甲-7F3A", "示例甲-7F3A");
        assertEquals(1, sm.getDynamicShortcuts().size());
        assertLabels(sm.getDynamicShortcuts().get(0), "示例甲-7F3A", "投到 示例甲-7F3A");
        assertTrue(CastShortcuts.isPinned(ref(ID_A)));
    }

    /** 用户自己从菜单拖到桌面的图标：在菜单里时跟菜单写一样，换了上次的电视以后只写电视名，指的还是原来那台。 */
    @Test public void menuItemDraggedToTheDeskKeepsItsTv() {
        castedA();
        CastShortcuts.watch(app);
        sm.requestPinShortcut(sm.getDynamicShortcuts().get(0), null);
        CastShortcuts.sync(app);
        assertTrue("算已经放上，首页不再问", CastShortcuts.isPinned(ref(ID_A)));
        // 单测里的系统把固定过的那一项从菜单里拿掉了（真系统里两边都在），所以只看桌面那一份
        assertLabels(sm.getPinnedShortcuts().get(0), "示例甲-7F3A", "投到 示例甲-7F3A");

        DeviceHistory.remember(app, "示例乙", "10.0.0.9", PORT, ID_B);
        ShadowLooper.idleMainLooper();
        CastShortcuts.sync(app);
        ShortcutInfo p = sm.getPinnedShortcuts().get(0);
        assertEquals(ID_A, p.getIntent().getStringExtra(CastShortcuts.EXTRA_TV_ID));
        assertLabels(p, "示例甲-7F3A", "示例甲-7F3A");
        assertLabels(sm.getDynamicShortcuts().get(0), "示例乙-B21C", "投到 示例乙-B21C");
    }

    /** 照真系统来：固定过的那一项菜单里也还在，同一个编号两边一起改；记下写了几次。 */
    @org.robolectric.annotation.Implements(ShortcutManager.class)
    public static class RealLikeShortcuts extends org.robolectric.shadows.ShadowShortcutManager {
        static final List<ShortcutInfo> menu = new ArrayList<>();
        static final List<ShortcutInfo> desk = new ArrayList<>();
        static int writes;

        private static boolean replace(List<ShortcutInfo> in, List<ShortcutInfo> by) {
            in.replaceAll(o -> by.stream().filter(n -> n.getId().equals(o.getId())).findFirst().orElse(o));
            return true;
        }

        @org.robolectric.annotation.Implementation
        @Override protected List<ShortcutInfo> getDynamicShortcuts() {
            return new ArrayList<>(menu);
        }

        @org.robolectric.annotation.Implementation
        @Override protected List<ShortcutInfo> getPinnedShortcuts() {
            return new ArrayList<>(desk);
        }

        @org.robolectric.annotation.Implementation
        @Override protected boolean setDynamicShortcuts(List<ShortcutInfo> l) {
            writes++;
            menu.clear();
            menu.addAll(l);
            return replace(desk, l);
        }

        @org.robolectric.annotation.Implementation
        @Override protected boolean updateShortcuts(List<ShortcutInfo> l) {
            writes++;
            return replace(menu, l) && replace(desk, l);
        }
    }

    /** 从菜单拖出来的那一项和菜单同一个编号：桌面和菜单要的写法不一样的话，每次同步都会来回改（系统限制后台写的次数）。 */
    @Test @Config(shadows = RealLikeShortcuts.class) public void draggedMenuItemIsNotRewrittenOnEverySync() {
        RealLikeShortcuts.menu.clear();
        RealLikeShortcuts.desk.clear();
        castedA();
        CastShortcuts.sync(app);
        RealLikeShortcuts.desk.addAll(sm.getDynamicShortcuts());
        assertEquals(1, RealLikeShortcuts.desk.size());
        RealLikeShortcuts.writes = 0;
        CastShortcuts.sync(app);
        CastShortcuts.sync(app);
        assertEquals("没有变化就不往系统写", 0, RealLikeShortcuts.writes);
        assertTrue(CastShortcuts.isPinned(ref(ID_A)));
        assertLabels(sm.getDynamicShortcuts().get(0), "示例甲-7F3A", "投到 示例甲-7F3A");
    }

    /** 点了图标分不出是菜单还是桌面上的：两个编号都告诉系统。 */
    @Test public void tapReportsBothTheMenuItemAndTheDeskIcon() {
        castedA();
        CastShortcuts.Ref a = ref(ID_A);
        tap(a);
        List<String> used = shadowOf(sm).getReportedShortcutsUsed();
        assertEquals(java.util.Arrays.asList("menu-tv-" + ID_A, "tv-" + ID_A), used);
    }

    /** 放图标时电视还没报过 tvId：学到以后补进图标，再换地址也认得出。 */
    @Test public void iconPinnedByAddressLearnsTheId() {
        DeviceHistory.remember(app, "示例甲", "10.0.0.8", PORT, null);
        CastShortcuts.watch(app);
        Activity a = Robolectric.buildActivity(Activity.class).get();
        CastShortcuts.requestPin(a, DeviceHistory.load(app).get(0), ok -> { });
        ShadowLooper.idleMainLooper();
        DeviceHistory.onDiscovered(app, "10.0.0.8", PORT, ID_A, "示例甲");
        ShadowLooper.idleMainLooper();
        DeviceHistory.onDiscovered(app, "10.0.0.88", PORT, ID_A, "示例甲");
        ShadowLooper.idleMainLooper();
        CastShortcuts.Ref ref = CastShortcuts.Ref.of(sm.getPinnedShortcuts().get(0).getIntent());
        assertEquals(0, ref.indexIn(DeviceHistory.load(app)));
    }

    // ---------------- 安全 ----------------

    @Test public void entryIsNotExported() throws Exception {
        ActivityInfo ai = app.getPackageManager().getActivityInfo(
                new ComponentName(app, CastShortcutActivity.class), 0);
        assertFalse("别的 App 打不开入口", ai.exported);
    }

    /** 就算 Intent 被塞了陌生地址：不去连，也不去问它。 */
    @Test public void unknownAddressIsNeverContacted() {
        castedA();
        Intent i = CastShortcuts.intent(app, null).putExtra(CastShortcuts.EXTRA_ADDRESS, "10.6.6.6:27183");
        CastShortcutActivity a = Robolectric.buildActivity(CastShortcutActivity.class, i).setup().get();
        ShadowLooper.idleMainLooper();
        assertEquals(0, FakeLan.get().searches());
        assertEquals(HomeShortcut.Kind.REMOVED, HomeShortcut.notice().kind);
        assertOpenedMain(a);
    }

    // ---------------- 点了图标 ----------------

    /** 两下：点图标 → 系统询问；同意 → 开始投，地址用电视现在的。 */
    @Test public void tapAsksThenCastsToTheNewAddress() {
        castedA();
        FakeLan.get().answer(tv("示例甲", "10.0.0.88", ID_A));
        CastShortcutActivity a = tap(ref(ID_A)).get();
        ShadowActivity.IntentForResult ask = prompt(a);
        assertNotNull("直接弹系统的录屏询问", ask);
        assertFalse(a.isFinishing());

        shadowOf(a).receiveResult(ask.intent, Activity.RESULT_OK, new Intent("grant"));
        Intent start = shadowOf(app).getNextStartedService();
        assertEquals(MirrorService.ACTION_START, start.getAction());
        assertEquals("10.0.0.88", start.getStringExtra(MirrorService.EXTRA_HOST));
        assertFalse("整个屏幕，不是单独投", start.hasExtra("castApp"));
        assertEquals("10.0.0.88", DeviceHistory.load(app).get(0).host);

        assertFalse("会话没建起来先不打开投屏页", a.isFinishing());
        runningSession();
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
        assertOpenedMain(a);
    }

    @Test public void cancelledPromptGoesBackQuietly() {
        castedA();
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
        CastShortcutActivity a = tap(ref(ID_A)).get();
        ShadowActivity.IntentForResult ask = prompt(a);
        shadowOf(a).receiveResult(ask.intent, Activity.RESULT_CANCELED, null);
        assertTrue(a.isFinishing());
        assertNull("不打开首页", startedMain(a));
        assertNull(shadowOf(app).getNextStartedService());
        assertEquals(CopyShortcut.SH_NOT_STARTED, ShadowToast.getTextOfLatestToast());
    }

    @Test public void tapWhileCastingOpensTheCastPageOnly() {
        castedA();
        runningSession();
        CastShortcutActivity a = tap(ref(ID_A)).get();
        assertEquals("不找电视、不弹询问", 0, FakeLan.get().searches());
        assertOpenedMain(a);
        assertNull(shadowOf(app).getNextStartedService());
        assertNull(HomeShortcut.notice());
    }

    /** 询问开着时别处已经投上：不投第二遍。 */
    @Test public void grantAfterAnotherCastStartedDoesNotStartTwice() {
        castedA();
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
        CastShortcutActivity a = tap(ref(ID_A)).get();
        ShadowActivity.IntentForResult ask = prompt(a);
        runningSession();
        shadowOf(a).receiveResult(ask.intent, Activity.RESULT_OK, new Intent("grant"));
        assertNull(shadowOf(app).getNextStartedService());
        assertOpenedMain(a);
    }

    /** 地址被另一台电视占了（tvId 不同）：算没找到，不能投错。 */
    @Test public void anotherTvOnTheOldAddressIsNotUsed() {
        castedA();
        FakeLan.get().answer(tv("示例乙", "10.0.0.8", ID_B));
        CastShortcutActivity a = tap(ref(ID_A)).get();
        assertNull("不弹询问", prompt(a));
        assertEquals(HomeShortcut.Kind.NOT_FOUND, HomeShortcut.notice().kind);
        assertTrue(a.isFinishing());
    }

    // 路由器挡了搜索的包（第 65 节）：图标自己也连一下端口

    @Test public void tapCastsWhenOnlyThePortAnswers() {
        castedA();
        FakeLan.get().open("10.0.0.8:27183");
        CastShortcutActivity a = tap(ref(ID_A)).get();
        ShadowActivity.IntentForResult ask = prompt(a);
        assertNotNull("不用先去首页", ask);
        assertNull(HomeShortcut.notice());
        assertEquals("只连要投的这台，一次", Collections.singletonList("10.0.0.8:27183"), FakeLan.get().knocked());
        shadowOf(a).receiveResult(ask.intent, Activity.RESULT_OK, new Intent("grant"));
        assertEquals("10.0.0.8", shadowOf(app).getNextStartedService().getStringExtra(MirrorService.EXTRA_HOST));
    }

    /** 还在等的时候端口就连上了：马上接着问，不等 2.5 秒；搜索后来结束也不再问第二次。 */
    @Test public void tapGoesOnAsSoonAsThePortAnswers() throws Exception {
        castedA();
        FakeLan.get().hold().open("10.0.0.8:27183");
        CastShortcutActivity a = tap(ref(ID_A)).get();
        assertNull(prompt(a));
        TipSessionTest.await("连端口", () -> !FakeLan.get().knocked().isEmpty());
        Thread.sleep(100);
        ShadowLooper.idleMainLooper();
        assertNotNull("搜索还没结束就接着问了", prompt(a));
        FakeLan.get().release();
        ShadowLooper.idleMainLooper();
        assertNull("不问第二次", prompt(a));
        assertNull(HomeShortcut.notice());
        assertFalse(a.isFinishing());
    }

    @Test public void portIsNotTrustedWhenAnotherTvAnswersThere() {
        castedA();
        FakeLan.get().open("10.0.0.8:27183").answer(tv("示例乙", "10.0.0.8", ID_B));
        assertNull("不弹询问", prompt(tap(ref(ID_A)).get()));
        assertEquals(HomeShortcut.Kind.NOT_FOUND, HomeShortcut.notice().kind);
        assertTrue(FakeLan.get().knocked().isEmpty());
    }

    @Test public void answeredTvIsNotKnocked() {
        castedA();
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
        assertNotNull(prompt(tap(ref(ID_A)).get()));
        assertTrue(FakeLan.get().knocked().isEmpty());
    }

    /** 已经说了「没找到」，首页后来确认它在：只收掉提示，不自己开投。 */
    @Test public void homeFindingItLaterOnlyDropsTheCard() {
        castedA();
        tap(ref(ID_A));
        assertEquals(HomeShortcut.Kind.NOT_FOUND, HomeShortcut.notice().kind);
        FakeLan.get().open("10.0.0.8:27183");
        shadowOf(app).clearNextStartedActivities();
        MainActivity a = openHome();
        assertFalse(shows(shortcut(a).card, "没找到"));
        assertNull("没有自己开投", shadowOf(app).getNextStartedService());
        assertNull(shadowOf(a).getNextStartedActivity());
    }

    @Test public void oldTvWithoutIdIsMatchedByAddress() {
        DeviceHistory.remember(app, "老电视", "10.0.0.7", PORT, null);
        FakeLan.get().answer(tv("老电视", "10.0.0.7", null));
        CastShortcutActivity a = tap(CastShortcuts.Ref.of(DeviceHistory.load(app).get(0))).get();
        assertNotNull(prompt(a));
        assertNull(HomeShortcut.notice());
    }

    @Test public void noNetworkSaysSoWithoutSearching() {
        castedA();
        shadowOf(app.getSystemService(ConnectivityManager.class)).setActiveNetworkInfo(null);
        tap(ref(ID_A));
        assertEquals(0, FakeLan.get().searches());
        assertEquals(HomeShortcut.Kind.NO_NETWORK, HomeShortcut.notice().kind);
    }

    @Test public void neverCastOpensHomeToAddATv() {
        CastShortcutActivity a = tap(null).get();
        assertEquals(HomeShortcut.Kind.NO_TV, HomeShortcut.notice().kind);
        assertOpenedMain(a);
    }

    @Test public void slowSearchShowsWhichTvItIsLookingFor() {
        castedA();
        FakeLan.get().hold();
        CastShortcutActivity a = tap(ref(ID_A)).get();
        String finding = Copy.f(CopyShortcut.SH_FINDING, "示例甲-7F3A");
        assertFalse(shows(a.getWindow().getDecorView(), finding));
        ShadowLooper.idleMainLooper(CastShortcutActivity.FINDING_SHOW_MS, TimeUnit.MILLISECONDS);
        assertTrue(shows(a.getWindow().getDecorView(), finding));
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A)).release();
        ShadowLooper.idleMainLooper();
        assertNotNull(prompt(a));
        assertFalse("询问后面不留「正在找」", shows(a.getWindow().getDecorView(), finding));
    }

    /** 首次提醒的调用点：在录屏询问之前，没点继续就不问。 */
    @Test public void reminderComesBeforeThePrompt() {
        castedA();
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
        AtomicReference<Runnable> go = new AtomicReference<>();
        CastShortcutActivity.beforeWholeScreen = (activity, ok, toSingle, quit) -> go.set(ok);
        CastShortcutActivity a = tap(ref(ID_A)).get();
        assertNull(prompt(a));
        go.get().run();
        assertNotNull(prompt(a));
    }

    @Test public void missingSoundPermissionIsAskedOnlyOnce() {
        castedA();
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO);
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
        CastShortcutActivity first = tap(ref(ID_A)).get();
        assertEquals(1, shadowOf(first).getLastRequestedPermission().requestedPermissions.length);
        first.onRequestPermissionsResult(2, new String[0], new int[0]);
        CastShortcutActivity second = tap(ref(ID_A)).get();
        assertNull(shadowOf(second).getLastRequestedPermission());
        assertNotNull(prompt(second));
    }

    /** 询问开着时入口被系统回收：重建后不重新找，结果回来接着投。 */
    @Test public void recreatedEntryStillStartsWithTheGrant() {
        castedA();
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
        ActivityController<CastShortcutActivity> c = tap(ref(ID_A));
        Bundle state = new Bundle();
        c.saveInstanceState(state);
        CastShortcutActivity again = Robolectric.buildActivity(CastShortcutActivity.class,
                CastShortcuts.intent(app, ref(ID_A))).create(state).get();
        ShadowLooper.idleMainLooper();
        assertEquals(1, FakeLan.get().searches());
        again.onActivityResult(1, Activity.RESULT_OK, new Intent("grant"));
        assertEquals("10.0.0.8", shadowOf(app).getNextStartedService().getStringExtra(MirrorService.EXTRA_HOST));
    }

    // ---------------- 首页的提示 ----------------

    @Test public void notFoundCardRetriesTheSameTv() {
        castedA();
        DeviceHistory.remember(app, "示例乙", "10.0.0.9", PORT, ID_B);
        tap(ref(ID_A));
        MainActivity a = openHome();
        HomeShortcut s = shortcut(a);
        assertTrue(shows(s.card, "没找到「示例甲-7F3A」"));
        TvList.Item chosen = ReflectionHelpers.getStaticField(MainActivity.class, "manualItem");
        assertEquals("首页选中图标指的那台，不是上次那台", ID_A, chosen.tvId);

        clickable(s.card, CopyShortcut.SH_RETRY).performClick();
        Intent retry = shadowOf(a).getNextStartedActivity();
        assertEquals(CastShortcutActivity.class.getName(), retry.getComponent().getClassName());
        assertEquals(ID_A, retry.getStringExtra(CastShortcuts.EXTRA_TV_ID));
        assertFalse(shows(s.card, "没找到"));
    }

    @Test public void notFoundCardGoesAwayOnceHomeFindsTheTv() {
        castedA();
        tap(ref(ID_A));
        FakeLan.get().hold();
        MainActivity a = openHome();
        assertTrue(shows(shortcut(a).card, "没找到"));
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A)).release();
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        assertFalse(shows(shortcut(a).card, "没找到"));
    }

    @Test public void removedTvIsExplainedWithAWayBack() {
        castedA();
        tap(ref(ID_B));
        MainActivity a = openHome();
        HomeShortcut s = shortcut(a);
        assertTrue(shows(s.card, CopyShortcut.SH_REMOVED_TITLE));
        clickable(s.card, CopyShortcut.SH_SCAN).performClick();
        assertEquals(ScanActivity.class.getName(), shadowOf(a).getNextStartedActivity().getComponent().getClassName());
    }

    /** 首页对外开放：别的 App 带着入口的参数打开首页，不出提示、不开始投。 */
    @Test public void homeIgnoresShortcutExtrasFromOutside() {
        castedA();
        home = Robolectric.buildActivity(MainActivity.class, new Intent(CastShortcuts.ACTION_CAST)
                .putExtra(CastShortcuts.EXTRA_ADDRESS, "10.6.6.6:27183")).setup();
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        assertNull(HomeShortcut.notice());
        assertNull(prompt(home.get()));
    }

    // ---------------- 放到桌面 ----------------

    private void castWorkedOnce() {
        app.getSharedPreferences("shortcut", Context.MODE_PRIVATE).edit().putBoolean("castOnce", true).apply();
    }

    @Test public void pinRowNeedsOneSuccessfulCast() {
        castedA();
        MainActivity a = openHome();
        HomeShortcut s = shortcut(a);
        assertEquals("只选过、没投成过", View.GONE, s.pinRow.getVisibility());
        Target t = Target.of("示例甲", "10.0.0.8", PORT);
        s.bind(new SessionStatus(SessionStatus.Phase.CONNECTED, t, 0, 0, null, null, Protocol.MODE_LOW_LATENCY,
                Protocol.FIT_CONTAIN, 1080, SessionStatus.Audio.ON, 1, false, null), null, 0, false, false);
        assertEquals("投屏中不显示", View.GONE, s.pinRow.getVisibility());
        a.refreshStatus();
        assertTrue(shows(s.pinRow, "以后点一下图标，就投到「示例甲-7F3A」"));
    }

    @Test public void pinRowDisappearsOncePinnedAndComesBackWhenRemoved() {
        castedA();
        castWorkedOnce();
        MainActivity a = openHome();
        HomeShortcut s = shortcut(a);
        clickable(s.pinRow, CopyShortcut.SH_PIN_ROW).performClick();
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS);
        assertEquals(1, sm.getPinnedShortcuts().size());
        assertEquals(View.GONE, s.pinRow.getVisibility());
        assertNull("放上去了就没有别的说明", HomeShortcut.notice());

        // 用户从桌面删掉图标，再回到镜投
        ReflectionHelpers.callStaticMethod(org.robolectric.shadows.ShadowShortcutManager.class, "reset");
        shadowOf(sm).setIsRequestPinShortcutSupported(true);
        home.pause().resume();
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        assertEquals(View.VISIBLE, s.pinRow.getVisibility());
    }

    @Test public void unsupportedLauncherHidesTheRowAndExplainsInHelp() {
        shadowOf(sm).setIsRequestPinShortcutSupported(false);
        castedA();
        castWorkedOnce();
        MainActivity a = openHome();
        assertEquals(View.GONE, shortcut(a).pinRow.getVisibility());
        PhoneUi ui = new PhoneUi(a, PhoneColors.of(a));
        assertTrue(shows(PhonePanels.help(ui, "", () -> { }, () -> { }, () -> { }), CopyShortcut.SH_HELP_TITLE));
        shadowOf(sm).setIsRequestPinShortcutSupported(true);
        CastShortcuts.sync(app);
        assertFalse(shows(PhonePanels.help(ui, "", () -> { }, () -> { }, () -> { }), CopyShortcut.SH_HELP_TITLE));
    }

    private static final int DIRECT = 3;

    /** 点「放到桌面」。单测里的系统一收到请求就算放上了，所以点完马上清掉，当成桌面没放。 */
    private void pinWithoutResult(HomeShortcut s) {
        View row = clickable(s.pinRow, CopyShortcut.SH_PIN_ROW);
        assertNotNull(row);
        row.performClick();
        assertEquals(1, sm.getPinnedShortcuts().size());
        unpin();
    }

    private void unpin() {
        ReflectionHelpers.callStaticMethod(org.robolectric.shadows.ShadowShortcutManager.class, "reset");
        shadowOf(sm).setIsRequestPinShortcutSupported(true);
    }

    private HomeShortcut readyToPin() {
        castedA();
        castWorkedOnce();
        MainActivity a = openHome();
        home.windowFocusChanged(true);
        ShadowLooper.idleMainLooper();
        return shortcut(a);
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    /** 桌面收下请求却什么都不做：说清楚手机没让放，不教拖。 */
    @Test public void silentLauncherSaysThePhoneBlockedIt() {
        HomeShortcut s = readyToPin();
        pinWithoutResult(s);
        idle(HomeShortcut.PIN_SILENT_MS - 200);
        assertFalse(shows(s.card, CopyShortcut.SH_BLOCKED_TITLE));
        idle(1000);
        assertTrue(shows(s.card, CopyShortcut.SH_BLOCKED_TITLE));
        assertTrue(shows(s.card, CopyShortcut.SH_BLOCKED_BODY));
        assertEquals("那一行留着，回来还要再点", View.VISIBLE, s.pinRow.getVisibility());
    }

    /** iQOO 实测：桌面的确认页打开 43 毫秒就自己关掉，焦点离开过一下，也是没反应。 */
    @Test public void aConfirmPageThatClosesItselfIsNotAPrompt() {
        HomeShortcut s = readyToPin();
        pinWithoutResult(s);
        home.pause().windowFocusChanged(false);
        idle(43);
        home.resume().windowFocusChanged(true);
        idle(2000);
        assertTrue(shows(s.card, CopyShortcut.SH_BLOCKED_TITLE));
    }

    /** 询问开着、用户还没点：等多久都不说「没让放」；点了取消也不说。 */
    @Test public void anOpenOrCancelledPromptIsNotBlocked() {
        HomeShortcut s = readyToPin();
        pinWithoutResult(s);
        home.pause().windowFocusChanged(false);
        idle(10_000);
        assertNull(HomeShortcut.notice());
        home.resume().windowFocusChanged(true);
        idle(3000);
        assertNull(HomeShortcut.notice());
    }

    /** 询问弹出来不到 1.5 秒就点了取消：焦点早回来了，也不算没反应。 */
    @Test public void aQuicklyCancelledPromptIsNotBlocked() {
        HomeShortcut s = readyToPin();
        pinWithoutResult(s);
        idle(200);
        home.pause().windowFocusChanged(false);
        idle(700);
        home.resume().windowFocusChanged(true);
        idle(3000);
        assertNull(HomeShortcut.notice());
    }

    /** 给了权限的有的桌面不问、直接放上：没弹询问也不能说没让放。 */
    @Test public void pinnedWithoutAPromptIsNotBlocked() {
        HomeShortcut s = readyToPin();
        clickable(s.pinRow, CopyShortcut.SH_PIN_ROW).performClick();
        idle(3000);
        assertNull(HomeShortcut.notice());
        assertEquals(View.GONE, s.pinRow.getVisibility());
        assertTrue(shows(home.get().getWindow().getDecorView(), CopyShortcut.SH_PINNED));
    }

    /** 系统还没读完就不下结论，读完发现放上了就不出提示。 */
    @Test public void waitsForTheSystemBeforeSayingBlocked() {
        HomeShortcut s = readyToPin();
        clickable(s.pinRow, CopyShortcut.SH_PIN_ROW).performClick();
        List<Runnable> slow = new ArrayList<>();
        CastShortcuts.worker = slow::add;
        idle(5000);
        assertNull(HomeShortcut.notice());
        CastShortcuts.worker = Runnable::run;
        for (Runnable r : slow) r.run();
        idle(1000);
        assertNull(HomeShortcut.notice());
        assertEquals(View.GONE, s.pinRow.getVisibility());
    }

    /** 桌面直接拒绝：马上说，不能点了没反应。 */
    @Test public void refusedPinSaysThePhoneBlockedIt() {
        castedA();
        castWorkedOnce();
        MainActivity a = openHome();
        HomeShortcut s = shortcut(a);
        shadowOf(sm).setIsRequestPinShortcutSupported(false);
        clickable(s.pinRow, CopyShortcut.SH_PIN_ROW).performClick();
        ShadowLooper.idleMainLooper();
        assertTrue(shows(s.card, CopyShortcut.SH_BLOCKED_TITLE));
    }

    /** 从设置回来：图标已经放上了就收掉提示；没放上，提示留着。 */
    @Test public void comingBackChecksWhetherItIsPinned() {
        HomeShortcut s = readyToPin();
        pinWithoutResult(s);
        idle(2000);
        clickable(s.card, CopyShortcut.SH_ALLOW).performClick();
        home.pause().windowFocusChanged(false);
        // 在设置里找了四分多钟，早过了等询问的 60 秒
        idle(4 * 60_000 + 30_000);
        home.resume().windowFocusChanged(true);
        idle(1000);
        assertTrue("还没放上，说明留着照着做", shows(s.card, CopyShortcut.SH_BLOCKED_TITLE));

        home.pause();
        DeviceHistory.Entry e = DeviceHistory.load(app).get(0);
        CastShortcuts.requestPin(home.get(), e, ok -> { });
        home.resume();
        idle(1000);
        assertNull(HomeShortcut.notice());
        assertFalse(shows(s.card, CopyShortcut.SH_BLOCKED_TITLE));
        assertTrue(shows(home.get().getWindow().getDecorView(), CopyShortcut.SH_PINNED));
    }

    /** 去过设置、回来再点还是没反应：换一种说法，不让人一直试；再去就直接到应用信息页。 */
    @Test public void stillBlockedAfterSettingsOffersTheMenuInstead() {
        HomeShortcut s = readyToPin();
        MainActivity a = home.get();
        pinWithoutResult(s);
        idle(2000);
        startedMain(a); // 清空之前打开过的页面
        clickable(s.card, CopyShortcut.SH_ALLOW).performClick();
        assertEquals("com.vivo.permissionmanager", shadowOf(a).getNextStartedActivity().getComponent().getPackageName());

        pinWithoutResult(s);
        assertFalse("再点一次先收掉旧说明", shows(s.card, CopyShortcut.SH_BLOCKED_TITLE));
        idle(2000);
        assertTrue(shows(s.card, CopyShortcut.SH_STILL_BLOCKED_BODY));
        clickable(s.card, CopyShortcut.SH_ALLOW).performClick();
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(a).getNextStartedActivity().getAction());
    }

    /** 直达的页面都没有时退到镜投的应用信息页，再不行退到系统设置，全打不开才算失败。 */
    @Test public void settingsFallBackPageByPage() throws Exception {
        Activity a = Robolectric.buildActivity(Activity.class).setup().get();
        shadowOf(app).checkActivities(true);
        assertFalse(ShortcutSettings.open(a, true));
        List<Intent> pages = ShortcutSettings.pages(app.getPackageName(), true);
        assertEquals(DIRECT + 2, pages.size());
        for (int i = pages.size() - 1; i >= 0; i--) {
            Intent page = pages.get(i);
            ComponentName c = page.getComponent() != null ? page.getComponent()
                    : new ComponentName(page.getPackage() != null ? page.getPackage() : "com.android.settings", "test.Page" + i);
            shadowOf(app.getPackageManager()).addActivityIfNotPresent(c);
            if (page.getAction() != null) {
                IntentFilter f = new IntentFilter(page.getAction());
                f.addCategory(Intent.CATEGORY_DEFAULT);
                if (page.getData() != null) f.addDataScheme(page.getData().getScheme());
                shadowOf(app.getPackageManager()).addIntentFilterForActivity(c, f);
            }
            assertTrue(ShortcutSettings.open(a, true));
            Intent opened = shadowOf(a).getNextStartedActivity();
            assertEquals(page.getAction(), opened.getAction());
            assertEquals(page.getComponent(), opened.getComponent());
        }
        for (Intent page : pages.subList(0, DIRECT)) {
            String key = page.getAction() == null ? "packagename" : "extra_pkgname";
            assertEquals("没带要看哪个 App，页面会一闪就关", app.getPackageName(), page.getStringExtra(key));
        }
        Intent details = pages.get(DIRECT);
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, details.getAction());
        assertEquals("package:" + app.getPackageName(), details.getDataString());
    }

    // ---------------- 和首页接起来：起的名字、第一次提醒、只摆一张卡 ----------------

    @Test public void iconsUseTheGivenName() {
        CastShortcuts.watch(app);
        castedA();
        castWorkedOnce();
        TvNames.rename(app, Target.of("示例甲", "10.0.0.8", PORT), ID_A, "客厅");
        CastShortcuts.sync(app);
        assertEquals("投到 客厅", sm.getDynamicShortcuts().get(0).getLongLabel().toString());
        assertTrue(shows(shortcut(openHome()).pinRow, "投到「客厅」"));
    }

    @Test public void addressOnlyTvIsNeverShownAsAnAddress() {
        DeviceHistory.remember(app, null, "10.0.0.8", PORT, null);
        CastShortcuts.sync(app);
        assertEquals("投到 电视", sm.getDynamicShortcuts().get(0).getLongLabel().toString());
        TvNames.rename(app, Target.of(null, "10.0.0.8", PORT), null, "客厅");
        CastShortcuts.sync(app);
        assertEquals("投到 客厅", sm.getDynamicShortcuts().get(0).getLongLabel().toString());
    }

    /** 在首页改名，菜单和桌面图标马上跟着改（起的名字不在历史里，历史的监听听不到）。 */
    @Test public void renamingAtHomeUpdatesIcons() {
        castedA();
        MainActivity a = openHome();
        assertEquals("投到 示例甲-7F3A", sm.getDynamicShortcuts().get(0).getLongLabel().toString());
        CastShortcuts.requestPin(a, DeviceHistory.load(app).get(0), ok -> { });
        ReflectionHelpers.callInstanceMethod(a, "showRename", ReflectionHelpers.ClassParameter.from(TvList.Item.class,
                new TvList.Item(Target.of("示例甲", "10.0.0.8", PORT), ID_A, true, false)),
                ReflectionHelpers.ClassParameter.from(String.class, null));
        HomePanels.Rename r = ReflectionHelpers.getField(a, "rename");
        r.field.setText("客厅");
        r.field.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        assertEquals("投到 客厅", sm.getDynamicShortcuts().get(0).getLongLabel().toString());
        assertLabels(sm.getPinnedShortcuts().get(0), "客厅", "客厅");
    }

    /** 用产品里真正的提醒点图标，电视找得到。 */
    private CastShortcutActivity tapWithReminder() {
        CastShortcutActivity.beforeWholeScreen = REAL_REMINDER;
        castedA();
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
        return tap(ref(ID_A)).get();
    }

    private static View reminder() {
        android.app.Dialog d = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        return d == null || !d.isShowing() ? null : d.getWindow().getDecorView();
    }

    @Test public void firstTapRemindsBeforeThePromptOnlyOnce() {
        CastShortcutActivity a = tapWithReminder();
        assertTrue(shows(reminder(), CopyHome.HM_REMIND_TITLE));
        assertNull("没点继续之前不问录屏", prompt(a));
        clickable(reminder(), CopyHome.HM_REMIND_GO).performClick();
        ShadowLooper.idleMainLooper();
        assertNotNull(prompt(a));
        assertFalse(a.isFinishing());
        assertFalse(ScreenCastReminder.needed(app));

        CastShortcutActivity second = tap(ref(ID_A)).get();
        assertNull(reminder());
        assertNotNull(prompt(second));
    }

    @Test public void closingTheReminderGoesBackToTheDesktop() {
        CastShortcutActivity a = tapWithReminder();
        org.robolectric.shadows.ShadowDialog.getLatestDialog().cancel();
        ShadowLooper.idleMainLooper();
        assertTrue(a.isFinishing());
        assertNull(prompt(a));
        assertNull("不打开首页", startedMain(a));
        assertEquals(CopyShortcut.SH_NOT_STARTED, ShadowToast.getTextOfLatestToast());
        assertTrue("不算提醒过", ScreenCastReminder.needed(app));
    }

    /** 提醒开着时页面被系统收走：对话框跟着关，不当成用户说不投。 */
    @Test public void reminderIsClosedWithThePage() {
        CastShortcutActivity.beforeWholeScreen = REAL_REMINDER;
        castedA();
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
        ActivityController<CastShortcutActivity> c = tap(ref(ID_A));
        assertNotNull(reminder());
        c.pause().stop().destroy();
        ShadowLooper.idleMainLooper();
        assertNull(reminder());
        assertNull(ShadowToast.getTextOfLatestToast());
    }

    /** 「改用只投一个 App」：首页接着投图标指的那台，而不是首页本来选中的那台。 */
    @Test public void reminderCanSwitchToSingleForTheSameTv() {
        engine(false);
        CastShortcutActivity a = tapWithReminder();
        DeviceHistory.remember(app, "示例乙", "10.0.0.9", PORT, ID_B);
        clickable(reminder(), CopyHome.HM_REMIND_APP).performClick();
        assertOpenedMain(a);
        MainActivity main = openHome();
        TvList.Item chosen = ReflectionHelpers.getStaticField(MainActivity.class, "manualItem");
        assertEquals(ID_A, chosen.tvId);
        VdPages pages = ReflectionHelpers.getField(main, "vdPages");
        assertTrue("还没设置过，先带去设置", pages.open());
        Target next = ReflectionHelpers.getField(pages, "next");
        assertEquals("设置完接着投这台", "10.0.0.8", next.host);
        assertNull("只接一次", HomeShortcut.takeSingle());
    }

    /**
     * 刚冷启动、手机状态还没读完时，提醒里会先给出「改用只投一个 App」；到了首页才知道做不到：要说一声，也不算提醒过，
     * 不然下次点图标不提醒就直接投整个屏幕。
     */
    @Test public void homeSaysWhenSingleTurnsOutImpossible() {
        engine(false);
        CastShortcutActivity a = tapWithReminder();
        clickable(reminder(), CopyHome.HM_REMIND_APP).performClick();
        assertOpenedMain(a);
        engine(true);
        MainActivity main = openHome();
        assertTrue(shows(main.getWindow().getDecorView(), CopyHome.HM_APP_CANT));
        VdPages pages = ReflectionHelpers.getField(main, "vdPages");
        assertFalse(pages.open());
        assertTrue("不算提醒过", ScreenCastReminder.needed(app));
        home.pause();
        CastShortcutActivity again = tap(ref(ID_A)).get();
        assertNotNull("再点图标还会提醒", clickable(reminder(), CopyHome.HM_REMIND_GO));
        assertNull("这次不再给做不到的选择", clickable(reminder(), CopyHome.HM_REMIND_APP));
        assertNull(prompt(again));
    }

    /** 回到首页时已经在投、或正在问录屏：不接着投、不换选中的电视，留下的这台也作废。 */
    @Test public void switchToSingleIsDroppedWhileCastingOrAsking() {
        engine(false);
        TvList.Item a = new TvList.Item(Target.of("示例甲", "10.0.0.8", PORT), ID_A, true, true);
        runningSession();
        HomeShortcut.castSingle(a);
        MainActivity main = openHome();
        VdPages pages = ReflectionHelpers.getField(main, "vdPages");
        assertFalse("正在投", pages.open());
        assertNull(ReflectionHelpers.getStaticField(MainActivity.class, "manualItem"));
        assertNull(HomeShortcut.takeSingle());

        ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
        home.pause();
        ReflectionHelpers.setField(main, "pendingHost", "10.0.0.9");
        HomeShortcut.castSingle(a);
        home.resume();
        ShadowLooper.idleMainLooper(600, TimeUnit.MILLISECONDS);
        assertFalse("正在问录屏", pages.open());
        assertNull(ReflectionHelpers.getStaticField(MainActivity.class, "manualItem"));
        assertNull(HomeShortcut.takeSingle());
        ReflectionHelpers.setField(main, "pendingHost", null);
    }

    @Test public void reminderWithoutWirelessDebuggingDoesNotOfferSingle() {
        engine(true);
        tapWithReminder();
        assertNotNull(clickable(reminder(), CopyHome.HM_REMIND_GO));
        assertNull(clickable(reminder(), CopyHome.HM_REMIND_APP));
    }

    @Test @Config(sdk = 29) public void reminderOnOldPhoneDoesNotOfferSingle() {
        tapWithReminder();
        assertNotNull(clickable(reminder(), CopyHome.HM_REMIND_GO));
        assertNull(clickable(reminder(), CopyHome.HM_REMIND_APP));
    }

    /** 图标没投成之后又投过一次、有了结果卡：只留结果卡，关掉以后旧提示也不回来。 */
    @Test public void resultCardReplacesTheShortcutCard() {
        castedA();
        tap(ref(ID_A));
        MainActivity a = openHome();
        HomeShortcut s = shortcut(a);
        assertTrue(shows(s.card, "没找到"));
        MirrorService.showStartResult(EndReason.Kind.AUTH_CANCELLED, Target.of("示例甲", "10.0.0.8", PORT));
        a.refreshStatus();
        assertTrue(shows(a.getWindow().getDecorView(), Copy.P_END_NONE_EB));
        assertFalse(shows(s.card, "没找到"));
        MirrorService.dismissLastEnd();
        a.refreshStatus();
        assertFalse(shows(s.card, "没找到"));
    }

    /** 结果卡还开着就点「放到桌面」：说明要看得到，结果卡收掉。 */
    @Test public void blockedNoticeReplacesTheResultCard() {
        castedA();
        castWorkedOnce();
        MirrorService.showStartResult(EndReason.Kind.AUTH_CANCELLED, Target.of("示例甲", "10.0.0.8", PORT));
        MainActivity a = openHome();
        View page = a.getWindow().getDecorView();
        assertTrue(shows(page, Copy.P_END_NONE_EB));
        shadowOf(sm).setIsRequestPinShortcutSupported(false);
        clickable(shortcut(a).pinRow, CopyShortcut.SH_PIN_ROW).performClick();
        ShadowLooper.idleMainLooper();
        assertTrue(shows(page, CopyShortcut.SH_BLOCKED_TITLE));
        assertFalse(shows(page, Copy.P_END_NONE_EB));
    }

    // ---------------- DAY4-review-shortcut 检视 ----------------

    /** 别的电视先应答：接着听，等到要找的那台。 */
    @Test public void anotherTvAnsweringFirstDoesNotEndTheSearch() {
        castedA();
        FakeLan.get().answer(tv("示例乙", "10.0.0.9", ID_B), tv("示例甲", "10.0.0.8", ID_A));
        CastShortcutActivity a = tap(ref(ID_A)).get();
        assertNotNull(prompt(a));
        assertNull(HomeShortcut.notice());
    }

    /** 系统询问里只有「整个屏幕」，没有「单个应用」。 */
    @Test public void promptOnlyOffersTheWholeScreen() {
        castedA();
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
        Intent asked = prompt(tap(ref(ID_A)).get()).intent;
        android.media.projection.MediaProjectionManager m =
                app.getSystemService(android.media.projection.MediaProjectionManager.class);
        Intent want = m.createScreenCaptureIntent(
                android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay());
        assertEquals(want.getComponent(), asked.getComponent());
        assertNotNull("要带着限制", asked.getExtras());
        assertEquals(want.getExtras().keySet(), asked.getExtras().keySet());
        for (String k : want.getExtras().keySet()) assertEquals(want.getExtras().get(k), asked.getExtras().get(k));
    }

    /** 上次停在系统询问那一步时再点图标：从头来。 */
    @Test public void tappingAgainStartsOver() {
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK,
                CastShortcuts.intent(app, ref(ID_A)).getFlags());
    }

    @Test public void startingACastClearsTheNotice() {
        castedA();
        tap(ref(ID_A));
        MainActivity a = openHome();
        assertTrue(shows(shortcut(a).card, "没找到"));
        runningSession();
        a.refreshStatus();
        assertNull(HomeShortcut.notice());
        ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
        a.refreshStatus();
        assertFalse("投完也不回来", shows(shortcut(a).card, "没找到"));
    }

    /** 首页选中了另一台、搜到的也是另一台：「没找到甲」还成立。 */
    @Test public void findingAnotherTvKeepsTheNotice() {
        castedA();
        DeviceHistory.remember(app, "示例乙", "10.0.0.9", PORT, ID_B);
        tap(ref(ID_A));
        FakeLan.get().answer(tv("示例乙", "10.0.0.9", ID_B));
        MainActivity a = openHome();
        ReflectionHelpers.setStaticField(MainActivity.class, "manualItem",
                new TvList.Item(Target.of("示例乙", "10.0.0.9", PORT), ID_B, true, true));
        a.refreshStatus();
        assertTrue(shows(shortcut(a).card, "没找到「示例甲-7F3A」"));
    }

    /** 图标认的电视有 tvId，原来的地址上换成了不报 tvId 的电视：不当成同一台。 */
    @Test public void tvWithoutIdOnTheOldAddressIsNotTheSameTv() {
        castedA();
        FakeLan.get().answer(tv("示例丁", "10.0.0.8", null));
        CastShortcutActivity a = tap(ref(ID_A)).get();
        assertNull(prompt(a));
        assertEquals(HomeShortcut.Kind.NOT_FOUND, HomeShortcut.notice().kind);
        assertEquals("示例甲", DeviceHistory.load(app).get(0).name);
    }

    /** 历史里也没有 tvId 的老电视照旧按地址认。 */
    @Test public void tvWithoutIdInHistoryIsStillFoundByAddress() {
        DeviceHistory.remember(app, "示例丁", "10.0.0.7", PORT, null);
        FakeLan.get().answer(tv("示例丁", "10.0.0.7", null));
        assertNotNull(prompt(tap(null).get()));
    }

    /** 后台同步卡在系统接口里时，不许它回来之前 watch() 也能走完。 */
    @org.robolectric.annotation.Implements(ShortcutManager.class)
    public static class StuckShortcuts extends org.robolectric.shadows.ShadowShortcutManager {
        static volatile java.util.concurrent.CountDownLatch entered;
        static volatile java.util.concurrent.CountDownLatch release;

        @org.robolectric.annotation.Implementation
        @Override protected List<ShortcutInfo> getPinnedShortcuts() {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return super.getPinnedShortcuts();
        }
    }

    @Test @Config(shadows = StuckShortcuts.class) public void watchDoesNotWaitForARunningSync() throws Exception {
        StuckShortcuts.entered = new java.util.concurrent.CountDownLatch(1);
        StuckShortcuts.release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService back = java.util.concurrent.Executors.newSingleThreadExecutor();
        java.util.concurrent.ExecutorService caller = java.util.concurrent.Executors.newSingleThreadExecutor();
        CastShortcuts.worker = back;
        try {
            CastShortcuts.sync(app);
            assertTrue(StuckShortcuts.entered.await(5, TimeUnit.SECONDS));
            caller.submit(() -> CastShortcuts.watch(app)).get(5, TimeUnit.SECONDS);
            assertEquals("同步还卡着", 1, StuckShortcuts.release.getCount());
        } finally {
            StuckShortcuts.release.countDown();
            caller.shutdown();
            back.shutdown();
            assertTrue(back.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test public void onlyHistoryChangesSyncIcons() {
        castedA();
        CastShortcuts.watch(app);
        int[] syncs = new int[1];
        CastShortcuts.worker = r -> syncs[0]++;
        DeviceHistory.saveMode(app, Protocol.MODE_QUALITY);
        ShadowLooper.idleMainLooper();
        assertEquals("模式和图标无关", 0, syncs[0]);
        DeviceHistory.remember(app, "示例乙", "10.0.0.9", PORT, ID_B);
        ShadowLooper.idleMainLooper();
        assertTrue(syncs[0] > 0);
    }

    @Test public void noNetworkCardGoesAwayWhenTheNetworkIsBack() {
        castedA();
        DeviceHistory.remember(app, "示例乙", "10.0.0.9", PORT, ID_B);
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        android.net.NetworkInfo before = cm.getActiveNetworkInfo();
        shadowOf(cm).setActiveNetworkInfo(null);
        tap(ref(ID_A));
        MainActivity a = openHome();
        assertTrue(shows(shortcut(a).card, CopyShortcut.SH_NO_NET_TITLE));
        shadowOf(cm).setActiveNetworkInfo(before);
        a.refreshStatus();
        assertFalse(shows(shortcut(a).card, CopyShortcut.SH_NO_NET_TITLE));
        assertEquals("还选着图标指的那台", ID_A,
                ReflectionHelpers.<TvList.Item>getStaticField(MainActivity.class, "manualItem").tvId);
    }

    @Test public void oldNoticeIsDroppedWhenHomeComesBack() {
        castedA();
        tap(ref(ID_A));
        MainActivity a = openHome();
        home.pause().stop();
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(4));
        home.restart().start().resume();
        ShadowLooper.idleMainLooper();
        assertTrue("4 分钟还在", shows(shortcut(a).card, "没找到"));
        home.pause().stop();
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(2));
        home.restart().start().resume();
        ShadowLooper.idleMainLooper();
        assertFalse("超过 5 分钟就不说了", shows(shortcut(a).card, "没找到"));
    }

    /** 找的时候按了主页键：找到、没找到都不再冒出来。 */
    @Test public void leavingWhileSearchingEndsQuietly() {
        castedA();
        for (boolean answers : new boolean[] {true, false}) {
            FakeLan.get().answer().hold();
            ActivityController<CastShortcutActivity> c = tap(ref(ID_A));
            c.pause().stop();
            if (answers) FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
            FakeLan.get().release();
            ShadowLooper.idleMainLooper();
            assertTrue(c.get().isFinishing());
            assertNull(prompt(c.get()));
            assertNull(startedMain(c.get()));
            assertNull(HomeShortcut.notice());
        }
    }

    /** 系统询问盖上来（入口变成 paused）不算走开：同意了照样投。 */
    @Test public void thePromptItselfDoesNotCountAsLeaving() {
        castedA();
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
        ActivityController<CastShortcutActivity> c = tap(ref(ID_A));
        ShadowActivity.IntentForResult ask = prompt(c.get());
        c.pause().stop();
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS);
        assertFalse(c.get().isFinishing());
        shadowOf(c.get()).receiveResult(ask.intent, Activity.RESULT_OK, new Intent("grant"));
        assertEquals("10.0.0.8", shadowOf(app).getNextStartedService().getStringExtra(MirrorService.EXTRA_HOST));
    }

    @Test public void castingFromAnIconClearsTheManualChoice() {
        castedA();
        ReflectionHelpers.setStaticField(MainActivity.class, "manualItem",
                new TvList.Item(Target.of("示例乙", "10.0.0.9", PORT), ID_B, true, false));
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
        CastShortcutActivity a = tap(ref(ID_A)).get();
        shadowOf(a).receiveResult(prompt(a).intent, Activity.RESULT_OK, new Intent("grant"));
        assertNull(ReflectionHelpers.getStaticField(MainActivity.class, "manualItem"));
    }

    @Test public void shortLabelIsTheNameOnlyAndKeepsTheCode() {
        castedA();
        CastShortcuts.watch(app);
        ShortcutInfo s = sm.getDynamicShortcuts().get(0);
        assertEquals("示例甲-7F3A", s.getShortLabel().toString());
        assertEquals("投到 示例甲-7F3A", s.getLongLabel().toString());
        assertEquals("客厅", CastShortcuts.shortLabel("客厅"));
        assertEquals("示例电视机-7F3A", CastShortcuts.shortLabel("示例电视机-7F3A"));
        assertEquals("名字很长…-7F3A", CastShortcuts.shortLabel("名字很长的示例电视-7F3A"));
        assertEquals("自己起的名字不截", "奶奶家里最大的那台电视", CastShortcuts.shortLabel("奶奶家里最大的那台电视"));
    }

    /** 同意以后、会话还没建起来时页面被重建：没有结果可等了，重新走一遍，不留一个看不见的空页面。 */
    @Test public void recreatedAfterTheGrantDoesNotWaitForever() {
        castedA();
        FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
        ActivityController<CastShortcutActivity> c = tap(ref(ID_A));
        shadowOf(c.get()).receiveResult(prompt(c.get()).intent, Activity.RESULT_OK, new Intent("grant"));
        Bundle state = new Bundle();
        c.saveInstanceState(state).pause().stop().destroy();
        runningSession();
        CastShortcutActivity again = Robolectric.buildActivity(CastShortcutActivity.class,
                CastShortcuts.intent(app, ref(ID_A))).setup(state).get();
        ShadowLooper.idleMainLooper();
        assertOpenedMain(again);
    }

    // ---------------- 起过的名字、询问开着时删了 ----------------

    /** 进程刚启动就从图标进来：图标上起过的名字不能被改回电视原名。 */
    @Test public void coldStartFromTheIconKeepsTheGivenName() {
        castedA();
        TvNames.rename(app, Target.of("示例甲", "10.0.0.8", PORT), ID_A, "客厅");
        CastShortcuts.watch(app);
        pinA();
        assertEquals("客厅", sm.getPinnedShortcuts().get(0).getShortLabel().toString());
        TvNames.clear(); // 新进程：名字还没读
        tap(ref(ID_A));
        assertEquals("客厅", sm.getPinnedShortcuts().get(0).getShortLabel().toString());
        assertEquals("投到 客厅", sm.getDynamicShortcuts().get(0).getLongLabel().toString());
    }

    private static void deleteFirst(Application app) {
        DeviceHistory.Entry e = DeviceHistory.load(app).get(0);
        assertNotNull(TvDelete.delete(app, Collections.singletonList(new TvList.Item(e.target(), e.tvId, true, true))));
    }

    /** 系统询问开着时回首页把这台删了，再同意：不投，也不记回历史。中间被回收重建过也一样。 */
    @Test public void tvDeletedWhileAskingIsNotCastNorRememberedAgain() {
        for (boolean recreated : new boolean[] {false, true}) {
            castedA();
            TvDelete.clear();
            HomeShortcut.clear();
            FakeLan.get().answer(tv("示例甲", "10.0.0.8", ID_A));
            ActivityController<CastShortcutActivity> c = tap(ref(ID_A));
            CastShortcutActivity a = c.get();
            if (recreated) {
                Bundle state = new Bundle();
                c.saveInstanceState(state);
                a = Robolectric.buildActivity(CastShortcutActivity.class, CastShortcuts.intent(app, ref(ID_A))).create(state).get();
            }
            deleteFirst(app);
            a.onActivityResult(1, Activity.RESULT_OK, new Intent("grant"));
            ShadowLooper.idleMainLooper();
            assertTrue(DeviceHistory.load(app).isEmpty());
            assertNull(shadowOf(app).getNextStartedService());
            assertEquals(HomeShortcut.Kind.REMOVED, HomeShortcut.notice().kind);
            assertTrue(a.isFinishing());
        }
    }

    /** 只记着地址的老电视，刚才搜的时候换了端口、报了编号：不是删了，照常投。 */
    @Test public void oldTvWithNewPortIsStillCast() {
        DeviceHistory.remember(app, "示例甲", "10.0.0.8", PORT);
        FakeLan.get().answer(new DeviceDiscovery.Found("示例甲", "10.0.0.8", 27190, ID_A));
        CastShortcutActivity a = tap(CastShortcuts.Ref.of(DeviceHistory.load(app).get(0))).get();
        assertEquals("历史已经是新端口", 27190, DeviceHistory.load(app).get(0).port);
        a.onActivityResult(1, Activity.RESULT_OK, new Intent("grant"));
        assertEquals("10.0.0.8", shadowOf(app).getNextStartedService().getStringExtra(MirrorService.EXTRA_HOST));
    }
}
