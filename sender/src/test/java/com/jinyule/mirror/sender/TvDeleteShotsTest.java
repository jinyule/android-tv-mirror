package com.jinyule.mirror.sender;

import static org.junit.Assume.assumeTrue;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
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
 * 删除电视（BEHAVIOR-SPEC §61）的渲染图（Robolectric，不是真机截图，只用来自查布局和配色）。只在设了环境变量
 * {@code DELETE_SHOTS_DIR} 时运行：{@code DELETE_SHOTS_DIR=<目录> ./gradlew :sender:testDebugUnitTest --tests '*TvDeleteShotsTest'}。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TvDeleteShotsTest {
    private static final DeviceDiscovery.Found TV = new DeviceDiscovery.Found("示例电视", "10.0.0.11", 27183,
            "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab");
    private static final DeviceDiscovery.Found LONG = new DeviceDiscovery.Found("名字特别长的那台示例智能电视 65 英寸",
            "10.0.100.113", 27183, "c8d20000-0000-4000-8000-000000000003");
    private static final DeviceDiscovery.Found OFF = new DeviceDiscovery.Found("示例电视", "10.0.0.14", 27183,
            "d4e50000-0000-4000-8000-000000000004");
    /** 只是搜到的。 */
    private static final DeviceDiscovery.Found NEW = new DeviceDiscovery.Found("示例电视", "10.0.0.12", 27183,
            "b7c10000-0000-4000-8000-000000000002");

    private File out;
    private String suffix;

    @Before public void setUp() throws IOException {
        String dir = System.getenv("DELETE_SHOTS_DIR");
        assumeTrue("没设 DELETE_SHOTS_DIR，跳过渲染图", dir != null && !dir.isEmpty());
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
            shot("list", a -> { });
            shot("swipe-half", a -> swipe(a, .16f));
            shot("swipe-open", a -> swipe(a, .2f).up());
            shot("swipe-far", a -> swipe(a, .7f));
            shot("undo", a -> a.deleteTvs(java.util.Collections.singletonList(items(a).get(1))));
            shot("pick", a -> pick(a, 2));
            shot("pick-none", a -> manage(a).enter(null));
            shot("pick-ask", a -> {
                pick(a, 3);
                manage(a).button.performClick();
            });
            shot("busy", a -> {
                casting(Target.of(TV.name, TV.host, TV.port));
                ReflectionHelpers.setField(a, "expanded", true);
                a.refreshStatus();
            });
            ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
        }
    }

    private static java.util.List<TvList.Item> items(MainActivity a) {
        return ReflectionHelpers.callInstanceMethod(a, "items");
    }

    private static TvManage manage(MainActivity a) {
        return ReflectionHelpers.getField(a, "manage");
    }

    private static void pick(MainActivity a, int n) {
        manage(a).enter(null);
        for (int i = 0; i < n; i++) manage(a).toggle(items(a).get(i));
    }

    private static TvDeleteUiTest.Finger swipe(MainActivity a, float part) {
        java.util.Map<String, SwipeRow> rows = ReflectionHelpers.getField(manage(a), "rows");
        SwipeRow row = rows.get(TvManage.id(items(a).get(0)));
        TvDeleteUiTest.Finger f = new TvDeleteUiTest.Finger(row, row.getWidth() * .9f, row.getHeight() / 2f);
        f.move(-row.getWidth() * part - 40, 0);
        return f;
    }

    /** 按真手机的办法画：直接 draw 到位图上不会按卡片的圆角裁，划开的行会露出直角。 */
    private static Bitmap onScreen(MainActivity a) {
        View decor = a.getWindow().getDecorView();
        Bitmap b = Bitmap.createBitmap(decor.getWidth(), decor.getHeight(), Bitmap.Config.ARGB_8888);
        String key = "robolectric.pixelCopyRenderMode";
        String old = System.getProperty(key);
        System.setProperty(key, "hardware");
        try {
            android.view.PixelCopy.request(a.getWindow(), b, r -> { }, new android.os.Handler(android.os.Looper.getMainLooper()));
        } finally {
            if (old == null) System.clearProperty(key);
            else System.setProperty(key, old);
        }
        return b;
    }

    static void casting(Target tv) {
        MirrorSession.Env env = (MirrorSession.Env) java.lang.reflect.Proxy.newProxyInstance(
                TvDeleteShotsTest.class.getClassLoader(), new Class<?>[] {MirrorSession.Env.class},
                (p, m, args) -> m.getReturnType() == long.class ? 0L : m.getReturnType() == int.class ? 0
                        : m.getReturnType() == boolean.class ? false : null);
        ReflectionHelpers.setStaticField(MirrorService.class, "session", new MirrorSession(env,
                tv, Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080, true, null));
    }

    private void shot(String name, Consumer<MainActivity> act) throws IOException {
        String only = System.getenv("DELETE_SHOTS_ONLY");
        if (only != null && !only.isEmpty() && !java.util.Arrays.asList(only.split(",")).contains(name)) return;
        HermeticTestApp.resetDiscoveryState();
        TvDelete.clear();
        Context app = RuntimeEnvironment.getApplication();
        app.getSharedPreferences(DeviceHistory.PREFS, Context.MODE_PRIVATE).edit().clear().commit();
        for (DeviceDiscovery.Found f : new DeviceDiscovery.Found[] {OFF, LONG, TV}) {
            DeviceHistory.remember(app, f.name, f.host, f.port, f.tvId);
        }
        TvNames.rename(app, Target.of(TV.name, TV.host, TV.port), TV.tvId, "客厅");
        FakeLan.get().answer(TV, LONG, NEW);
        VdBuiltinUi.override = true;
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        MainActivity a = controller.get();
        a.getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.create();
        VdPages pages = ReflectionHelpers.getField(a, "vdPages");
        pages.sdkOverride = 36;
        pages.useEngine(new VdBuiltinUi.Fake(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).build()),
                new VdBuiltinUi.Sys(true, true, Wd.ON));
        controller.start().resume().visible();
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
        // 列表在首屏外面一点：滚到看得见
        android.widget.ScrollView scroll = ReflectionHelpers.getField(a, "scroll");
        View list = ReflectionHelpers.getField(a, "tvSection");
        VdSetupShotsTest.render(a, 0);
        scroll.scrollTo(0, list.getTop());
        act.accept(a);
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
        VdSetupShotsTest.render(a, 0);
        if (!name.startsWith("swipe")) scroll.scrollTo(0, list.getTop()); // 滚动会收回划开的行
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
        Bitmap shot = name.startsWith("swipe") ? onScreen(a) : VdSetupShotsTest.render(a, 0);
        VdSetupShotsTest.write(shot, new File(out, name + suffix + ".png"));
        controller.pause().stop().destroy();
        for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) d.dismiss();
        ShadowLooper.idleMainLooper();
    }
}
