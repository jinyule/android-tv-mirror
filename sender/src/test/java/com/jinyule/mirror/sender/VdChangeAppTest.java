package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.jinyule.mirror.sender.VdBuiltinUi.Helper;
import com.jinyule.mirror.sender.vd.FakeShizukuBinder;
import com.jinyule.mirror.sender.vd.ShizukuClient;
import com.jinyule.mirror.sender.vd.ShizukuStartWatch;
import com.jinyule.mirror.sender.vd.ShizukuTestHooks;
import com.jinyule.mirror.sender.vd.VdRoute.Wd;

import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

/**
 * 「只投一个 App」选过一次哔哩哔哩之后，「投什么」里再点它只会选上哔哩哔哩，
 * 不再进选 App 页，换不了别的 App。首页「投什么」里要有「换一个 App」，点了进选 App 页（列表是手机上全部有桌面图标的 App），
 * 选别的就记下新的选择。真 MainActivity、真 PackageManager 查询（不用夹具的 App 列表）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class VdChangeAppTest {
    private static final String BILI = "tv.danmaku.bili";
    private static final String QQLIVE = "com.tencent.qqlive";
    private static final String NOTES = "com.example.notes";

    private final long[] now = {500_000};
    private ShizukuClient client;
    private ActivityController<MainActivity> controller;

    @Before public void setUp() {
        ShizukuTestHooks.reset();
        // 走 Shizuku 那套（就绪的最短路径）；12+ 内置路径的面板用同一个 options()，链接条件见 VdUiTest
        VdBuiltinUi.override = false;
        client = ShizukuTestHooks.client(RuntimeEnvironment.getApplication(), () -> now[0]);
        install(ShizukuClient.MANAGER_PACKAGE, "Shizuku");
        install(BILI, "哔哩哔哩");
        install(QQLIVE, "腾讯视频");
        install(NOTES, "便签");
        Settings.Global.putInt(RuntimeEnvironment.getApplication().getContentResolver(),
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1);
        Settings.Global.putInt(RuntimeEnvironment.getApplication().getContentResolver(), "adb_wifi_enabled", 1);
        VdUi.markReady(RuntimeEnvironment.getApplication());
        // 回前台找电视走 HermeticTestApp 装好的 FakeLan（默认谁都搜不到，每个测试前清掉进程级的搜索结果；test-hermetic）
    }

    @After public void tearDown() {
        VdBuiltinUi.override = null;
        if (controller != null) {
            controller.get().finish();
            controller.pause().stop().destroy();
        }
        ShizukuTestHooks.reset();
    }

    private static void install(String pkg, String label) {
        var pm = shadowOf(RuntimeEnvironment.getApplication().getPackageManager());
        PackageInfo info = new PackageInfo();
        info.packageName = pkg;
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = pkg;
        info.applicationInfo.nonLocalizedLabel = label;
        pm.installPackage(info);
        ComponentName main = new ComponentName(pkg, pkg + ".MainActivity");
        pm.addActivityIfNotPresent(main);
        IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
        filter.addCategory(Intent.CATEGORY_LAUNCHER);
        pm.addIntentFilterForActivity(main, filter);
    }

    /** 启动镜投，Shizuku 就绪并过了确认期（面板状态行是「已设置好」）。 */
    private void launchReady() {
        controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.setup();
        ShadowLooper.idleMainLooper();
        shizukuReady();
    }

    /** Shizuku 启动了，并过了确认期。 */
    private void shizukuReady() {
        ShizukuTestHooks.deliver(client, new FakeShizukuBinder());
        ShizukuTestHooks.bind(client, true);
        ShadowLooper.idleMainLooper();
        now[0] += ShizukuStartWatch.CONFIRM_MS;
        ShadowLooper.idleMainLooper(ShizukuStartWatch.CONFIRM_MS, TimeUnit.MILLISECONDS);
    }

    /** Android 12+ 内置路径，镜投助手已就绪（这台 iQOO 走的就是这条）。 */
    private void launchBuiltinReady() {
        VdBuiltinUi.override = true;
        controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.create();
        ((VdPages) field(controller.get(), "vdPages")).useEngine(
                new VdBuiltinUi.Fake(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).build()),
                new VdBuiltinUi.Sys(true, true, Wd.ON));
        controller.start().resume().visible();
        ShadowLooper.idleMainLooper();
    }

    private static Object field(Object owner, String name) {
        try {
            var f = owner.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(owner);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private String page() {
        return field(field(controller.get(), "vdPages"), "page").toString();
    }

    /** 首页「投什么」那一块（day4：两种投法直接摆在首页，没在投屏时不再弹面板）。 */
    private View home() {
        return (View) field(controller.get(), "vdChoice");
    }

    private View root() {
        return controller.get().getWindow().getDecorView();
    }

    private static TextView find(View v, String text) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (v instanceof TextView && ((TextView) v).getText().toString().equals(text)) return (TextView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView t = find(g.getChildAt(i), text);
                if (t != null) return t;
            }
        }
        return null;
    }

    private static void click(View root, String text) {
        View v = find(root, text);
        assertNotNull("找不到：" + text, v);
        while (v != null && !v.isClickable()) v = v.getParent() instanceof View ? (View) v.getParent() : null;
        assertNotNull("不可点：" + text, v);
        v.performClick();
        ShadowLooper.idleMainLooper();
    }

    /** 选 App 页的列表在后台线程读（WP-V-verify §7.3），等它画出来。 */
    private void waitFor(String text) throws InterruptedException {
        for (int i = 0; i < 200 && find(root(), text) == null; i++) {
            Thread.sleep(10);
            ShadowLooper.idleMainLooper();
        }
        assertNotNull("选 App 页没有：" + text, find(root(), text));
    }

    @Test public void pickedAppCanBeChangedFromHome() throws InterruptedException {
        VdUi.chooseApp(RuntimeEnvironment.getApplication(), new VdUi.App(BILI, "哔哩哔哩"));
        launchReady();
        assertNotNull(find(home(), Copy.f(CopyHome.HM_APP_PICKED, "哔哩哔哩")));

        // 修之前：只有两张选项卡，点单独投 = 继续用哔哩哔哩，没有别的路
        click(home(), Copy.VD_OPT_CHANGE_APP);
        assertEquals("APPS", page());
        waitFor("腾讯视频");
        // 「其他 App」默认收起，展开后能看到不是视频 App 的
        click(root(), Copy.VD_APPS_MORE);
        assertNotNull(find(root(), "便签"));

        click(root(), "腾讯视频");
        assertEquals("NONE", page());
        assertEquals(QQLIVE, VdUi.selectedPackage(RuntimeEnvironment.getApplication()));
        assertTrue(VdUi.single(RuntimeEnvironment.getApplication()));
    }

    /** 选的是整个屏幕、但以前选过 App：也能直接换，选好后改成单独投新 App。 */
    @Test public void changeFromScreenModeSwitchesToSingle() throws InterruptedException {
        VdUi.chooseApp(RuntimeEnvironment.getApplication(), new VdUi.App(BILI, "哔哩哔哩"));
        VdUi.setSingle(RuntimeEnvironment.getApplication(), false);
        launchReady();
        click(home(), Copy.VD_OPT_CHANGE_APP);
        waitFor("腾讯视频");
        click(root(), "腾讯视频");
        assertEquals(QQLIVE, VdUi.selectedPackage(RuntimeEnvironment.getApplication()));
        assertTrue(VdUi.single(RuntimeEnvironment.getApplication()));
    }

    /** 没选过 App：不给链接（点单独投本来就进选 App 页）。 */
    @Test public void noLinkBeforeFirstPick() {
        launchReady();
        assertNotNull(find(home(), Copy.VD_OPT_APP));
        assertTrue(find(home(), Copy.VD_OPT_CHANGE_APP) == null);
    }

    /** 首页的卡大、容易误点，下面就有「换一个 App」：已经选着时再点不动。 */
    @Test public void tappingSelectedCardOnHomeDoesNothing() {
        VdUi.chooseApp(RuntimeEnvironment.getApplication(), new VdUi.App(BILI, "哔哩哔哩"));
        launchReady();
        click(home(), Copy.VD_OPT_APP);
        assertEquals("NONE", page());
        assertTrue(VdUi.single(RuntimeEnvironment.getApplication()));
    }

    /** 协调者 12-19 夜：投屏中的面板里，已经是单独投「X」时再点一次这张选项卡也进选 App 页（两种入口并存）。 */
    @Test public void tappingSelectedOptionInSheetOpensPicker() throws InterruptedException {
        VdUi.chooseApp(RuntimeEnvironment.getApplication(), new VdUi.App(BILI, "哔哩哔哩"));
        launchReady();
        VdPages pages = (VdPages) field(controller.get(), "vdPages");
        click(pages.options(() -> { }, () -> { }), Copy.VD_OPT_APP);
        assertEquals("APPS", page());
        waitFor("腾讯视频");
        click(root(), "腾讯视频");
        assertEquals(QQLIVE, VdUi.selectedPackage(RuntimeEnvironment.getApplication()));
    }

    /** 选的是整个屏幕时点单独投：照旧只是切回单独投「上次选的」，不进选 App 页。 */
    @Test public void tappingUnselectedSingleOptionJustSelectsIt() {
        VdUi.chooseApp(RuntimeEnvironment.getApplication(), new VdUi.App(BILI, "哔哩哔哩"));
        VdUi.setSingle(RuntimeEnvironment.getApplication(), false);
        launchReady();
        click(home(), Copy.VD_OPT_APP);
        assertTrue(VdUi.single(RuntimeEnvironment.getApplication()));
        assertEquals("NONE", page());
        assertEquals(BILI, VdUi.selectedPackage(RuntimeEnvironment.getApplication()));
    }

    /** 第一次投整个屏幕的提醒里点「改用只投一个 App」（以前选过哔哩哔哩，现在选的是整个屏幕）。 */
    private void switchFromReminder() {
        ((View) field(controller.get(), "primary")).performClick();
        ShadowLooper.idleMainLooper();
        click(org.robolectric.shadows.ShadowDialog.getLatestDialog().getWindow().getDecorView(), CopyHome.HM_REMIND_APP);
    }

    private void assertCastingBili() {
        assertEquals("10.0.0.11", field(controller.get(), "pendingHost"));
        assertEquals(BILI, ((VdUi.App) field(controller.get(), "pendingVdApp")).pkg);
        assertTrue(VdUi.single(RuntimeEnvironment.getApplication()));
    }

    private static void screenChosenAndTvFound() {
        VdUi.chooseApp(RuntimeEnvironment.getApplication(), new VdUi.App(BILI, "哔哩哔哩"));
        VdUi.setSingle(RuntimeEnvironment.getApplication(), false);
        FakeLan.get().answer(new DeviceDiscovery.Found("示例电视", "10.0.0.11", 27183,
                "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab"));
    }

    /** 走 Shizuku、已经就绪：直接投那个 App，并记下投法。 */
    @Test public void reminderSwitchesToSingleOverShizuku() {
        screenChosenAndTvFound();
        launchReady();
        switchFromReminder();
        assertCastingBili();
    }

    /** Android 11、Shizuku 停了：先去激活，这时投法不变；激活好了接着投那个 App，才记下。 */
    @Test public void reminderSwitchOnAndroid11WaitsForShizuku() {
        screenChosenAndTvFound();
        controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.create();
        VdPages pages = (VdPages) field(controller.get(), "vdPages");
        pages.sdkOverride = 30;
        controller.start().resume().visible();
        ShadowLooper.idleMainLooper();
        assertEquals(com.jinyule.mirror.sender.vd.VdRoute.Route.SHIZUKU_LEGACY, pages.route());
        switchFromReminder();
        assertEquals("REACTIVATE", page());
        assertTrue(!VdUi.single(RuntimeEnvironment.getApplication()));
        shizukuReady();
        assertCastingBili();
    }

    /** 12+ 内置路径（助手就绪）：链接和再点已选中的选项卡都进选 App 页，选别的记下来。 */
    @Test public void builtinRouteCanChangeApp() throws InterruptedException {
        VdUi.chooseApp(RuntimeEnvironment.getApplication(), new VdUi.App(BILI, "哔哩哔哩"));
        launchBuiltinReady();
        click(home(), Copy.VD_OPT_CHANGE_APP);
        assertEquals("APPS", page());
        waitFor("腾讯视频");
        click(root(), "腾讯视频");
        assertEquals(QQLIVE, VdUi.selectedPackage(RuntimeEnvironment.getApplication()));

        click(home(), Copy.VD_OPT_APP);
        assertEquals("首页已经选着的卡再点不动", "NONE", page());
        click(((VdPages) field(controller.get(), "vdPages")).options(() -> { }, () -> { }), Copy.VD_OPT_APP);
        assertEquals("APPS", page());
        waitFor("哔哩哔哩");
        click(root(), "哔哩哔哩");
        assertEquals(BILI, VdUi.selectedPackage(RuntimeEnvironment.getApplication()));
        assertTrue(VdUi.single(RuntimeEnvironment.getApplication()));
    }
}
