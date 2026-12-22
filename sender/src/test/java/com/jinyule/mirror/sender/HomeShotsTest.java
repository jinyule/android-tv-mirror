package com.jinyule.mirror.sender;

import static org.junit.Assume.assumeTrue;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.view.View;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.sender.VdBuiltinUi.Helper;
import com.jinyule.mirror.sender.vd.VdRoute.Wd;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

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
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

/**
 * 首页（两种投法、起名、提醒、找不到电视）的渲染图（Robolectric，不是真机截图，只用来自查布局和配色）。只在设了环境变量
 * {@code HOME_SHOTS_DIR} 时运行：{@code HOME_SHOTS_DIR=<目录> ./gradlew :sender:testDebugUnitTest --tests '*HomeShotsTest'}。
 * 加 {@code HOME_SHOTS_ONLY=home,rename} 只拍这几个画面。每个画面出四组：正常宽、窄屏（320 dp）、1.5 倍字、窄屏 + 1.5 倍字，各日间 / 夜间；长页另出一张 {@code -full}。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class HomeShotsTest {
    private static final String ID = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";
    private static final DeviceDiscovery.Found TV = new DeviceDiscovery.Found("示例电视", "10.0.0.11", 27183, ID);
    private static final DeviceDiscovery.Found TV2 = new DeviceDiscovery.Found("示例电视", "10.0.0.12", 27183,
            "b7c10000-0000-4000-8000-000000000002");
    private static final DeviceDiscovery.Found LONG = new DeviceDiscovery.Found("名字特别长的那台示例智能电视 65 英寸",
            "10.0.0.113", 27183, "c8d20000-0000-4000-8000-000000000003");
    private static final VdBuiltinUi.State READY = new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).build();
    private static final VdBuiltinUi.State NO_WD = new VdBuiltinUi.Builder().noWd(true).build();
    private static final VdBuiltinUi.State NEW = new VdBuiltinUi.Builder().build();

    private File out;
    private String suffix;

    @Before public void setUp() throws IOException {
        String dir = System.getenv("HOME_SHOTS_DIR");
        assumeTrue("没设 HOME_SHOTS_DIR，跳过渲染图", dir != null && !dir.isEmpty());
        out = new File(dir);
        if (!out.isDirectory() && !out.mkdirs()) throw new IOException("建不了目录 " + out);
    }

    @After public void tearDown() {
        VdBuiltinUi.override = null;
        ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
    }

    @Test public void normal() throws IOException { shoot("w384dp-h832dp", 1f, ""); }
    @Test public void narrow() throws IOException { shoot("w320dp-h640dp", 1f, "-w320"); }
    @Test public void bigFont() throws IOException { shoot("w384dp-h832dp", 1.5f, "-x1.5"); }
    @Test public void narrowBigFont() throws IOException { shoot("w320dp-h640dp", 1.5f, "-w320-x1.5"); }

    private void shoot(String size, float font, String variant) throws IOException {
        for (String mode : new String[] {"notnight", "night"}) {
            RuntimeEnvironment.setQualifiers("+" + size + "-" + mode);
            RuntimeEnvironment.setFontScale(font);
            suffix = variant + ("night".equals(mode) ? "-night" : "-day");
            all();
        }
    }

    private void all() throws IOException {
        Context app = RuntimeEnvironment.getApplication();
        TvNames.rename(app, Target.of(TV.name, TV.host, TV.port), TV.tvId, "客厅");
        shot("home", 36, READY, a -> { }, TV, TV2, LONG);
        shot("home-setup", 36, NEW, a -> { }, TV2);
        shot("home-android12", 32, READY, a -> { }, TV2);
        shot("home-android10", 29, READY, a -> { }, TV2);
        shot("home-empty", 36, READY, a -> { });
        shot("home-empty-again", 36, READY, a -> { // 上一轮没搜到，正在再搜
            FakeLan.get().hold();
            ReflectionHelpers.callInstanceMethod(a, "discover");
        });
        FakeLan.install(); // 后面的画面照常搜得到
        VdUi.setSingle(app, true);
        shot("home-cannot-single", 36, NO_WD, a -> ((View) ReflectionHelpers.getField(a, "primary")).performClick(), TV2);
        VdUi.setSingle(app, false);
        shotFromShortcut(app);
        shot("rename", 36, READY, a -> open(a, "showRename", LONG), TV, TV2, LONG);
        shot("rename-again", 36, READY, a -> {
            open(a, "showRename", TV);
            ((HomePanels.Rename) ReflectionHelpers.getField(a, "rename")).field.setText("");
            ((HomePanels.Rename) ReflectionHelpers.getField(a, "rename")).field.onEditorAction(6);
        }, TV, TV2, LONG);
        shot("remind", 36, READY, a -> ReflectionHelpers.callInstanceMethod(a, "remind",
                ReflectionHelpers.ClassParameter.from(Target.class, Target.of(TV.name, TV.host, TV.port))), TV);
        shot("remind-android10", 29, READY, a -> ReflectionHelpers.callInstanceMethod(a, "remind",
                ReflectionHelpers.ClassParameter.from(Target.class, Target.of(TV.name, TV.host, TV.port))), TV);
        shot("find", 36, READY, a -> ReflectionHelpers.callInstanceMethod(a, "showFindTv"), TV);
        shot("help", 36, READY, a -> ReflectionHelpers.callInstanceMethod(a, "showHelp"), TV);

        // 正在连：列表展开时每一行还有标签
        MirrorSession.Env env = (MirrorSession.Env) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {MirrorSession.Env.class}, (p, m, args) -> m.getReturnType() == long.class ? 0L
                        : m.getReturnType() == int.class ? 0 : m.getReturnType() == boolean.class ? false : null);
        ReflectionHelpers.setStaticField(MirrorService.class, "session", new MirrorSession(env,
                Target.of(LONG.name, LONG.host, LONG.port), Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080, true, null));
        shot("connecting", 36, READY, a -> {
            ReflectionHelpers.setField(a, "expanded", true);
            ReflectionHelpers.callInstanceMethod(a, "refreshStatus");
        }, TV, TV2, LONG);
        ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
    }

    /** 点了桌面图标：第一次提醒；电视没应答时首页的提示卡，同时有「放到桌面」那一行。 */
    private void shotFromShortcut(Context app) throws IOException {
        android.content.pm.ShortcutManager sm = app.getSystemService(android.content.pm.ShortcutManager.class);
        org.robolectric.Shadows.shadowOf(sm).setIsRequestPinShortcutSupported(true);
        app.getSharedPreferences("shortcut", Context.MODE_PRIVATE).edit().putBoolean("castOnce", true).apply();
        DeviceHistory.remember(app, TV.name, TV.host, TV.port, TV.tvId);
        DeviceHistory.Entry tv = DeviceHistory.load(app).get(0);
        CastShortcuts.Ref ref = CastShortcuts.Ref.of(tv);
        HomeShortcut.post(HomeShortcut.Kind.NOT_FOUND, ref, CastShortcuts.tvName(tv));
        shot("home-card", 36, READY, a -> { }, TV2);
        HomeShortcut.clear();

        String only = System.getenv("HOME_SHOTS_ONLY");
        if (only == null || only.isEmpty() || java.util.Arrays.asList(only.split(",")).contains("shortcut-remind")) {
            FakeLan.get().answer(TV);
            CastShortcutActivity.beforeWholeScreen = CastShortcutActivity::remind;
            ActivityController<CastShortcutActivity> c = Robolectric.buildActivity(CastShortcutActivity.class,
                    CastShortcuts.intent(app, ref)).setup();
            ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
            VdSetupShotsTest.write(VdSetupShotsTest.render(c.get(), 0), new File(out, "shortcut-remind" + suffix + ".png"));
            c.pause().stop().destroy();
            ShadowLooper.idleMainLooper();
        }
        // 后面的画面和原来一样，从没投过的样子开始
        app.getSharedPreferences(DeviceHistory.PREFS, Context.MODE_PRIVATE).edit().clear().apply();
    }

    private static void open(MainActivity a, String method, DeviceDiscovery.Found tv) {
        ReflectionHelpers.callInstanceMethod(a, method, ReflectionHelpers.ClassParameter.from(TvList.Item.class,
                new TvList.Item(Target.of(tv.name, tv.host, tv.port), tv.tvId, false, true)),
                ReflectionHelpers.ClassParameter.from(String.class, null));
    }

    private void shot(String name, int sdk, VdBuiltinUi.State state, Consumer<MainActivity> act,
            DeviceDiscovery.Found... tvs) throws IOException {
        String only = System.getenv("HOME_SHOTS_ONLY");
        if (only != null && !only.isEmpty() && !java.util.Arrays.asList(only.split(",")).contains(name)) return;
        HermeticTestApp.resetDiscoveryState();
        FakeLan.get().answer(tvs);
        VdBuiltinUi.override = sdk >= 31;
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        MainActivity a = controller.get();
        a.getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.create();
        VdPages pages = ReflectionHelpers.getField(a, "vdPages");
        pages.sdkOverride = sdk;
        pages.useEngine(new VdBuiltinUi.Fake(state), new VdBuiltinUi.Sys(true, true, Wd.ON));
        controller.start().resume().visible();
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
        act.accept(a);
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
        VdSetupShotsTest.write(VdSetupShotsTest.render(a, 0), new File(out, name + suffix + ".png"));
        int full = VdSetupShotsTest.contentHeight(a);
        View decor = a.getWindow().getDecorView();
        if (full > decor.getHeight() && !VdSetupShotsTest.dialogShown()) {
            VdSetupShotsTest.write(VdSetupShotsTest.render(a, full), new File(out, name + suffix + "-full.png"));
        }
        controller.pause().stop().destroy();
        for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) d.dismiss();
        ShadowLooper.idleMainLooper();
    }
}
