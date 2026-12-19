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
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.local.mirror.sender.vd.FakeShizukuBinder;
import com.local.mirror.sender.vd.ShizukuClient;
import com.local.mirror.sender.vd.ShizukuStartWatch;
import com.local.mirror.sender.vd.ShizukuTestHooks;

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
        // 这里测的是 Shizuku 那套引导（Android 11 / 内置不可用的手机）；12+ 内置路径见 VdSetupPagesTest
        VdBuiltinUi.override = false;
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
        VdBuiltinUi.override = null;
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

    /** 「投什么」面板是单独的弹出层，在它的内容里找。 */
    private boolean panelShows(String text) {
        View body = (View) field(controller.get(), "vdOptionBody");
        assertNotNull(body);
        return find(body, text);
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
        ShadowLooper.idleMainLooper(ShizukuStartWatch.START_TIMEOUT_MS, TimeUnit.MILLISECONDS);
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
        ShadowLooper.idleMainLooper(ShizukuStartWatch.CONFIRM_MS, TimeUnit.MILLISECONDS);
        assertEquals("REACTIVATE", page());
        now[0] += 2;
        ShadowLooper.idleMainLooper(5, TimeUnit.MILLISECONDS);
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
        ShadowLooper.idleMainLooper(ShizukuStartWatch.CONFIRM_MS, TimeUnit.MILLISECONDS);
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

    /** 复检 R1：服务 1 秒时退出、死亡通知没送到，2.5 秒到点时不能报成功；留在启动那一步给重试。 */
    @Test public void deadServerWithoutDeathCallbackIsNotSuccess() {
        VdUi.markReady(RuntimeEnvironment.getApplication());
        launch();
        call(pages(), "reactivate");
        FakeShizukuBinder b = new FakeShizukuBinder();
        ShizukuTestHooks.deliver(client, b);
        ShizukuTestHooks.bind(client, true);
        ShadowLooper.idleMainLooper();
        now[0] += 1_000;
        b.killSilently();
        now[0] += ShizukuStartWatch.CONFIRM_MS;
        ShadowLooper.idleMainLooper(ShizukuStartWatch.CONFIRM_MS, TimeUnit.MILLISECONDS);
        assertEquals("REACTIVATE", page());
        assertFalse(shows(Copy.VD_SNACK_REACTIVATED));
        assertTrue(shows(Copy.VD_START_STOPPED_BTN));
    }

    /** 复检 R1：带续投目标时同样不能继续去选 App / 开始投屏。 */
    @Test public void deadServerWithoutDeathCallbackDoesNotContinueCast() {
        VdUi.markReady(RuntimeEnvironment.getApplication());
        launch();
        FakeShizukuBinder b = new FakeShizukuBinder();
        ShizukuTestHooks.deliver(client, b);
        ShizukuTestHooks.bind(client, true);
        startCast();
        assertEquals("REACTIVATE", page());
        now[0] += 1_000;
        b.killSilently();
        now[0] += ShizukuStartWatch.CONFIRM_MS;
        ShadowLooper.idleMainLooper(ShizukuStartWatch.CONFIRM_MS, TimeUnit.MILLISECONDS);
        assertEquals("REACTIVATE", page());
        assertNotNull(field(pages(), "next"));
        assertTrue(shows(Copy.VD_START_STOPPED_BTN));
    }

    /**
     * 复检 R1：已经确认过、在等授权时服务悄悄退出（死亡通知没到），之后授权结果到了：
     * 引导页收尾前探活，不能报「已重新激活」。
     */
    @Test public void guideProbesBeforeCommittingSuccess() {
        VdUi.markReady(RuntimeEnvironment.getApplication());
        launch();
        call(pages(), "reactivate");
        FakeShizukuBinder b = new FakeShizukuBinder();
        b.granted = false;
        ShizukuTestHooks.deliver(client, b);
        ShizukuTestHooks.bind(client, false);
        now[0] += ShizukuStartWatch.CONFIRM_MS;
        ShadowLooper.idleMainLooper(ShizukuStartWatch.CONFIRM_MS, TimeUnit.MILLISECONDS);
        assertEquals(ShizukuStartWatch.Phase.STABLE, client.snapshot(now[0]).phase);
        assertEquals("REACTIVATE", page());
        b.killSilently();
        ShizukuTestHooks.bind(client, true);
        ShadowLooper.idleMainLooper();
        assertEquals("REACTIVATE", page());
        assertFalse(shows(Copy.VD_SNACK_REACTIVATED));
    }

    /**
     * 二次复检 R3：服务端 binder 线程忙、到点探活的 ping 迟迟不回时，主线程照常处理返回；
     * 结果回来时页面已经关了，什么都不做（不提示已重新激活）。同一代的到点探活和界面探活合并成一次 ping。
     */
    @Test public void blockedProbeDoesNotBlockMainThread() throws Exception {
        java.util.concurrent.ExecutorService exec = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            ShizukuTestHooks.probeOn(client, exec);
            VdUi.markReady(RuntimeEnvironment.getApplication());
            launch();
            call(pages(), "reactivate");
            FakeShizukuBinder b = new FakeShizukuBinder();
            b.pingGate = new java.util.concurrent.CountDownLatch(1);
            ShizukuTestHooks.deliver(client, b);
            ShizukuTestHooks.bind(client, true);
            now[0] += ShizukuStartWatch.CONFIRM_MS;
            ShadowLooper.idleMainLooper(ShizukuStartWatch.CONFIRM_MS, TimeUnit.MILLISECONDS);
            assertTrue("后台探活已经卡在 ping 上", b.pingStarted.await(5, TimeUnit.SECONDS));
            assertEquals("REACTIVATE", page());
            assertTrue(shows(Copy.VD_START_CONFIRMING));
            // 主线程没被卡住：按返回马上关页
            controller.get().onBackPressed();
            ShadowLooper.idleMainLooper();
            assertEquals("NONE", page());
            b.pingGate.countDown();
            exec.submit(() -> { }).get(5, TimeUnit.SECONDS);
            ShadowLooper.idleMainLooper();
            assertEquals("NONE", page());
            assertFalse(shows(Copy.VD_SNACK_REACTIVATED));
            assertEquals(1, b.pings.get());
        } finally {
            exec.shutdownNow();
        }
    }

    /** 复检 m1：「又停了」10 分钟后过期，页面按时醒来换回普通说明。 */
    @Test public void stoppedAgainExpiresOnScreen() {
        VdUi.markReady(RuntimeEnvironment.getApplication());
        launch();
        call(pages(), "reactivate");
        FakeShizukuBinder b = new FakeShizukuBinder();
        ShizukuTestHooks.deliver(client, b);
        now[0] += 1_000;
        b.kill();
        ShadowLooper.idleMainLooper();
        assertTrue(shows(Copy.VD_START_STOPPED));
        now[0] += ShizukuStartWatch.TRY_TTL_MS;
        ShadowLooper.idleMainLooper(ShizukuStartWatch.TRY_TTL_MS, TimeUnit.MILLISECONDS);
        assertEquals("REACTIVATE", page());
        assertFalse(shows(Copy.VD_START_STOPPED));
    }

    /** 复检 M3：「投什么」面板副文和首页入口用同一份快照，确认中不说「已设置好」。 */
    @Test public void optionsPanelSaysConfirmingWhileChecking() {
        VdUi.markReady(RuntimeEnvironment.getApplication());
        launch();
        ShizukuTestHooks.deliver(client, new FakeShizukuBinder());
        ShizukuTestHooks.bind(client, true);
        ShadowLooper.idleMainLooper();
        controller.get().showVdOptions();
        ShadowLooper.idleMainLooper();
        assertTrue(panelShows(Copy.VD_STATE_CONFIRMING));
        assertFalse(panelShows(Copy.VD_STATE_READY_SHORT));
        now[0] += ShizukuStartWatch.CONFIRM_MS;
        ShadowLooper.idleMainLooper(ShizukuStartWatch.CONFIRM_MS, TimeUnit.MILLISECONDS);
        assertFalse(panelShows(Copy.VD_STATE_CONFIRMING));
        assertTrue(panelShows(Copy.VD_STATE_READY_SHORT));
    }

    /** 打开重新激活 → 配对页，在后台保存后销毁（Activity 重建，进程还在）。 */
    private Bundle pairPageSavedAndDestroyed() {
        VdUi.markReady(RuntimeEnvironment.getApplication());
        launch();
        call(pages(), "reactivate");
        call(pages(), "openPair");
        assertEquals("PAIR", page());
        Bundle saved = new Bundle();
        controller.pause();
        controller.saveInstanceState(saved);
        controller.stop().destroy();
        controller = null;
        return saved;
    }

    private void restore(Bundle saved) {
        controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.setup(saved);
        ShadowLooper.idleMainLooper();
    }

    /** 复检 R2：V34 保存 → 用户在 Shizuku 启动成功 → 重建恢复：回原页并完成激活。 */
    @Test public void pairPageRestoredAfterStableStart() {
        Bundle saved = pairPageSavedAndDestroyed();
        ShizukuTestHooks.deliver(client, new FakeShizukuBinder());
        ShizukuTestHooks.bind(client, true);
        now[0] += ShizukuStartWatch.CONFIRM_MS + 1_000;
        controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.create(saved).start().restoreInstanceState(saved).postCreate(saved).resume();
        assertEquals("NONE", page());
        // 轻提示 3 秒后自己收起；Robolectric 的 visible() 会把主线程时钟推过 3 秒，所以在它之前看
        assertTrue(shows(Copy.VD_SNACK_REACTIVATED));
        controller.visible();
    }

    /** 复检 R2：V34 保存 → 服务一秒后退出 → 重建恢复：回原页显示「又停了」（V33）。 */
    @Test public void pairPageRestoredAfterShortLivedStart() {
        Bundle saved = pairPageSavedAndDestroyed();
        shortLivedStart();
        restore(saved);
        assertEquals("REACTIVATE", page());
        assertTrue(shows(Copy.VD_START_STOPPED));
    }

    /** 复检 R2：V34 保存 → 没启动 → 重建恢复：还在配对页。 */
    @Test public void pairPageRestoredWithoutStart() {
        Bundle saved = pairPageSavedAndDestroyed();
        now[0] += 30_000;
        restore(saved);
        assertEquals("PAIR", page());
    }

    /** 复检 R2：进程被回收后恢复（计数从 0 重来）：新进程里收到的活 binder 算这期间起来过；没收到就留在配对页。 */
    @Test public void pairPageRestoredInNewProcess() {
        Bundle saved = pairPageSavedAndDestroyed();
        saved.putString("vdProcess", "上一个进程");
        ShizukuTestHooks.reset();
        client = ShizukuTestHooks.client(RuntimeEnvironment.getApplication(), () -> now[0]);
        restore(saved);
        assertEquals("PAIR", page());
        Bundle again = new Bundle();
        controller.pause();
        controller.saveInstanceState(again);
        controller.stop().destroy();
        again.putString("vdProcess", "又一个进程");
        ShizukuTestHooks.reset();
        client = ShizukuTestHooks.client(RuntimeEnvironment.getApplication(), () -> now[0]);
        ShizukuTestHooks.deliver(client, new FakeShizukuBinder());
        ShizukuTestHooks.bind(client, true);
        restore(again);
        assertEquals("REACTIVATE", page());
        now[0] += ShizukuStartWatch.CONFIRM_MS;
        ShadowLooper.idleMainLooper(ShizukuStartWatch.CONFIRM_MS, TimeUnit.MILLISECONDS);
        assertEquals("NONE", page());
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
