package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

import com.local.mirror.sender.vd.FakeShizukuBinder;
import com.local.mirror.sender.vd.ShizukuClient;
import com.local.mirror.sender.vd.ShizukuStartWatch;
import com.local.mirror.sender.vd.ShizukuTestHooks;

import java.time.Duration;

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
 * 检视 WP-S-5 的界面级回归（Robolectric，真 MainActivity + 假 Shizuku binder + 可控时钟）：
 * M2 到点唤醒、M3 首页开始投屏也走确认、M5 配对页 → 短命 binder → 回原页展开启动步骤、m5 夹具切换、m6 旧偏好。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class VdGuideFlowTest {
    private final long[] now = {500_000};
    private ShizukuClient client;
    private ActivityController<MainActivity> controller;

    @Before public void setUp() {
        ShizukuTestHooks.reset();
        client = ShizukuTestHooks.client(RuntimeEnvironment.getApplication(), () -> now[0]);
        installShizuku();
        Settings.Global.putInt(RuntimeEnvironment.getApplication().getContentResolver(),
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1);
        // 收到过 binder 说明无线调试是开着的（OriginOS 断网会自己关掉，那时页面先带用户重新打开）
        Settings.Global.putInt(RuntimeEnvironment.getApplication().getContentResolver(), "adb_wifi_enabled", 1);
        VdUi.setSingle(RuntimeEnvironment.getApplication(), true);
    }

    /** 首页点「开始投屏」（单独投）。 */
    private void startCast() {
        pages().start(Target.of("示例电视", "192.0.2.10", 7000));
    }

    @After public void tearDown() {
        if (controller != null) {
            controller.get().finish();
            controller.pause().stop().destroy();
        }
        ShizukuTestHooks.reset();
    }

    private static void installShizuku() {
        var pm = shadowOf(RuntimeEnvironment.getApplication().getPackageManager());
        PackageInfo info = new PackageInfo();
        info.packageName = ShizukuClient.MANAGER_PACKAGE;
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = ShizukuClient.MANAGER_PACKAGE;
        pm.installPackage(info);
        ComponentName main = new ComponentName(ShizukuClient.MANAGER_PACKAGE, "moe.shizuku.manager.MainActivity");
        pm.addActivityIfNotPresent(main);
        IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
        filter.addCategory(Intent.CATEGORY_LAUNCHER);
        pm.addIntentFilterForActivity(main, filter);
    }

    private MainActivity launch(Intent intent) {
        controller = Robolectric.buildActivity(MainActivity.class, intent);
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.setup();
        ShadowLooper.idleMainLooper();
        return controller.get();
    }

    private MainActivity launch() {
        return launch(new Intent());
    }

    private void leave() {
        controller.pause().stop();
    }

    private void back() {
        controller.restart().resume();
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

    private static void call(Object owner, String name) {
        try {
            var m = owner.getClass().getDeclaredMethod(name);
            m.setAccessible(true);
            m.invoke(owner);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private VdPages pages() {
        return (VdPages) field(controller.get(), "vdPages");
    }

    private String page() {
        return field(pages(), "page").toString();
    }

    private boolean shows(String text) {
        return find(controller.get().getWindow().getDecorView(), text);
    }

    private static boolean find(View v, String text) {
        if (v.getVisibility() != View.VISIBLE) return false;
        if (v instanceof TextView && ((TextView) v).getText().toString().contains(text)) return true;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) if (find(g.getChildAt(i), text)) return true;
        }
        return false;
    }

    /** 用户在 Shizuku 里：服务起来了，约 1 秒后又停了（OriginOS 冻结 / 会话清理，B7）。 */
    private void shortLivedStart() {
        FakeShizukuBinder b = new FakeShizukuBinder();
        ShizukuTestHooks.deliver(client, b);
        ShizukuTestHooks.bind(client, false);
        now[0] += 1_000;
        b.kill();
        now[0] += 5_000;
    }

    /** M5：第一次设置 → 配对页 → 用户自己去 Shizuku 点启动，服务很快退出 → 回到第一次设置，第 4 步给重试。 */
    @Test public void firstSetupPairThenShortLivedStartShowsRetry() {
        launch();
        startCast(); // 没就绪过 → 第一次设置
        assertEquals("SETUP", page());
        call(pages(), "openPair");
        assertEquals("PAIR", page());
        leave();
        shortLivedStart();
        back();
        assertEquals("SETUP", page());
        assertTrue(shows(Copy.VD_START_STOPPED));
        assertTrue(shows(Copy.VD_START_STOPPED_BTN));
        // 下一次更新不能把失败说明收起来、退回第 3 步
        now[0] += ShizukuStartWatch.START_TIMEOUT_MS;
        ShadowLooper.idleMainLooper(ShizukuStartWatch.START_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertEquals("SETUP", page());
        assertTrue(shows(Copy.VD_START_STOPPED));
    }

    /** M5：重新激活 → 配对页 → 短命 binder → 回到重新激活页，显示 V33 的「又停了」。 */
    @Test public void reactivatePairThenShortLivedStartShowsV33() {
        VdUi.markReady(RuntimeEnvironment.getApplication());
        launch();
        call(pages(), "reactivate");
        assertEquals("REACTIVATE", page());
        call(pages(), "openPair");
        leave();
        shortLivedStart();
        back();
        assertEquals("REACTIVATE", page());
        assertTrue(shows(Copy.VD_START_STOPPED));
        assertTrue(shows(Copy.VD_START_STOPPED_BTN));
    }

    /** 配对页开着、Shizuku 没起来过：留在配对页。 */
    @Test public void pairPageStaysWithoutBinder() {
        launch();
        startCast();
        call(pages(), "openPair");
        leave();
        now[0] += 30_000;
        back();
        assertEquals("PAIR", page());
    }

    /** M2：确认期满差 1 ms 时醒来，按同一快照再排一次；过了边界就完成（重新激活页关掉并提示）。 */
    @Test public void confirmBoundaryIsNotLost() {
        VdUi.markReady(RuntimeEnvironment.getApplication());
        launch();
        call(pages(), "reactivate");
        assertEquals("REACTIVATE", page());
        ShizukuTestHooks.deliver(client, new FakeShizukuBinder());
        ShizukuTestHooks.bind(client, true);
        ShadowLooper.idleMainLooper();
        assertEquals("REACTIVATE", page());
        assertTrue(shows(Copy.VD_START_CONFIRMING));
        // 主线程到点醒来时，时钟还差 1 ms
        now[0] += ShizukuStartWatch.CONFIRM_MS - 1;
        ShadowLooper.idleMainLooper(ShizukuStartWatch.CONFIRM_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertEquals("REACTIVATE", page());
        now[0] += 2;
        ShadowLooper.idleMainLooper(5, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertEquals("NONE", page());
        assertTrue(shows(Copy.VD_SNACK_REACTIVATED));
    }

    /** M3：已就绪过、单独投、首页点开始投屏时 binder 还在确认：进重新激活页并暂存目标，稳定后自动继续。 */
    @Test public void homeStartWaitsForStableBinder() {
        VdUi.markReady(RuntimeEnvironment.getApplication());
        launch();
        ShizukuTestHooks.deliver(client, new FakeShizukuBinder());
        ShizukuTestHooks.bind(client, true);
        ShadowLooper.idleMainLooper();
        startCast();
        assertEquals("REACTIVATE", page());
        assertNotNull(field(pages(), "next"));
        now[0] += ShizukuStartWatch.CONFIRM_MS;
        ShadowLooper.idleMainLooper(ShizukuStartWatch.CONFIRM_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        // 没选 App → 继续到选 App，目标还在
        assertEquals("APPS", page());
        assertNotNull(field(pages(), "next"));
    }

    /** M3：确认期间 binder 掉了：留在页面上给重试。 */
    @Test public void homeStartOffersRetryWhenBinderDrops() {
        VdUi.markReady(RuntimeEnvironment.getApplication());
        launch();
        FakeShizukuBinder b = new FakeShizukuBinder();
        ShizukuTestHooks.deliver(client, b);
        ShizukuTestHooks.bind(client, true);
        startCast();
        now[0] += 800;
        b.kill();
        ShadowLooper.idleMainLooper();
        assertEquals("REACTIVATE", page());
        assertTrue(shows(Copy.VD_START_STOPPED_BTN));
        assertNotNull(field(pages(), "next"));
    }

    /** m5：V34 → V03 关掉整个覆盖层；V34 里按返回只退回重新激活页；换主题重建后还是 V34。 */
    @Test public void fixtureSwitchClosesWholeOverlay() {
        launch(new Intent().putExtra(TestExtras.EXTRA_VD_STATE, "V34"));
        assertEquals("PAIR", page());
        controller.newIntent(new Intent().putExtra(TestExtras.EXTRA_VD_STATE, "V03"));
        ShadowLooper.idleMainLooper();
        assertEquals("NONE", page());
        controller.newIntent(new Intent().putExtra(TestExtras.EXTRA_VD_STATE, "V34"));
        ShadowLooper.idleMainLooper();
        assertEquals("PAIR", page());
        controller.get().onBackPressed();
        ShadowLooper.idleMainLooper();
        assertEquals("REACTIVATE", page());
        controller.newIntent(new Intent().putExtra(TestExtras.EXTRA_VD_STATE, "V34"));
        controller.recreate();
        ShadowLooper.idleMainLooper();
        assertEquals("PAIR", page());
        controller.newIntent(new Intent().putExtra(TestExtras.EXTRA_VD_STATE, "V03"));
        ShadowLooper.idleMainLooper();
        assertEquals("NONE", page());
    }

    /** m6：旧版写的「去过设置」不算新版「配对好了」：第一次设置停在第 3 步（配对）。 */
    @Test public void oldVisitedPairingIsNotPaired() {
        launch();
        controller.get().getPreferences(0).edit().putBoolean("visited_pairing", true).commit();
        startCast();
        assertEquals("SETUP", page());
        assertEquals(3, VdUi.setupStep(pages().status(), true, false, ShizukuStartWatch.Phase.NONE));
        assertTrue(shows(Copy.VD_STEP3_BTN));
        assertFalse(shows(Copy.VD_START_STOPPED));
    }
}
