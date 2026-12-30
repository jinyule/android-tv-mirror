package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.ScrollView;
import android.widget.TextView;

import com.jinyule.mirror.sender.adb.AdbSeamAccess;
import com.jinyule.mirror.sender.adb.AndroidAdb;
import com.jinyule.mirror.sender.vd.VdHelperConnector;
import com.jinyule.mirror.sender.vd.VdUnpairStopTest;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.Result;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.UnpairIssue;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinEngine;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;
import com.jinyule.mirror.sender.vd.builtin.VdLocalUnpairTest;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

/**
 * 镜投助手设置页、同意面板、隐私说明、V59 结果卡的界面级测试（Robolectric，真 MainActivity + debug 夹具 + 假引擎；
 * IMPL-SPEC §12.10.8–§12.10.11；WP-P1-UI-B）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class VdHelperPagesTest {
    private ActivityController<MainActivity> controller;

    @After public void tearDown() {
        if (controller != null) {
            controller.get().finish();
            controller.pause().stop().destroy();
        }
    }

    private MainActivity launch(String state, String reason) {
        Intent intent = new Intent();
        if (state != null) intent.putExtra("vd_state", state);
        if (reason != null) intent.putExtra("vd_reason", reason);
        controller = Robolectric.buildActivity(MainActivity.class, intent);
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.setup();
        ShadowLooper.idleMainLooper();
        return controller.get();
    }

    private VdHelperPages helper() {
        return controller.get().vdHelper();
    }

    private void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    private View activityRoot() {
        return controller.get().getWindow().getDecorView();
    }

    private static TextView find(View v, String text) {
        return find(v, text, false);
    }

    /** @param exact 整段文字相等（按钮、标题），否则包含即可 */
    private static TextView find(View v, String text, boolean exact) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (v instanceof TextView) {
            String t = ((TextView) v).getText().toString();
            if (exact ? t.equals(text) : t.contains(text)) return (TextView) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView t = find(g.getChildAt(i), text, exact);
                if (t != null) return t;
            }
        }
        return null;
    }

    private boolean shows(String text) {
        return find(activityRoot(), text) != null;
    }

    private static List<Dialog> dialogs() {
        List<Dialog> out = new ArrayList<>();
        for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) out.add(d);
        return out;
    }

    private static Dialog dialogWith(String text) {
        for (Dialog d : dialogs()) if (find(d.getWindow().getDecorView(), text) != null) return d;
        return null;
    }

    /** 点文字所在的可点区域（向上找第一个可点的祖先）。 */
    private static void click(View root, String text) {
        View v = find(root, text, true);
        if (v == null) v = find(root, text);
        assertNotNull("找不到：" + text, v);
        while (v != null && !v.isClickable()) v = v.getParent() instanceof View ? (View) v.getParent() : null;
        assertNotNull("不可点：" + text, v);
        v.performClick();
        ShadowLooper.idleMainLooper();
    }

    /** 按钮文字所在的那一层（按钮本身是 TextView 或包着它的 LinearLayout）。 */
    private static View button(View root, String text) {
        TextView t = find(root, text, true);
        assertNotNull("找不到：" + text, t);
        return t.isClickable() ? t : (View) t.getParent();
    }

    private static VdPages pages(MainActivity a) {
        try {
            java.lang.reflect.Field f = MainActivity.class.getDeclaredField("vdPages");
            f.setAccessible(true);
            return (VdPages) f.get(a);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private VdBuiltinSnapshot snapshot() {
        return helper().actions().snapshot();
    }

    // ---------------- V55 ----------------

    @Test public void manageRunningShowsAllRows() {
        launch("V55", null);
        assertTrue(helper().open());
        assertTrue(shows(CopyVdHelper.VD_HM_TITLE));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_RUNNING));
        assertTrue(shows(CopyVdHelper.VD_HM_AUTO_TITLE));
        assertTrue(shows(CopyVdHelper.VD_HM_EXPIRE_SUB_OFF));
        assertTrue(shows(CopyVdHelper.VD_HM_STOP));
        assertTrue(shows(CopyVdHelper.VD_HM_SHIZUKU));
        assertTrue(shows(CopyVdHelper.VD_HX_LINK));
        assertTrue(shows(CopyVdHelper.VD_HM_UNPAIR_SUB));
    }

    @Test public void manageUnpairedHidesStopUnpairAndExpiry() {
        launch("V55", "unpaired");
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_UNPAIRED));
        assertTrue(shows(CopyVdHelper.VD_HM_SETUP_BTN));
        assertFalse(shows(CopyVdHelper.VD_HM_STOP_SUB));
        assertFalse(shows(CopyVdHelper.VD_HM_UNPAIR_SUB));
        assertFalse(shows(CopyVdHelper.VD_HM_EXPIRE_TITLE));
        // 「已经在用 Shizuku」没装也显示
        assertTrue(shows(CopyVdHelper.VD_HM_SHIZUKU));
    }

    @Test public void refusedAutoIsLockedWithHint() {
        launch("V55", "refused");
        assertTrue(shows(CopyVdHelper.VD_HM_AUTO_REFUSED));
        assertTrue(shows(CopyVdHelper.VD_HM_AUTO_HINT_XIAOMI));
        View row = (View) find(activityRoot(), CopyVdHelper.VD_HM_AUTO_REFUSED).getParent().getParent();
        assertFalse("不可拨", row.isClickable());
    }

    @Test public void stoppedPrepareNow() {
        launch("V55", "stopped");
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOPPED));
        click(activityRoot(), CopyVdHelper.VD_HM_START);
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_PREPARING));
        idle(2000);
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_RUNNING));
    }

    /** 检视 m5：这一轮没准备好时状态卡说原因（无线调试关着 → 沿用首页的说法），按钮仍是「现在准备」。 */
    @Test public void failedCardSaysWhy() {
        launch("V55", "failed");
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_FAILED));
        assertTrue(shows(CopyVdSetup.VD_HR_ROW_WIRELESS));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOPPED_SUB));
        click(activityRoot(), CopyVdHelper.VD_HM_START);
        idle(2000);
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_RUNNING));
    }

    /** 检视 m4：拨关时助手没准备好、权限还在 → 开关仍显示开，副文说还没关掉；再拨一次，收回了才显示关。 */
    @Test public void autoShowsActualGrant() {
        launch("V55", "revoke-pending");
        assertTrue(shows(CopyVdHelper.VD_HM_AUTO_PENDING_OFF));
        View toggleRow = (View) find(activityRoot(), CopyVdHelper.VD_HM_AUTO_PENDING_OFF).getParent().getParent();
        assertTrue("按实际授权显示为开", toggleRow.isClickable());
        assertTrue(VdHelperUi.auto(snapshot(), VdHelperUi.Brand.OTHER).on);
        click(activityRoot(), CopyVdHelper.VD_HM_AUTO_TITLE);
        idle(500);
        assertFalse(snapshot().autoPrepare);
        assertEquals(VdBuiltinSnapshot.Grant.NOT_GRANTED, snapshot().secureSettings);
        assertFalse(VdHelperUi.auto(snapshot(), VdHelperUi.Brand.OTHER).on);
        assertTrue(shows(CopyVdHelper.VD_HM_AUTO_SUB));
        assertFalse(shows(CopyVdHelper.VD_HC_FAIL));
    }

    /** 检视 m4：想开但助手准备不成 → 开关开着、副文「还没生效」，不报「没改成」。 */
    @Test public void autoOnPendingWhenHelperCannotStart() {
        launch("V55", "unpaired");
        click(activityRoot(), CopyVdHelper.VD_HM_AUTO_TITLE);
        idle(500);
        assertFalse(snapshot().autoPrepare);
        assertFalse("没授权时拨关：显示的已经是关，不报失败", shows(CopyVdHelper.VD_HC_FAIL));
        click(activityRoot(), CopyVdHelper.VD_HM_AUTO_TITLE);
        idle(500);
        assertTrue(snapshot().autoPrepare);
        assertTrue(shows(CopyVdHelper.VD_HM_AUTO_SUB) || shows(CopyVdHelper.VD_HM_AUTO_PENDING_ON));
        assertFalse(shows(CopyVdHelper.VD_HC_FAIL));
    }

    /** 走查 A9（第 25 轮）：拨关后结果回来前（要先启动镜投助手），副文说正在关，不说「再点一次试试」。 */
    @Test public void autoBusySaysWorkingNotTryAgain() {
        launch("V55", null);
        click(activityRoot(), CopyVdHelper.VD_HM_AUTO_TITLE);
        // 假引擎同正式引擎：先记下「关」，权限 300ms 后才收回——这段里权限还在
        assertFalse(snapshot().autoPrepare);
        assertEquals(VdBuiltinSnapshot.Grant.GRANTED, snapshot().secureSettings);
        assertFalse(shows(CopyVdHelper.VD_HM_AUTO_PENDING_OFF));
        assertTrue(shows(CopyVdHelper.VD_HM_AUTO_WORKING_OFF));
        idle(500);
        assertTrue(shows(CopyVdHelper.VD_HM_AUTO_SUB));
        assertFalse(shows(CopyVdHelper.VD_HM_AUTO_WORKING_OFF));
    }

    @Test public void autoToggleOffAndOn() {
        launch("V55", null);
        assertTrue(snapshot().autoPrepare);
        click(activityRoot(), CopyVdHelper.VD_HM_AUTO_TITLE);
        idle(500);
        assertFalse("拨关不需要确认", snapshot().autoPrepare);
        assertTrue(dialogs().isEmpty());
        click(activityRoot(), CopyVdHelper.VD_HM_AUTO_TITLE);
        idle(500);
        assertTrue(snapshot().autoPrepare);
    }

    // ---------------- V54 ----------------

    @Test public void consentNeedsCheckThenTurnsOn() {
        launch("V55", null);
        click(activityRoot(), CopyVdHelper.VD_HM_EXPIRE_TITLE);
        Dialog d = dialogWith(CopyVdHelper.VD_HC_CHECK);
        assertNotNull("拨开 = 打开面板", d);
        assertEquals("面板里确认才算数", VdBuiltinSnapshot.NoExpiry.OFF, snapshot().noExpiry);
        View root = d.getWindow().getDecorView();
        View ok = button(root, CopyVdHelper.VD_HC_OK);
        assertFalse("没勾时不可点", ok.isEnabled());
        assertEquals(.4f, ok.getAlpha(), .01f);
        click(root, CopyVdHelper.VD_HC_CHECK);
        ok = button(root, CopyVdHelper.VD_HC_OK);
        assertTrue(ok.isEnabled());
        ok.performClick();
        ShadowLooper.idleMainLooper();
        assertNotNull("转圈", find(root, CopyVdHelper.VD_HC_WORKING));
        idle(600);
        assertEquals(VdBuiltinSnapshot.NoExpiry.ON_BY_MIRROR, snapshot().noExpiry);
        assertTrue("同意后才改", ((VdHelperFake) helper().actions()).log.contains("expiry0"));
        assertTrue(shows(CopyVdHelper.VD_HC_SNACK_ON));
        idle(500);
        assertNull(dialogWith(CopyVdHelper.VD_HC_CHECK));
        assertTrue(shows(CopyVdHelper.VD_HM_EXPIRE_SUB_ON));
    }

    @Test public void consentCancelChangesNothing() {
        launch("V55", null);
        click(activityRoot(), CopyVdHelper.VD_HM_EXPIRE_TITLE);
        Dialog d = dialogWith(CopyVdHelper.VD_HC_CHECK);
        click(d.getWindow().getDecorView(), CopyVdHelper.VD_HC_CHECK);
        click(d.getWindow().getDecorView(), CopyVdHelper.VD_HC_CANCEL);
        idle(500);
        assertNull(dialogWith(CopyVdHelper.VD_HC_CHECK));
        assertEquals(VdBuiltinSnapshot.NoExpiry.OFF, snapshot().noExpiry);
        assertFalse("V61：没同意就不改授权超时", ((VdHelperFake) helper().actions()).log.contains("expiry0"));
        assertTrue(shows(CopyVdHelper.VD_HM_EXPIRE_SUB_OFF));
    }

    /** 检视 m2：V10 用的结果回调——等「打开」有了结果才回调，面板被提前关掉也一样。 */
    @Test public void consentResultWaitsForEngine() {
        launch("V55", null);
        helper().closeAll();
        List<Boolean> got = new ArrayList<>();
        helper().openConsent((Boolean ok) -> got.add(ok));
        idle(400); // 面板入场动画走完
        Dialog d = dialogWith(CopyVdHelper.VD_HC_CHECK);
        click(d.getWindow().getDecorView(), CopyVdHelper.VD_HC_CHECK);
        button(d.getWindow().getDecorView(), CopyVdHelper.VD_HC_OK).performClick();
        ShadowLooper.idleMainLooper();
        // 引擎还没回结果时用户按返回关掉面板
        d.dismiss();
        idle(100);
        assertTrue("结果没到不回调", got.isEmpty());
        idle(600);
        assertEquals(List.of(true), got);
        assertEquals(VdBuiltinSnapshot.NoExpiry.ON_BY_MIRROR, snapshot().noExpiry);
    }

    @Test public void consentResultFalseOnCancel() {
        launch("V55", null);
        helper().closeAll();
        List<Boolean> got = new ArrayList<>();
        helper().openConsent((Boolean ok) -> got.add(ok));
        idle(400); // 面板入场动画走完
        click(dialogWith(CopyVdHelper.VD_HC_CHECK).getWindow().getDecorView(), CopyVdHelper.VD_HC_CANCEL);
        idle(500);
        assertEquals(List.of(false), got);
    }

    private View expiryCard() {
        return (View) find(activityRoot(), CopyVdSetup.VD_HC_CARD_TITLE, true).getParent().getParent();
    }

    private VdHelperFake setupDone() {
        VdUi.setSingle(org.robolectric.RuntimeEnvironment.getApplication(), true);
        controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        MainActivity a = controller.get();
        a.getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.create();
        VdBuiltinUi.Fake engine = new VdBuiltinUi.Fake(new VdBuiltinUi.Builder().build());
        pages(a).useEngine(engine, new VdBuiltinUi.Sys(true, true, com.jinyule.mirror.sender.vd.VdRoute.Wd.ON));
        controller.start().resume().visible();
        idle(150);
        helper().test(VdHelperFixture.of(ApplicationInfo.FLAG_DEBUGGABLE, "V55", null));
        helper().back();
        VdHelperFake fake = (VdHelperFake) helper().actions();
        pages(a).openBuiltinSetup(false);
        fake.addListener(s -> engine.set(VdBuiltinUi.from(s, null)));
        idle(300);
        return fake;
    }

    private void openFromSetup() {
        click(activityRoot(), CopyVdSetup.VD_HC_CARD_TITLE);
        View root = dialogWith(CopyVdHelper.VD_HC_CHECK).getWindow().getDecorView();
        click(root, CopyVdHelper.VD_HC_CHECK);
        click(root, CopyVdHelper.VD_HC_OK);
        idle(800);
    }

    @Test @Config(qualifiers = "w384dp-h832dp-xxhdpi")
    public void setupReflectsExplicitOffAndOffersConsentAgain() throws Exception {
        VdBuiltinUi.override = true;
        try {
            VdHelperFake fake = setupDone();
            openFromSetup();
            assertTrue(expiryCard().createAccessibilityNodeInfo().isChecked());
            assertFalse(expiryCard().isClickable());
            click(activityRoot(), CopyVdHelper.VD_HM_ENTRY);
            idle(300);
            click(activityRoot(), CopyVdHelper.VD_HM_EXPIRE_TITLE);
            idle(800);
            assertEquals(VdBuiltinSnapshot.NoExpiry.OFF, snapshot().noExpiry);
            helper().back();
            idle(500);
            var node = expiryCard().createAccessibilityNodeInfo();
            assertFalse(node.isChecked());
            assertTrue(node.isClickable() && node.isEnabled());
            assertEquals("已关闭", node.getStateDescription());
            assertTrue(shows(CopyVdSetup.VD_HC_CARD_BODY));
            assertFalse(shows(CopyVdHelper.VD_HM_EXPIRE_SUB_ON));
            saveSetupShot("after-off");
            click(activityRoot(), CopyVdSetup.VD_HC_CARD_TITLE);
            View root = dialogWith(CopyVdHelper.VD_HC_CHECK).getWindow().getDecorView();
            assertFalse(button(root, CopyVdHelper.VD_HC_OK).isEnabled());
            assertEquals(1, java.util.Collections.frequency(fake.log, "expiry0"));
        } finally {
            VdBuiltinUi.override = null;
        }
    }

    @Test @Config(qualifiers = "w384dp-h832dp-night-xxhdpi")
    public void setupLabelsUnverifiedStaleAndUnknownWithoutKeepingTheOldResult() throws Exception {
        VdBuiltinUi.override = true;
        try {
            VdHelperFake fake = setupDone();
            fake.expiryResult = VdBuiltinActions.Result.UNVERIFIED;
            openFromSetup();
            var node = expiryCard().createAccessibilityNodeInfo();
            assertTrue(node.isChecked());
            assertFalse(node.isClickable());
            assertTrue(node.getContentDescription().toString().contains("无法确认"));
            assertEquals("已开启，来源未确认", node.getStateDescription());
            fake.set(snapshot().toBuilder().noExpiryReadFailed(true).build());
            idle(400);
            node = expiryCard().createAccessibilityNodeInfo();
            assertEquals("上次为开启", node.getStateDescription());
            assertTrue(node.getContentDescription().toString().contains("读取失败"));
            saveSetupShot("unverified-stale");
            fake.set(snapshot().toBuilder().noExpiry(VdBuiltinSnapshot.NoExpiry.UNKNOWN, 0).build());
            idle(400);
            assertEquals("状态未知", expiryCard().createAccessibilityNodeInfo().getStateDescription());
            fake.set(snapshot().toBuilder().noExpiry(VdBuiltinSnapshot.NoExpiry.OFF, 2).noExpiryReadFailed(false).build());
            idle(400);
            assertTrue(expiryCard().isClickable());
            assertFalse(shows(CopyVdHelper.VD_HM_EXPIRE_STALE));
            assertFalse(expiryCard().createAccessibilityNodeInfo().isChecked());
        } finally {
            VdBuiltinUi.override = null;
        }
    }

    private void saveSetupShot(String suffix) throws java.io.IOException {
        String dir = System.getenv("VD_SHOTS_DIR");
        if (dir == null || dir.isEmpty()) return;
        java.io.File out = new java.io.File(dir);
        if (!out.isDirectory()) assertTrue(out.mkdirs());
        VdSetupShotsTest.write(VdSetupShotsTest.render(controller.get(), 0),
                new java.io.File(out, "vd-setup-" + suffix + ".png"));
    }

    @Test public void unverifiedOffExplainsDefaultBeforeClickAndInSwitchNode() {
        launch("V55", "unverified");
        TextView label = find(activityRoot(), CopyVdHelper.VD_HM_EXPIRE_SUB_UNVERIFIED);
        assertNotNull(label);
        View row = (View) label.getParent().getParent();
        android.view.accessibility.AccessibilityNodeInfo node = row.createAccessibilityNodeInfo();
        assertEquals(android.widget.Switch.class.getName(), node.getClassName());
        assertTrue(node.isCheckable() && node.isChecked() && node.isEnabled() && node.isClickable());
        assertTrue(node.getContentDescription().toString().contains("无法确认"));
        assertTrue(node.getContentDescription().toString().contains("恢复系统默认"));
        ((VdHelperFake) helper().actions()).expiryResult = VdBuiltinActions.Result.DEFAULTED;
        click(activityRoot(), CopyVdHelper.VD_HM_EXPIRE_TITLE);
        assertTrue(dialogs().isEmpty());
        idle(500);
        assertTrue(shows(CopyVdHelper.VD_HC_DEFAULTED));
        assertFalse(shows(CopyVdHelper.VD_HC_SNACK_OFF));
        assertFalse(snapshot().noExpiryOn());
    }

    @Test public void markerExceptionKeepsKnownFileOrAliasFailuresInV57() throws Exception {
        launch("V55", "on");
        for (String scenario : List.of("marker", "file", "alias", "combo")) {
            if (!scenario.equals("marker")) helper().test(VdHelperFixture.of(ApplicationInfo.FLAG_DEBUGGABLE, "V55", "on"));
            boolean combo = scenario.equals("combo");
            boolean unknown = scenario.equals("marker");
            VdHelperFake fake = (VdHelperFake) helper().actions();
            fake.unpairIssues.addAll(VdLocalUnpairTest.throwingMarker(combo || scenario.equals("file"),
                    scenario.equals("alias"), combo));
            click(activityRoot(), CopyVdHelper.VD_HM_UNPAIR_SUB);
            click(dialogWith(CopyVdHelper.VD_HM_UNPAIR_TITLE).getWindow().getDecorView(), CopyVdHelper.VD_HM_UNPAIR_OK);
            idle(600);
            View root = activityRoot();
            if (combo) {
                Dialog sheet = dialogWith(Copy.f(CopyVdHelper.VD_HM_UNPAIR_RESULT, 4));
                assertNotNull(sheet);
                root = sheet.getWindow().getDecorView();
                assertNotNull(find(root, CopyVdHelper.VD_HM_UNPAIR_STOP));
                assertNotNull(find(root, CopyVdHelper.VD_HM_UNPAIR_EXPIRY));
                assertNotNull(find(root, CopyVdHelper.VD_HM_UNPAIR_STORAGE));
            } else {
                assertTrue(dialogs().isEmpty());
            }
            String failed = CopyVdHelper.VD_HM_UNPAIR_LOCAL_FAILED;
            String unsure = CopyVdHelper.VD_HM_UNPAIR_LOCAL_UNKNOWN;
            TextView label = find(root, (unknown ? unsure : failed) + CopyVdHelper.VD_HM_UNPAIR_LOCAL_CHECK, true);
            assertNotNull(scenario, label);
            checkText(label);
            assertNull(find(root, unknown ? failed : unsure));
            assertNull(find(root, CopyVdHelper.VD_HM_UNPAIR_CLEARED));
            assertNull(find(root, CopyVdHelper.VD_HM_UNPAIR_SNACK));
            saveUnpairShot("marker-" + scenario);
            if (combo) click(root, Copy.P_CLOSE);
            idle(600);
            assertEquals(1, java.util.Collections.frequency(fake.log, "unpair"));
        }
    }

    @Test public void unpairAnnouncesLocalFailureAlongsideUnconfirmedExpiry() {
        launch("V55", "unverified");
        ((VdHelperFake) helper().actions()).unpairIssues.add(VdBuiltinActions.UnpairIssue.LOCAL_FAILED);
        click(activityRoot(), CopyVdHelper.VD_HM_UNPAIR_SUB);
        click(dialogWith(CopyVdHelper.VD_HM_UNPAIR_TITLE).getWindow().getDecorView(), CopyVdHelper.VD_HM_UNPAIR_OK);
        idle(600);
        TextView label = find(activityRoot(), CopyVdHelper.VD_HM_UNPAIR_LOCAL_FAILED);
        assertNotNull(label);
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, ((View) label.getParent()).getAccessibilityLiveRegion());
        assertTrue(label.getText().toString().contains("已配对的设备"));
        assertTrue(label.getText().toString().contains(CopyVdHelper.VD_HM_UNPAIR_EXPIRY));
        assertFalse(shows(CopyVdHelper.VD_HM_UNPAIR_SNACK));
        assertFalse(shows(CopyVdHelper.VD_HM_UNPAIR_CLEARED));
    }

    @Test public void unverifiedUnpairAnnouncesOnlyTheOutstandingItem() {
        launch("V55", "unverified");
        click(activityRoot(), CopyVdHelper.VD_HM_UNPAIR_SUB);
        click(dialogWith(CopyVdHelper.VD_HM_UNPAIR_TITLE).getWindow().getDecorView(), CopyVdHelper.VD_HM_UNPAIR_OK);
        idle(600);
        assertEquals(VdBuiltinSnapshot.Pairing.UNPAIRED, snapshot().pairing);
        TextView label = find(activityRoot(), CopyVdHelper.VD_HM_UNPAIR_EXPIRY);
        assertNotNull(label);
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, ((View) label.getParent()).getAccessibilityLiveRegion());
        assertTrue(label.getText().toString().contains("开发者选项"));
        assertFalse(label.getText().toString().contains("没准备好"));
        assertFalse(label.getText().toString().contains("省电"));
        assertFalse(shows(CopyVdHelper.VD_HM_UNPAIR_SNACK));
    }

    @Test public void failedReadbackDoesNotClaimSuccessOrSystemSource() {
        launch("V55", null);
        ((VdHelperFake) helper().actions()).expiryResult = VdBuiltinActions.Result.UNVERIFIED;
        click(activityRoot(), CopyVdHelper.VD_HM_EXPIRE_TITLE);
        View root = dialogWith(CopyVdHelper.VD_HC_CHECK).getWindow().getDecorView();
        click(root, CopyVdHelper.VD_HC_CHECK);
        click(root, CopyVdHelper.VD_HC_OK);
        idle(800);
        assertTrue(shows(CopyVdHelper.VD_HM_EXPIRE_SUB_UNVERIFIED));
        assertTrue(shows(CopyVdHelper.VD_HC_UNVERIFIED));
        assertFalse(shows(CopyVdHelper.VD_HM_EXPIRE_SUB_SYSTEM));
        assertFalse(shows(CopyVdHelper.VD_HC_SNACK_ON));
        assertFalse(shows(CopyVdHelper.VD_HC_FAIL));
    }

    @Test public void staleReadingIsAnnouncedAndConsentDoesNotOfferAnotherWrite() {
        launch("V55", "unverified");
        ((VdHelperFake) helper().actions()).set(snapshot().toBuilder().noExpiryReadFailed(true).build());
        idle(200);
        View row = (View) find(activityRoot(), CopyVdHelper.VD_HM_EXPIRE_STALE).getParent().getParent();
        assertTrue(row.createAccessibilityNodeInfo().getContentDescription().toString().contains("上次"));
        helper().openConsent((Runnable) null);
        Dialog d = dialogWith(CopyVdHelper.VD_HM_EXPIRE_SUB_UNVERIFIED);
        assertNotNull(d);
        assertNull(find(d.getWindow().getDecorView(), CopyVdHelper.VD_HC_CHECK));
    }

    @Test public void expiryOffNeedsNoConfirm() {
        launch("V55", "on");
        assertTrue(shows(CopyVdHelper.VD_HM_EXPIRE_SUB_ON));
        click(activityRoot(), CopyVdHelper.VD_HM_EXPIRE_TITLE);
        assertNull(dialogWith(CopyVdHelper.VD_HC_CHECK));
        idle(600);
        assertEquals(VdBuiltinSnapshot.NoExpiry.OFF, snapshot().noExpiry);
        assertTrue(shows(CopyVdHelper.VD_HC_SNACK_OFF));
    }

    @Test public void consentFixtureVariants() {
        launch("V54", null);
        Dialog d = dialogWith(CopyVdHelper.VD_HC_CHECK);
        assertNotNull(d);
        assertFalse(button(d.getWindow().getDecorView(), CopyVdHelper.VD_HC_OK).isEnabled());
        controller.get().onNewIntent(new Intent().putExtra("vd_state", "V54").putExtra("vd_reason", "system"));
        ShadowLooper.idleMainLooper();
        d = dialogWith(CopyVdHelper.VD_HC_SYSTEM);
        assertNotNull("POC 修订 2：系统里已设置", d);
        assertNull(find(d.getWindow().getDecorView(), CopyVdHelper.VD_HC_CHECK));
    }

    // ---------------- V56 / V57 ----------------

    @Test public void stopWithoutCastingIsImmediate() {
        launch("V55", null);
        click(activityRoot(), CopyVdHelper.VD_HM_STOP);
        assertTrue(dialogs().isEmpty());
        assertEquals(VdBuiltinSnapshot.Helper.IDLE, snapshot().helper);
        assertTrue(shows(CopyVdHelper.VD_HM_SNACK_STOPPED));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOPPED));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOPPED_SUB));
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
    }

    private VdHelperFake manualStop(Result result, long delay) {
        launch("V55", null);
        VdHelperFake fake = (VdHelperFake) helper().actions();
        fake.stopResult = result;
        fake.stopMs = delay;
        click(activityRoot(), CopyVdHelper.VD_HM_STOP);
        return fake;
    }

    private void assertNotStopped() {
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOPPED));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOPPED));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOPPED_SUB));
    }

    private void assertStopUnknown() {
        assertNotStopped();
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN_SUB));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOPPING));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_RUNNING));
    }

    @Test public void stopPartialSurvivesReopenAndRetryCanConfirm() {
        VdHelperFake fake = manualStop(Result.PARTIAL, 300);
        assertEquals(VdBuiltinSnapshot.Helper.IDLE, snapshot().helper);
        assertNotStopped();
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOPPING));
        assertFalse(shows(CopyVdHelper.VD_HM_STOP_SUB));
        idle(500);
        assertStopUnknown();
        assertTrue(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        helper().back();
        idle(7000);
        helper().openManage();
        assertStopUnknown();
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        fake.stopResult = Result.OK;
        click(activityRoot(), CopyVdHelper.VD_HM_STOP_RETRY);
        assertNotStopped();
        idle(500);
        assertTrue(shows(CopyVdHelper.VD_HM_SNACK_STOPPED));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOPPED));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOPPED_SUB));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
        assertFalse(shows(CopyVdHelper.VD_HM_STOP_RETRY));
        assertEquals(List.of("stop", "stop"), fake.log);
    }

    private void finishManage() {
        helper().back();
        controller.get().finish();
        controller.pause().stop().destroy();
        controller = null;
    }

    @Test public void stopWarningExpiresEvenIfRestartAndDeathBothHappenWhilePaused() {
        VdHelperFake fake = manualStop(Result.PARTIAL, 0);
        assertStopUnknown();
        controller.pause();
        fake.set(VdHelperFixture.of(ApplicationInfo.FLAG_DEBUGGABLE, "V55", null).state());
        fake.set(snapshot().toBuilder().helper(VdBuiltinSnapshot.Helper.IDLE, 0, false, false,
                VdBuiltinSnapshot.FailCause.NONE).build());
        controller.resume();
        idle(300);
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOPPED));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
    }

    @Test public void auditFreshActivitySameEngine() {
        VdHelperFake fake = manualStop(Result.PARTIAL, 0);
        assertStopUnknown();
        long generation = snapshot().manualStop.generation();
        idle(7_500);
        finishManage();
        launch("V55", "stopped");
        helper().pause();
        ReflectionHelpers.setField(helper(), "actions", fake);
        helper().resume();
        idle(200);
        assertStopUnknown();
        assertTrue(shows(CopyVdHelper.VD_HM_STOP_RETRY));
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        assertEquals(generation, snapshot().manualStop.generation());
        fake.stopResult = Result.OK;
        click(activityRoot(), CopyVdHelper.VD_HM_STOP_RETRY);
        assertTrue(snapshot().manualStop.generation() > generation);
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOPPED));
        assertEquals(List.of("stop", "stop"), fake.log);
    }

    private static Looper engineLooper(VdBuiltinActions engine, String field) {
        Handler handler = ReflectionHelpers.getField(engine, field);
        return handler.getLooper();
    }

    private void stopLiveHelper(VdUnpairStopTest.LiveHelper live) {
        VdBuiltinActions engine = helper().actions();
        AdbSeamAccess.snapshotLooper().idle();
        idle(400);
        helper().openManage();
        idle(400);
        assertTrue(snapshot().ready());
        click(activityRoot(), CopyVdHelper.VD_HM_STOP);
        Shadows.shadowOf(engineLooper(engine, "control")).idle();
        AdbSeamAccess.snapshotLooper().idle();
        idle(400);
        assertTrue(live.alive());
        assertEquals(1, live.destroyCalls());
        assertTrue(snapshot().toString(), snapshot().paired());
        assertEquals(Result.PARTIAL, snapshot().manualStop.result());
        assertStopUnknown();
    }

    @Test public void auditFreshRealEngine() {
        MainActivity app = launch(null, null);
        VdBuiltinActions engine = helper().actions();
        Shadows.shadowOf(engineLooper(engine, "work")).idle();
        assertTrue(AndroidAdb.setPairedFor(ReflectionHelpers.getField(engine, "app"), 123));
        try (var live = new VdUnpairStopTest.LiveHelper(app)) {
            stopLiveHelper(live);
            controller.recreate();
            idle(500);
            assertStopUnknown();
            finishManage();
            launch(null, null);
            helper().openManage();
            idle(500);
            assertTrue(engine == helper().actions());
            assertTrue(live.alive());
            assertTrue(snapshot().stoppedByUser);
            assertEquals(Result.PARTIAL, snapshot().manualStop.result());
            assertStopUnknown();
            assertTrue(shows(CopyVdHelper.VD_HM_STOP_RETRY));
            assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        }
    }

    @Test public void extraColdRace() throws Exception { coldStopRestore(true); }
    @Test public void extraColdControl() throws Exception { coldStopRestore(false); }

    /** 只推迟 work 线程读停止意图，让独立的快照线程照常读同一份偏好。 */
    private static Context delayedStopPrefs(Context base, CountDownLatch entered, CountDownLatch release) {
        SharedPreferences disk = base.getSharedPreferences("vd_builtin", Context.MODE_PRIVATE);
        assertTrue(disk.getBoolean("user_stopped", false));
        SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getBoolean") && "user_stopped".equals(args[0])) {
                        entered.countDown();
                        assertTrue(release.await(10, TimeUnit.SECONDS));
                    }
                    return method.invoke(disk, args);
                });
        return new ContextWrapper(base) {
            @Override public Context getApplicationContext() { return this; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return "vd_builtin".equals(name) ? prefs : super.getSharedPreferences(name, mode);
            }
        };
    }

    private void coldStopRestore(boolean snapshotFirst) throws Exception {
        MainActivity first = launch(null, null);
        VdBuiltinActions original = helper().actions();
        Context base = ReflectionHelpers.getField(original, "app");
        Shadows.shadowOf(engineLooper(original, "work")).idle();
        assertTrue(AndroidAdb.setPairedFor(base, 123));
        try (var live = new VdUnpairStopTest.LiveHelper(first)) {
            stopLiveHelper(live);
            Bundle saved = new Bundle();
            controller.pause().saveInstanceState(saved).stop().destroy();
            controller = null;
            assertTrue(saved.getBoolean("vdStopUnknown"));
            assertTrue(saved.getBoolean("vdStopSent"));

            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(snapshotFirst ? 1 : 0);
            Context context = delayedStopPrefs(base, entered, release);
            VdHelperConnector previous = VdHelperConnector.get(base);
            var existing = new HashSet<>(ShadowLooper.getAllLoopers());
            ReflectionHelpers.setStaticField(VdHelperConnector.class, "instance", null);
            try {
                // 重建助手和引擎，沿用已有的配对协调器，不重复安装它的会话监听。
                VdBuiltinEngine cold = ReflectionHelpers.callConstructor(VdBuiltinEngine.class,
                        ReflectionHelpers.ClassParameter.from(Context.class, context));
                ReflectionHelpers.setStaticField(VdBuiltinEngine.class, "instance", cold);
                ReflectionHelpers.setStaticField(VdBuiltin.class, "instance", cold);
                Looper work = engineLooper(cold, "work");
                Looper control = engineLooper(cold, "control");
                Looper snapshots = ShadowLooper.getAllLoopers().stream().filter(l -> !existing.contains(l)
                        && l.getThread().getName().equals("镜投-引擎快照")).findFirst().orElseThrow();
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                if (!snapshotFirst) Shadows.shadowOf(work).idle();
                Shadows.shadowOf(snapshots).idle();
                assertFalse(cold.snapshot().isInitial());
                assertTrue(cold.snapshot().paired());
                assertEquals(VdBuiltinSnapshot.Helper.IDLE, cold.snapshot().helper);
                assertEquals(!snapshotFirst, cold.snapshot().stoppedByUser);
                assertNull(cold.snapshot().manualStop);

                controller = Robolectric.buildActivity(MainActivity.class, new Intent());
                controller.create(saved).start().resume().visible();
                idle(400);
                assertSame(cold, helper().actions());
                assertStopUnknown();
                release.countDown();
                Shadows.shadowOf(work).idle();
                Shadows.shadowOf(control).idle();
                Shadows.shadowOf(snapshots).idle();
                idle(500);
                assertTrue(snapshot().paired() && snapshot().stoppedByUser);
                assertStopUnknown();
                assertFalse(shows(CopyVdHelper.VD_HM_STOP_RETRY));
                assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
                assertTrue(live.alive());
                assertEquals(1, live.destroyCalls());
                assertNull(snapshot().manualStop);
                assertNull(ReflectionHelpers.getField(VdHelperConnector.get(context), "lastStop"));
                finishManage();
            } finally {
                release.countDown();
                ReflectionHelpers.setStaticField(VdBuiltin.class, "instance", original);
                ReflectionHelpers.setStaticField(VdBuiltinEngine.class, "instance", original);
                ReflectionHelpers.setStaticField(VdHelperConnector.class, "instance", previous);
                // Robolectric 跨用例共用进程。只收掉本次冷启动引擎创建的线程。
                for (Looper l : new ArrayList<>(ShadowLooper.getAllLoopers())) {
                    if (existing.contains(l)) continue;
                    String name = l.getThread().getName();
                    if (name.startsWith("镜投-引擎") || name.equals("镜投-配对会话")) {
                        l.quitSafely();
                        l.getThread().join(3_000);
                        assertFalse(l.getThread().isAlive());
                    }
                }
            }
        }
    }

    @Test public void stopFailedKeepsRunningCardAndAllowsRetry() {
        VdHelperFake fake = manualStop(Result.FAILED, 0);
        assertNotStopped();
        assertTrue(shows(CopyVdHelper.VD_HM_SNACK_STOP_FAILED));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_RUNNING));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_RUNNING_SUB));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        fake.stopResult = Result.PARTIAL;
        click(activityRoot(), CopyVdHelper.VD_HM_STOP);
        assertStopUnknown();
        fake.stopResult = Result.FAILED;
        click(activityRoot(), CopyVdHelper.VD_HM_STOP_RETRY);
        assertNotStopped();
        assertTrue(shows(CopyVdHelper.VD_HM_SNACK_STOP_FAILED));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOP_FAILED_SUB));
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
    }

    @Test public void stopRecreatesDuringAndAfterConfirmationWithoutRepeating() {
        VdHelperFake original = manualStop(Result.PARTIAL, 1500);
        controller.recreate();
        assertNotStopped();
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOPPING));
        idle(1600);
        assertStopUnknown();
        assertTrue(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        controller.recreate();
        idle(300);
        assertStopUnknown();
        assertEquals(List.of("stop"), original.log);
        assertFalse(((VdHelperFake) helper().actions()).log.contains("stop"));
        click(activityRoot(), CopyVdHelper.VD_HM_START);
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_PREPARING));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
        idle(1500);
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_RUNNING));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_RUNNING_SUB));
    }

    @Test public void stopReturnsWhilePausedAndReconcilesOnReconnect() {
        VdHelperFake fake = manualStop(Result.PARTIAL, 300);
        controller.pause();
        idle(500);
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        controller.resume();
        idle(300);
        assertStopUnknown();
        assertTrue(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        VdBuiltinSnapshot idle = snapshot();
        fake.set(VdHelperFixture.of(ApplicationInfo.FLAG_DEBUGGABLE, "V55", null).state());
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_RUNNING));
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        fake.set(idle);
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOPPED));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
    }

    @Test public void stopLateCallbackCannotReplaceNewRoundOrUnpairResult() {
        VdHelperFake fake = manualStop(Result.PARTIAL, 2500);
        fake.set(VdHelperFixture.of(ApplicationInfo.FLAG_DEBUGGABLE, "V55", null).state());
        idle(3000);
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_RUNNING));
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        click(activityRoot(), CopyVdHelper.VD_HM_STOP);
        confirmUnpair(UnpairIssue.STOP);
        idle(3000);
        assertTrue(shows(CopyVdHelper.VD_HM_UNPAIR_STOP));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_UNPAIRED));
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
    }

    @Test public void stopPartialThenUnpairClearsWarning() {
        manualStop(Result.PARTIAL, 0);
        assertStopUnknown();
        confirmUnpair();
        idle(2000);
        assertTrue(shows(CopyVdHelper.VD_HM_UNPAIR_SNACK));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_UNPAIRED));
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
    }

    @Test public void stopSavedStateOnlyKeepsPartial() { restoreStopWithoutCallback(0); }
    @Test public void stopSavedStateOnlyDoesNotWaitForever() { restoreStopWithoutCallback(1500); }

    @Test public void adjacentBundledMissedRestart() {
        restoreStopWithoutCallback(0);
        VdHelperFake fake = (VdHelperFake) helper().actions();
        assertStopUnknown();
        assertTrue(snapshot().stoppedByUser);
        assertNull(snapshot().manualStop);

        controller.pause();
        fake.prepare(VdBuiltinActions.Trigger.USER_RETRY);
        assertEquals(VdBuiltinSnapshot.Helper.PREPARING, snapshot().helper);
        idle(fake.prepareMs);
        assertTrue(snapshot().ready());
        fake.set(snapshot().toBuilder().helper(VdBuiltinSnapshot.Helper.IDLE, 0, false, false,
                VdBuiltinSnapshot.FailCause.NONE).build());
        assertFalse(snapshot().stoppedByUser);
        assertNull(snapshot().manualStop);
        controller.resume();
        idle(500);

        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOPPED));
        assertFalse(shows(CopyVdHelper.VD_HM_STOP_RETRY));
        assertFalse(shows(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL));
        assertFalse(fake.log.contains("stop"));
    }

    @Test public void stopSavedStateIgnoresColdStartPlaceholderButClearsOnRealUnpair() {
        restoreStopWithoutCallback(0);
        VdHelperFake fake = (VdHelperFake) helper().actions();
        VdBuiltinSnapshot detached = snapshot();
        fake.set(VdBuiltinSnapshot.initial());
        fake.set(detached);
        assertStopUnknown();
        fake.set(new VdBuiltinSnapshot.Builder().build());
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_UNPAIRED));
        fake.set(detached);
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
    }

    private void restoreStopWithoutCallback(long delay) {
        VdHelperFake original = manualStop(Result.PARTIAL, delay);
        android.os.Bundle state = new android.os.Bundle();
        controller.pause().saveInstanceState(state).stop().destroy();
        controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        controller.create(state).start().resume().visible();
        idle(2000);
        assertNotStopped();
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN));
        assertTrue(shows(delay == 0 ? CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN_SUB : CopyVdHelper.VD_HM_STATE_STOP_FAILED_SUB));
        assertFalse(shows(CopyVdHelper.VD_HM_STATE_STOPPING));
        assertFalse(shows(CopyVdHelper.VD_HM_STOP_RETRY));
        assertTrue(shows(CopyVdHelper.VD_HM_START));
        assertEquals(List.of("stop"), original.log);
        assertFalse(((VdHelperFake) helper().actions()).log.contains("stop"));
    }

    @Test public void stopSmallDay() throws Exception { checkStopLayout(false); }
    @Test public void stopSmallNight() throws Exception { checkStopLayout(true); }

    private void checkStopLayout(boolean night) throws java.io.IOException {
        RuntimeEnvironment.setQualifiers("+w320dp-h640dp-" + (night ? "night" : "notnight") + "-xxhdpi");
        RuntimeEnvironment.setFontScale(1.5f);
        launch("V55", null);
        assertEquals(960, activityRoot().getWidth());
        assertEquals(1920, activityRoot().getHeight());
        assertEquals(night, activityRoot().getResources().getConfiguration().isNightModeActive());
        assertEquals(1.5f, activityRoot().getResources().getConfiguration().fontScale, .001f);
        VdHelperFake fake = (VdHelperFake) helper().actions();
        fake.stopResult = Result.PARTIAL;
        pressVisible(find(activityRoot(), CopyVdHelper.VD_HM_STOP, true));
        assertStopUnknown();
        TextView snack = find(activityRoot(), CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL, true);
        checkText(snack);
        checkStopText(snack);
        assertFullyVisible(snack);
        TextView title = find(activityRoot(), CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN, true);
        View labels = (View) title.getParent();
        View card = (View) labels.getParent().getParent();
        card.requestRectangleOnScreen(new Rect(0, 0, card.getWidth(), card.getHeight()), true);
        idle(300);
        assertFullyVisible(card);
        saveSetupShot("stop-partial-small-" + (night ? "night" : "day"));
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, card.getAccessibilityLiveRegion());
        var node = labels.createAccessibilityNodeInfo();
        assertTrue(node.isScreenReaderFocusable() && node.isVisibleToUser());
        assertEquals(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN + "。" + CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN_SUB,
                node.getContentDescription().toString());
        assertTrue(find(card, CopyVdHelper.VD_HM_START, true).createAccessibilityNodeInfo().isClickable());
        View ancestor = card;
        while (!(ancestor instanceof ScrollView)) ancestor = (View) ancestor.getParent();
        checkStopText(ancestor);
        idle(7000);
        TextView retry = find(activityRoot(), CopyVdHelper.VD_HM_STOP_RETRY, true);
        View row = (View) retry.getParent().getParent();
        assertTrue(row.createAccessibilityNodeInfo().getContentDescription().toString().contains(CopyVdHelper.VD_HM_STOP_RETRY));
        fake.stopResult = Result.OK;
        pressVisible(retry);
        assertTrue(shows(CopyVdHelper.VD_HM_SNACK_STOPPED));
    }

    private static void checkStopText(View v) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) checkStopText(g.getChildAt(i));
        } else if (v instanceof TextView t) {
            String label = t.getText().toString();
            android.text.Layout layout = t.getLayout();
            assertTrue(label, layout.getHeight() <= t.getHeight() - t.getCompoundPaddingTop() - t.getCompoundPaddingBottom());
            assertEquals(label, t.length(), layout.getLineEnd(layout.getLineCount() - 1));
            for (int i = 0; i < layout.getLineCount(); i++) {
                assertEquals(label, 0, layout.getEllipsisCount(i));
                assertTrue(label, layout.getLineMax(i) <= t.getWidth() - t.getCompoundPaddingLeft() - t.getCompoundPaddingRight() + 1);
            }
        }
    }

    @Test public void stopWhileCastingAsks() {
        launch("V56", null);
        Dialog d = dialogWith(CopyVdHelper.VD_HM_STOP_ASK_TITLE);
        assertNotNull(d);
        assertNotNull(find(d.getWindow().getDecorView(), "正在单独投「哔哩哔哩」"));
        click(d.getWindow().getDecorView(), CopyVdHelper.VD_HM_STOP_ASK_OK);
        assertEquals(VdBuiltinSnapshot.Helper.IDLE, snapshot().helper);
    }

    @Test public void unpairAsksThenForgets() {
        launch("V55", "on");
        click(activityRoot(), CopyVdHelper.VD_HM_UNPAIR_SUB);
        Dialog d = dialogWith(CopyVdHelper.VD_HM_UNPAIR_TITLE);
        assertNotNull(d);
        assertNotNull(find(d.getWindow().getDecorView(), "jingtou"));
        click(d.getWindow().getDecorView(), CopyVdHelper.VD_HM_UNPAIR_OK);
        idle(600);
        assertEquals(VdBuiltinSnapshot.Pairing.UNPAIRED, snapshot().pairing);
        assertTrue(shows(CopyVdHelper.VD_HM_UNPAIR_SNACK));
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_UNPAIRED));
        assertFalse(shows(CopyVdHelper.VD_HM_UNPAIR_SUB));
    }

    @Test public void unpairPartialSaysWhatIsLeft() {
        launch("V55", "repair");
        click(activityRoot(), CopyVdHelper.VD_HM_UNPAIR_SUB);
        click(dialogWith(CopyVdHelper.VD_HM_UNPAIR_TITLE).getWindow().getDecorView(), CopyVdHelper.VD_HM_UNPAIR_OK);
        idle(600);
        assertEquals(VdBuiltinSnapshot.Pairing.UNPAIRED, snapshot().pairing);
        assertTrue(shows(CopyVdHelper.VD_HM_UNPAIR_PARTIAL));
    }

    private VdHelperFake confirmUnpair(UnpairIssue... issues) {
        VdHelperFake fake = (VdHelperFake) helper().actions();
        fake.unpairIssues.addAll(List.of(issues));
        click(activityRoot(), CopyVdHelper.VD_HM_UNPAIR_SUB);
        click(dialogWith(CopyVdHelper.VD_HM_UNPAIR_TITLE).getWindow().getDecorView(), CopyVdHelper.VD_HM_UNPAIR_OK);
        assertEquals(1, java.util.Collections.frequency(fake.log, "unpair"));
        return fake;
    }

    private Dialog restoredResult(int count, String... details) {
        idle(700);
        assertEquals(1, dialogs().size());
        Dialog result = dialogWith(Copy.f(CopyVdHelper.VD_HM_UNPAIR_RESULT, count));
        assertNotNull(result);
        for (String detail : details) checkText(find(result.getWindow().getDecorView(), detail, true));
        assertFalse(((VdHelperFake) helper().actions()).log.contains("unpair"));
        return result;
    }

    @Test public void unpairRecreateTwiceCloseThenNewAction() {
        RuntimeEnvironment.setQualifiers("+w320dp-h640dp-notnight-xxhdpi");
        RuntimeEnvironment.setFontScale(1.5f);
        launch("V55", "unverified");
        VdHelperFake original = confirmUnpair(UnpairIssue.SECURE_SETTINGS, UnpairIssue.BATTERY);
        idle(600);
        Dialog previous = dialogWith(Copy.f(CopyVdHelper.VD_HM_UNPAIR_RESULT, 4));
        assertNotNull(previous);
        for (int i = 0; i < 2; i++) {
            controller.recreate();
            assertFalse(previous.isShowing());
            previous = restoredResult(4, CopyVdHelper.VD_HM_UNPAIR_CLEARED, CopyVdHelper.VD_HM_UNPAIR_EXPIRY,
                    CopyVdHelper.VD_HM_UNPAIR_SECURE, CopyVdHelper.VD_HM_UNPAIR_BATTERY);
        }
        // 在关闭动画或 dismiss 回调结束前重建。
        assertTrue(find(previous.getWindow().getDecorView(), Copy.P_CLOSE, true).performClick());
        controller.recreate();
        idle(700);
        assertTrue(dialogs().isEmpty());
        assertEquals(1, java.util.Collections.frequency(original.log, "unpair"));

        // 新夹具模拟再次配对，再解除应只出现第二次的结果。
        VdHelperFake next = confirmUnpair(UnpairIssue.LOCAL_FAILED, UnpairIssue.STOP);
        idle(600);
        controller.recreate();
        Dialog second = restoredResult(3, CopyVdHelper.VD_HM_UNPAIR_LOCAL_FAILED + CopyVdHelper.VD_HM_UNPAIR_LOCAL_CHECK,
                CopyVdHelper.VD_HM_UNPAIR_STOP, CopyVdHelper.VD_HM_UNPAIR_EXPIRY);
        assertNull(find(second.getWindow().getDecorView(), CopyVdHelper.VD_HM_UNPAIR_BATTERY));
        second.onBackPressed();
        controller.recreate();
        idle(700);
        assertTrue(dialogs().isEmpty());
        assertEquals(1, java.util.Collections.frequency(next.log, "unpair"));
    }

    @Test public void unpairRecreateWhileWaitingForResult() {
        launch("V55", "unverified");
        VdHelperFake original = confirmUnpair(UnpairIssue.SECURE_SETTINGS, UnpairIssue.BATTERY);
        assertTrue(dialogs().isEmpty());
        controller.recreate();
        View row = (View) find(activityRoot(), CopyVdHelper.VD_HM_UNPAIR_SUB).getParent().getParent();
        assertFalse(row.isEnabled());
        restoredResult(4, CopyVdHelper.VD_HM_UNPAIR_EXPIRY, CopyVdHelper.VD_HM_UNPAIR_BATTERY);
        assertEquals(1, java.util.Collections.frequency(original.log, "unpair"));
    }

    @Test public void unpairPausedCallbackWaitsForResume() {
        launch("V55", "unverified");
        VdHelperFake original = confirmUnpair(UnpairIssue.SECURE_SETTINGS, UnpairIssue.BATTERY);
        controller.pause();
        idle(600);
        assertTrue(dialogs().isEmpty());
        controller.resume();
        idle(700);
        assertNotNull(dialogWith(Copy.f(CopyVdHelper.VD_HM_UNPAIR_RESULT, 4)));
        controller.pause().resume();
        idle(700);
        assertEquals(1, dialogs().size());
        assertEquals(1, java.util.Collections.frequency(original.log, "unpair"));
    }

    @Test public void unpairRecreateDoesNotReviveReplacedSnack() {
        launch("V55", "unverified");
        confirmUnpair();
        idle(600);
        assertTrue(shows(CopyVdHelper.VD_HM_UNPAIR_EXPIRY));
        controller.get().showSnack("替换提示", "info", 3000);
        controller.recreate();
        idle(600);
        assertFalse(shows(CopyVdHelper.VD_HM_UNPAIR_EXPIRY));
        assertTrue(dialogs().isEmpty());
    }

    @Test public void unpairRecreateOnlySavedState() {
        RuntimeEnvironment.setQualifiers("+w320dp-h480dp-night-xxhdpi");
        RuntimeEnvironment.setFontScale(2f);
        launch("V55", "unverified");
        VdHelperFake original = confirmUnpair(UnpairIssue.LOCAL_UNKNOWN);
        idle(600);
        assertNotNull(dialogWith(Copy.f(CopyVdHelper.VD_HM_UNPAIR_RESULT, 2)));
        android.os.Bundle state = new android.os.Bundle();
        controller.pause().saveInstanceState(state).stop().destroy();
        controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        controller.create(state).start().resume().visible();
        Dialog result = restoredResult(2, CopyVdHelper.VD_HM_UNPAIR_LOCAL_UNKNOWN + CopyVdHelper.VD_HM_UNPAIR_LOCAL_CHECK,
                CopyVdHelper.VD_HM_UNPAIR_EXPIRY);
        result.cancel();
        controller.recreate();
        idle(700);
        assertTrue(dialogs().isEmpty());
        assertEquals(1, java.util.Collections.frequency(original.log, "unpair"));
    }

    @Test public void unpairRecreateRemeasuresSnackButKeepsOpenSheet() {
        RuntimeEnvironment.setQualifiers("+w320dp-h640dp-notnight-xxhdpi");
        RuntimeEnvironment.setFontScale(1.5f);
        launch("V55", "unverified");
        VdHelperFake original = confirmUnpair(UnpairIssue.LOCAL_UNKNOWN);
        idle(600);
        String local = CopyVdHelper.VD_HM_UNPAIR_LOCAL_UNKNOWN + CopyVdHelper.VD_HM_UNPAIR_LOCAL_CHECK;
        assertFullyVisible(find(activityRoot(), local + CopyVdHelper.VD_HM_UNPAIR_EXPIRY, true));
        for (float scale : new float[]{2f, 1.5f}) {
            android.os.Bundle state = new android.os.Bundle();
            controller.pause().saveInstanceState(state).stop().destroy();
            RuntimeEnvironment.setFontScale(scale);
            controller = Robolectric.buildActivity(MainActivity.class, new Intent());
            controller.create(state).start().resume().visible();
            Dialog sheet = restoredResult(2, local, CopyVdHelper.VD_HM_UNPAIR_EXPIRY);
            idle(60_000);
            assertTrue(sheet.isShowing());
        }
        assertEquals(1, java.util.Collections.frequency(original.log, "unpair"));
    }

    @Test public void unpairRecreateSnackKeepsOriginalExpiry() {
        launch("V55", "on");
        VdHelperFake original = confirmUnpair();
        idle(1800);
        assertTrue(shows(CopyVdHelper.VD_HM_UNPAIR_SNACK));
        controller.recreate();
        idle(500);
        assertTrue(shows(CopyVdHelper.VD_HM_UNPAIR_SNACK));
        idle(1600);
        assertFalse(shows(CopyVdHelper.VD_HM_UNPAIR_SNACK));
        controller.recreate();
        idle(500);
        assertFalse(shows(CopyVdHelper.VD_HM_UNPAIR_SNACK));
        assertTrue(dialogs().isEmpty());
        assertEquals(1, java.util.Collections.frequency(original.log, "unpair"));
    }

    @Test public void unpairSmallDay() throws Exception { checkUnpairResults(true, false); }
    @Test public void unpairSmallNight() throws Exception { checkUnpairResults(true, true); }
    @Test public void unpairRegularDay() throws Exception { checkUnpairResults(false, false); }
    @Test public void unpairRegularNight() throws Exception { checkUnpairResults(false, true); }

    private void checkUnpairResults(boolean small, boolean night) throws Exception {
        RuntimeEnvironment.setQualifiers("+" + (small ? "w320dp-h640dp" : "w384dp-h832dp")
                + (night ? "-night" : "-notnight") + "-xxhdpi");
        RuntimeEnvironment.setFontScale(small ? 1.5f : 1f);
        launch("V55", "unverified");
        assertEquals(small ? 960 : 1152, activityRoot().getWidth());
        assertEquals(small ? 1920 : 2496, activityRoot().getHeight());
        assertEquals(night, activityRoot().getResources().getConfiguration().isNightModeActive());
        String prefix = (small ? "small" : "normal") + (night ? "-night-" : "-day-");
        for (int n : new int[]{1, 2, 3, 4, 7}) {
            if (n > 1) helper().test(VdHelperFixture.of(ApplicationInfo.FLAG_DEBUGGABLE, "V55", "unverified"));
            idle(400);
            VdHelperFake fake = (VdHelperFake) helper().actions();
            // 未确认来源的夹具会自动报告 EXPIRY。
            if (n >= 2) fake.unpairIssues.add(UnpairIssue.LOCAL_UNKNOWN);
            if (n >= 3) fake.unpairIssues.add(UnpairIssue.SECURE_SETTINGS);
            if (n >= 4) fake.unpairIssues.add(UnpairIssue.BATTERY);
            if (n == 7) fake.unpairIssues.addAll(List.of(UnpairIssue.STOP, UnpairIssue.ACCESSIBILITY, UnpairIssue.STORAGE));
            pressVisible(find(activityRoot(), CopyVdHelper.VD_HM_UNPAIR_SUB, true));
            View confirm = dialogWith(CopyVdHelper.VD_HM_UNPAIR_TITLE).getWindow().getDecorView();
            pressVisible(find(confirm, CopyVdHelper.VD_HM_UNPAIR_OK, true));
            idle(600);
            assertEquals(VdBuiltinSnapshot.Pairing.UNPAIRED, snapshot().pairing);
            assertFalse(shows(CopyVdHelper.VD_HM_UNPAIR_SNACK));
            String name = prefix + n;
            if (n <= 2) {
                assertTrue(dialogs().isEmpty());
                String lead = n == 1 ? CopyVdHelper.VD_HM_UNPAIR_CLEARED
                        : CopyVdHelper.VD_HM_UNPAIR_LOCAL_UNKNOWN + CopyVdHelper.VD_HM_UNPAIR_LOCAL_CHECK;
                TextView text = find(activityRoot(), lead + CopyVdHelper.VD_HM_UNPAIR_EXPIRY, true);
                checkText(text);
                assertFullyVisible(text);
                saveUnpairShot(name);
                idle(60_000);
            } else {
                checkResultSheet(name, n, small);
            }
            assertEquals(1, java.util.Collections.frequency(fake.log, "unpair"));
            assertTrue(dialogs().isEmpty());
            assertTrue(helper().open());
            assertTrue(shows(CopyVdHelper.VD_HM_STATE_UNPAIRED));
        }
    }

    @Test public void unpairTallLargeType() throws Exception { checkLargeType(640, 2f, false); }
    @Test public void unpairShortLargeType() throws Exception { checkLargeType(480, 1.5f, false); }
    @Test public void unpairShortLargestType() throws Exception { checkLargeType(480, 2f, false); }
    @Test public void unpairTallLargeNight() throws Exception { checkLargeType(640, 2f, true); }
    @Test public void unpairShortLargeNight() throws Exception { checkLargeType(480, 1.5f, true); }
    @Test public void unpairShortLargestNight() throws Exception { checkLargeType(480, 2f, true); }
    @Test public void unpairTwoStillFit() throws Exception { checkLargeType(640, 1.8f, false); }

    private void checkLargeType(int height, float scale, boolean night) throws Exception {
        RuntimeEnvironment.setQualifiers("+w320dp-h" + height + "dp" + (night ? "-night" : "-notnight") + "-xxhdpi");
        RuntimeEnvironment.setFontScale(scale);
        launch("V55", "on");
        assertEquals(960, activityRoot().getWidth());
        assertEquals(3 * height, activityRoot().getHeight());
        for (int n : new int[]{1, 2}) {
            if (n == 2) helper().test(VdHelperFixture.of(ApplicationInfo.FLAG_DEBUGGABLE, "V55", "unverified"));
            idle(400);
            VdHelperFake fake = (VdHelperFake) helper().actions();
            fake.unpairIssues.add(UnpairIssue.LOCAL_UNKNOWN);
            click(activityRoot(), CopyVdHelper.VD_HM_UNPAIR_SUB);
            click(dialogWith(CopyVdHelper.VD_HM_UNPAIR_TITLE).getWindow().getDecorView(), CopyVdHelper.VD_HM_UNPAIR_OK);
            idle(600);
            String name = height + "-" + scale + (night ? "-night-" : "-day-") + n;
            String local = CopyVdHelper.VD_HM_UNPAIR_LOCAL_UNKNOWN + CopyVdHelper.VD_HM_UNPAIR_LOCAL_CHECK;
            boolean fitsSingle = height == 640 || scale < 2;
            boolean fitsBoth = height == 640 && scale < 2;
            if (n == 1 ? fitsSingle : fitsBoth) {
                assertTrue(dialogs().isEmpty());
                TextView t = find(activityRoot(), local + (n == 2 ? CopyVdHelper.VD_HM_UNPAIR_EXPIRY : ""), true);
                checkText(t);
                assertFullyVisible(t);
                saveUnpairShot(name);
                idle(60_000);
            } else {
                checkResultSheet(name, n, true);
            }
            assertEquals(1, java.util.Collections.frequency(fake.log, "unpair"));
            assertTrue(dialogs().isEmpty());
            assertTrue(shows(CopyVdHelper.VD_HM_STATE_UNPAIRED));
        }
    }

    private void checkResultSheet(String name, int n, boolean small) throws Exception {
        String heading = Copy.f(CopyVdHelper.VD_HM_UNPAIR_RESULT, n);
        Dialog result = dialogWith(heading);
        assertNotNull(result);
        idle(60_000);
        assertTrue(result.isShowing());
        View root = result.getWindow().getDecorView();
        TextView title = find(root, heading, true);
        assertTrue(title.createAccessibilityNodeInfo().isHeading());
        assertFullyVisible(title);
        assertNull(find(root, CopyVdHelper.VD_HM_UNPAIR_CLEARED));
        assertNull(find(root, CopyVdHelper.VD_HM_UNPAIR_SNACK));
        List<String> expected = new ArrayList<>();
        expected.add(CopyVdHelper.VD_HM_UNPAIR_LOCAL_UNKNOWN + CopyVdHelper.VD_HM_UNPAIR_LOCAL_CHECK);
        if (n == 7) expected.add(CopyVdHelper.VD_HM_UNPAIR_STOP);
        if (n >= 2) expected.add(CopyVdHelper.VD_HM_UNPAIR_EXPIRY);
        if (n >= 3) expected.add(CopyVdHelper.VD_HM_UNPAIR_SECURE);
        if (n >= 4) expected.add(CopyVdHelper.VD_HM_UNPAIR_BATTERY);
        if (n == 7) {
            expected.add(CopyVdHelper.VD_HM_UNPAIR_ACCESS);
            expected.add(CopyVdHelper.VD_HM_UNPAIR_STORAGE);
        }
        for (String line : expected) checkText(find(root, line, true));
        TextView last = find(root, expected.get(n - 1), true);
        View ancestor = last;
        while (!(ancestor instanceof ScrollView)) ancestor = (View) ancestor.getParent();
        ScrollView scroll = (ScrollView) ancestor;
        if (small && n >= 4) assertTrue(scroll.canScrollVertically(1));
        saveUnpairShot(name + "-top");
        // 段落可能比一屏更长。连续视口要覆盖从第一段开头到最后一段末尾，不能跳行。
        assertEquals(0, scroll.getScrollY());
        while (scroll.canScrollVertically(1)) {
            int before = scroll.getScrollY();
            var scrollNode = scroll.createAccessibilityNodeInfo();
            assertTrue(scrollNode.isScrollable());
            assertTrue(scrollNode.getActionList().contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD));
            assertTrue(scroll.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null));
            // Robolectric 无自动绘制帧，推进框架发起的平滑滚动，不直接改 scrollY。
            idle(800);
            scroll.computeScroll();
            assertTrue(scroll.getScrollY() - before <= scroll.getHeight());
            assertTrue("scrollY=" + scroll.getScrollY() + " before=" + before, scroll.getScrollY() > before);
        }
        assertFullyVisible(last);
        assertTrue(last.createAccessibilityNodeInfo().isVisibleToUser());
        System.out.println(name + " scrollY=" + scroll.getScrollY() + " viewport=" + scroll.getHeight()
                + " last=" + last.getText() + " height=" + last.getHeight() + " layout=" + last.getLayout().getHeight());
        TextView close = find(root, Copy.P_CLOSE, true);
        assertFullyVisible(close);
        var node = close.createAccessibilityNodeInfo();
        assertTrue(node.isClickable() && node.isEnabled() && node.isFocusable() && node.isVisibleToUser());
        saveUnpairShot(name + "-end");
        if (n <= 2 || n == 4) assertTrue(close.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null));
        else result.onBackPressed();
        idle(500);
        assertFalse(result.isShowing());
    }

    private static void checkText(TextView text) {
        assertNotNull(text);
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, ((View) text.getParent()).getAccessibilityLiveRegion());
        assertEquals(text.getText().toString(), text.createAccessibilityNodeInfo().getText().toString());
        assertEquals(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 14,
                text.getResources().getDisplayMetrics()), text.getTextSize(), 0.1f);
        android.text.Layout layout = text.getLayout();
        int area = text.getHeight() - text.getCompoundPaddingTop() - text.getCompoundPaddingBottom();
        assertTrue("layout=" + layout.getHeight() + " area=" + area, layout.getHeight() <= area);
        assertEquals(text.length(), layout.getLineEnd(layout.getLineCount() - 1));
        for (int i = 0; i < layout.getLineCount(); i++) assertEquals(0, layout.getEllipsisCount(i));
    }

    private static void assertFullyVisible(View v) {
        Rect visible = new Rect();
        assertTrue(v.getGlobalVisibleRect(visible));
        assertEquals(v.getWidth(), visible.width());
        assertEquals(v.getHeight(), visible.height());
    }

    private void pressVisible(View view) {
        while (!view.isClickable()) view = (View) view.getParent();
        view.requestRectangleOnScreen(new Rect(0, 0, view.getWidth(), view.getHeight()), true);
        idle(100);
        assertFullyVisible(view);
        assertTrue(view.isEnabled() && view.performClick());
        idle(400);
    }

    private void saveUnpairShot(String name) throws java.io.IOException {
        String dir = System.getenv("VD_V57_SHOTS_DIR");
        if (dir == null || dir.isEmpty()) return;
        java.io.File out = new java.io.File(dir);
        if (!out.isDirectory()) assertTrue(out.mkdirs());
        VdSetupShotsTest.write(VdSetupShotsTest.render(controller.get(), 0), new java.io.File(out, name + ".png"));
    }

    // ---------------- V58 / V61 / V60 / V59 ----------------

    @Test public void shizukuPageFromManageAndBack() {
        launch("V55", null);
        click(activityRoot(), CopyVdHelper.VD_HM_SHIZUKU_SUB);
        assertTrue(shows(CopyVdHelper.VD_HZ_LEAD));
        assertTrue(helper().back());
        assertTrue(shows(CopyVdHelper.VD_HM_STATE_RUNNING));
        assertTrue(helper().back());
        assertFalse(helper().open());
    }

    @Test public void shizukuFixtures() {
        launch("V58", "none");
        assertTrue(shows(CopyVdHelper.VD_HZ_NONE));
        assertTrue(shows(CopyVdHelper.VD_HZ_BACK));
        controller.get().onNewIntent(new Intent().putExtra("vd_state", "V58"));
        ShadowLooper.idleMainLooper();
        assertTrue(shows(CopyVdHelper.VD_HZ1_BODY));
        assertTrue(shows(Copy.VD_REACT2_BTN));
        controller.get().onNewIntent(new Intent().putExtra("vd_state", "V58").putExtra("vd_reason", "confirm"));
        ShadowLooper.idleMainLooper();
        assertTrue(shows(Copy.VD_START_CONFIRMING));
        assertFalse("确认中不给按钮", shows(Copy.VD_REACT2_BTN));
        controller.get().onNewIntent(new Intent().putExtra("vd_state", "V58").putExtra("vd_reason", "grant"));
        ShadowLooper.idleMainLooper();
        assertTrue(shows(Copy.VD_STEP5_BODY));
    }

    @Test public void privacySheetFromManage() {
        launch("V55", null);
        click(activityRoot(), CopyVdHelper.VD_HX_LINK);
        Dialog d = dialogWith(CopyVdHelper.VD_HX_SAFE_TITLE);
        assertNotNull("V61 是面板", d);
        assertNotNull(find(d.getWindow().getDecorView(), CopyVdHelper.VD_HX_TITLE));
        assertNotNull(find(d.getWindow().getDecorView(), CopyVdHelper.VD_HX_DOES_TITLE));
        assertNotNull(find(d.getWindow().getDecorView(), CopyVdHelper.VD_HX_OFF_TITLE));
        click(d.getWindow().getDecorView(), CopyVdHelper.VD_HX_CLOSE);
        idle(500);
        assertNull(dialogWith(CopyVdHelper.VD_HX_SAFE_TITLE));
        assertTrue(helper().open());
    }

    @Test public void notificationSketchDefaultsToQuiet() {
        launch("V60", null);
        assertTrue(shows(VdHelperFixture.NOTIF_PAGE_TITLE));
        assertTrue(shows(VdHelperFixture.Notif.QUIET.text));
        controller.get().onNewIntent(new Intent().putExtra("vd_state", "V60").putExtra("vd_reason", "done"));
        ShadowLooper.idleMainLooper();
        assertTrue(shows(VdHelperFixture.Notif.DONE.title));
        assertFalse(shows(VdHelperFixture.NOTIF_CANCEL));
    }

    /** 二维码 N11 带「改用配对码」「不配了」、没有输入框；N12 没有按钮（DESIGN-qr-pairing §3.5）。 */
    @Test public void notificationSketchQrVariants() {
        launch("V60", "qr");
        assertTrue(shows(CopyPairNotif.N_PAIR_QR_TITLE));
        assertTrue(shows(CopyPairNotif.N_PAIR_QR_TEXT));
        assertTrue(shows(VdHelperFixture.NOTIF_QR_TOCODE));
        assertTrue(shows(VdHelperFixture.NOTIF_CANCEL));
        assertFalse(shows(VdHelperFixture.NOTIF_ACTION));
        assertFalse(shows(VdHelperFixture.NOTIF_INPUT));
        String[][] text = {
                {"qr_retry", CopyPairNotif.N_PAIR_QR_TITLE, CopyPairNotif.N_PAIR_QR_RETRY},
                {"qr_locked", CopyPairNotif.N_PAIR_QR_TITLE, CopyPairNotif.N_PAIR_QR_LOCKED},
                {"qr_failed", CopyPairNotif.N_PAIR_QR_FAILED_TITLE, CopyPairNotif.N_PAIR_QR_FAILED_TEXT},
                {"qr_hijack", CopyPairNotif.N_PAIR_QR_HIJACK_TITLE, CopyPairNotif.N_PAIR_QR_HIJACK_TEXT},
        };
        for (String[] t : text) {
            controller.get().onNewIntent(new Intent().putExtra("vd_state", "V60").putExtra("vd_reason", t[0]));
            ShadowLooper.idleMainLooper();
            assertTrue(t[0], shows(t[1]));
            assertTrue(t[0], shows(t[2]));
            boolean n11 = !t[0].startsWith("qr_failed") && !t[0].startsWith("qr_hijack");
            assertEquals(t[0], n11, shows(VdHelperFixture.NOTIF_QR_TOCODE));
            assertEquals(t[0], n11, shows(VdHelperFixture.NOTIF_CANCEL));
            assertFalse(t[0], shows(VdHelperFixture.NOTIF_INPUT));
        }
    }

    @Test public void helperLostResultCard() {
        launch("V59", null);
        assertFalse(helper().open());
        assertTrue(shows(Copy.VD_END_LOST_EB));
        assertTrue(shows(CopyVdHelper.VD_HR_END_TITLE));
        assertTrue(shows(CopyVdHelper.VD_HR_END_ACT));
        click(activityRoot(), CopyVdHelper.VD_HR_END_ACT);
        assertFalse("收起结果卡", shows(CopyVdHelper.VD_HR_END_TITLE));
    }

    // ---------------- 入口和返回 ----------------

    @Test public void entryInOptionsPanelAndBackReopensIt() {
        launch("V01", null);
        Dialog panel = dialogWith(Copy.VD_OPT_APP);
        assertNotNull(panel);
        click(panel.getWindow().getDecorView(), CopyVdHelper.VD_HM_ENTRY);
        idle(500);
        assertTrue(helper().open());
        assertTrue(shows(CopyVdHelper.VD_HM_TITLE));
        assertNull(dialogWith(Copy.VD_OPT_APP));
        assertTrue(helper().back());
        ShadowLooper.idleMainLooper();
        assertFalse(helper().open());
        assertNotNull("返回 = 回进来的那一页（面板）", dialogWith(Copy.VD_OPT_APP));
    }

    @Test public void noEntryBelowAndroid12() {
        launch("V02", null);
        Dialog panel = dialogWith(Copy.VD_OPT_APP);
        assertNotNull(panel);
        assertNull(find(panel.getWindow().getDecorView(), CopyVdHelper.VD_HM_ENTRY));
    }

    @Test public void publicEntriesWork() {
        launch(null, null);
        helper().openManage();
        assertTrue(shows(CopyVdHelper.VD_HM_TITLE));
        helper().openShizuku();
        assertTrue(shows(CopyVdHelper.VD_HZ_LEAD));
        helper().closeAll();
        assertFalse(helper().open());
        helper().openPrivacy();
        assertNotNull(dialogWith(CopyVdHelper.VD_HX_SAFE_TITLE));
        boolean[] closed = {false};
        helper().openConsent(() -> closed[0] = true);
        Dialog d = dialogWith(CopyVdHelper.VD_HC_CHECK);
        assertNotNull(d);
        d.cancel();
        idle(500);
        assertTrue(closed[0]);
    }

    @Test public void backKeyClosesHelperPageFirst() {
        launch("V55", null);
        controller.get().dispatchKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,
                android.view.KeyEvent.KEYCODE_BACK));
        controller.get().dispatchKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP,
                android.view.KeyEvent.KEYCODE_BACK));
        ShadowLooper.idleMainLooper();
        assertFalse(helper().open());
        assertFalse(controller.get().isFinishing());
    }

    @Test public void pageSurvivesRecreate() {
        launch(null, null);
        helper().openManage();
        helper().openShizuku();
        controller.recreate();
        ShadowLooper.idleMainLooper();
        assertTrue(helper().open());
        assertTrue(shows(CopyVdHelper.VD_HZ_LEAD));
        assertTrue(helper().back());
        assertTrue(shows(CopyVdHelper.VD_HM_TITLE));
    }

    /** 检视 m8：从首次设置页进 V58，授权 Shizuku 成功后首次设置页也收掉。 */
    @Test public void shizukuReadyClosesSetupBelow() {
        MainActivity a = launch("V40", null);
        assertTrue("首次设置页开着", pages(a).builtinOpen());
        helper().openShizuku();
        assertTrue(helper().open());
        helper().shizukuBecameReady();
        idle(500);
        assertFalse(helper().open());
        assertFalse("下面的首次设置页也收掉", pages(a).builtinOpen());
        assertTrue(shows(CopyVdHelper.VD_HZ_SNACK_OK));
    }

    /** 没有首次设置页时只关 V58 自己。 */
    @Test public void shizukuReadyFromManageOnlyClosesItself() {
        MainActivity a = launch("V55", null);
        helper().openShizuku();
        helper().shizukuBecameReady();
        idle(500);
        assertFalse(pages(a).builtinOpen());
        assertTrue("回到设置页", helper().open());
    }

    /** 每个夹具和变体都能画出来（不崩、页面或面板在）。 */
    @Test public void everyFixtureRenders() {
        String[][] cases = {
                {"V54", null}, {"V54", "checked"}, {"V54", "working"}, {"V54", "system"},
                {"V55", null}, {"V55", "stopped"}, {"V55", "unpaired"}, {"V55", "repair"}, {"V55", "shizuku"},
                {"V55", "preparing"}, {"V55", "refused"}, {"V55", "on"}, {"V55", "system"}, {"V55", "failed"},
                {"V55", "revoke-pending"}, {"V55", "grant-pending"},
                {"V56", null}, {"V57", null}, {"V58", null}, {"V58", "none"}, {"V58", "grant"}, {"V58", "denied"},
                {"V58", "wait"}, {"V58", "confirm"}, {"V59", null},
                {"V60", "quiet"}, {"V60", "found"}, {"V60", "code"}, {"V60", "window"}, {"V60", "working"},
                {"V60", "done"}, {"V60", "problem"}, {"V60", "qr"}, {"V60", "qr_retry"}, {"V60", "qr_locked"},
                {"V60", "qr_failed"}, {"V60", "qr_hijack"}, {"V61", null},
        };
        launch(null, null);
        for (String[] c : cases) {
            Intent i = new Intent().putExtra("vd_state", c[0]);
            if (c[1] != null) i.putExtra("vd_reason", c[1]);
            controller.get().onNewIntent(i);
            ShadowLooper.idleMainLooper();
            String name = c[0] + (c[1] == null ? "" : ":" + c[1]);
            if (c[0].equals("V59")) assertTrue(name, shows(CopyVdHelper.VD_HR_END_TITLE));
            else assertTrue(name, helper().open());
            if (c[0].equals("V54") || c[0].equals("V56") || c[0].equals("V57") || c[0].equals("V61")) {
                assertFalse(name + " 有面板 / 确认框", dialogs().isEmpty());
            }
        }
        // 换回普通夹具：设置页和对话框都收掉
        controller.get().onNewIntent(new Intent().putExtra("vd_state", "V03"));
        ShadowLooper.idleMainLooper();
        assertFalse(helper().open());
        assertTrue(dialogs().isEmpty());
        assertTrue(helper().actions() instanceof VdBuiltinActions);
    }
}
