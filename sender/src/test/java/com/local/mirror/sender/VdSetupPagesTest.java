package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Dialog;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.local.mirror.sender.VdBuiltinUi.Helper;
import com.local.mirror.sender.VdBuiltinUi.Pair;
import com.local.mirror.sender.vd.VdRoute.Wd;
import com.local.mirror.sender.vd.builtin.VdBuiltinActions;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

/**
 * Android 12+ 内置路径的页面（Robolectric，真 MainActivity）：
 * <ul>
 * <li>每个 V 状态和变体（debug 夹具 {@code vd_state} / {@code vd_reason}）都能渲染，关键文案在页面上；</li>
 * <li>正式流程（假引擎）：开始投屏按选路走、准备好接着开始、恢复页做完关页、V49 →「重新配对」、手动填码。</li>
 * </ul>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h860dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class VdSetupPagesTest {
    private ActivityController<MainActivity> controller;

    @Before public void setUp() {
        VdBuiltinUi.override = true;
    }

    @After public void tearDown() {
        if (controller != null) {
            controller.get().finish();
            controller.pause().stop().destroy();
        }
        VdBuiltinUi.override = null;
    }

    private MainActivity launch(Intent intent) {
        controller = Robolectric.buildActivity(MainActivity.class, intent);
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.setup();
        ShadowLooper.idleMainLooper();
        return controller.get();
    }

    static Intent fixture(String state, String reason) {
        Intent i = new Intent(RuntimeEnvironment.getApplication(), MainActivity.class).putExtra("vd_state", state);
        if (reason != null && !reason.isEmpty()) i.putExtra("vd_reason", reason);
        return i;
    }

    /** 页面上（含开着的面板）所有文字。 */
    static String texts(MainActivity a) {
        StringBuilder sb = new StringBuilder();
        collect(a.getWindow().getDecorView(), sb);
        Dialog d = ShadowDialog.getLatestDialog();
        if (d != null && d.isShowing() && d.getWindow() != null) collect(d.getWindow().getDecorView(), sb);
        return sb.toString();
    }

    private static void collect(View v, StringBuilder sb) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof TextView) sb.append(((TextView) v).getText()).append('\n');
        if (v.getContentDescription() != null) sb.append(v.getContentDescription()).append('\n');
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), sb);
        }
    }

    private static String plain(String marked) { return VdUi.marked(marked).text; }

    /** 每个状态 / 变体要在页面上看到的文案（IMPL-SPEC §12.10.11 内容要点）。 */
    static Map<String, String[]> expectations() {
        Map<String, String[]> m = new LinkedHashMap<>();
        m.put("V37", new String[] {CopyVdSetup.VD_HR_ROW_PREPARING, CopyVdSetup.VD_HR_DOCK_PREPARING});
        m.put("V38", new String[] {CopyVdSetup.VD_HR_ROW_WIRELESS, CopyVdSetup.VD_HR_DOCK_WIRELESS});
        m.put("V38/wifi", new String[] {CopyVdSetup.VD_HR_ROW_WIFI, CopyVdSetup.VD_HR_DOCK_WIFI});
        m.put("V38/repair", new String[] {CopyVdSetup.VD_HR_ROW_REPAIR, CopyVdSetup.VD_HR_DOCK_REPAIR});
        m.put("V38/dev", new String[] {CopyVdSetup.VD_HR_ROW_DEV, CopyVdSetup.VD_HR_DOCK_DEV});
        m.put("V38/failed", new String[] {CopyVdSetup.VD_HR_ROW_FAILED, CopyVdSetup.VD_HR_DOCK_FAILED});
        m.put("V39", new String[] {plain(CopyVdSetup.VD_HS_LEAD), CopyVdSetup.VD_HS1_TITLE, CopyVdSetup.VD_HS1_TIME,
                CopyVdSetup.VD_HS2_TIME, CopyVdSetup.VD_HS3_TIME, CopyVdSetup.VD_HS4_TIME, CopyVdSetup.VD_HS1_BODY,
                Copy.VD_STEP2_BTN, CopyVdSetup.VD_HS_WHY, CopyVdHelper.VD_HX_LINK, CopyVdSetup.VD_HS_SCOPE});
        m.put("V39/shizuku", new String[] {plain(CopyVdSetup.VD_HS_LEAD_FROM_SHIZUKU)});
        m.put("V40", new String[] {plain(CopyVdSetup.VD_HS2_BODY), Copy.VD_REACT1_BTN});
        m.put("V40/nowifi", new String[] {CopyVdSetup.VD_HS2_NOWIFI, CopyVdSetup.VD_HS2_WIFI_BTN});
        m.put("V40/unread", new String[] {CopyVdSetup.VD_HS2_NEXT});
        m.put("V41", new String[] {plain(CopyVdSetup.VD_HS3_A), plain(CopyVdSetup.VD_HS3_B), CopyVdSetup.VD_HS3_C,
                CopyVdSetup.VD_HP_SKETCH_CAP, CopyVdSetup.VD_HS3_BTN, CopyVdSetup.VD_HP_HELP_TITLE, CopyVdSetup.VD_HS3_NOLOCK});
        m.put("V42", new String[] {CopyVdSetup.VD_HP_WAITING, CopyVdSetup.VD_HS3_REOPEN});
        m.put("V43", new String[] {CopyVdSetup.VD_HP_FOUND});
        m.put("V44", new String[] {CopyVdSetup.VD_HP_WORKING});
        m.put("V45", new String[] {CopyVdSetup.VD_HP_ERR_CODE, CopyVdSetup.VD_HS3_REOPEN, plain(CopyVdSetup.VD_HP_HELP_NONOTIF)});
        m.put("V45/window", new String[] {CopyVdSetup.VD_HP_ERR_WINDOW});
        m.put("V45/locked", new String[] {CopyVdSetup.VD_HP_ERR_LOCKED, CopyVdSetup.VD_HS3_REOPEN});
        m.put("V45/timeout", new String[] {CopyVdSetup.VD_HP_ERR_TIMEOUT, CopyVdSetup.VD_HS3_BTN_AGAIN});
        m.put("V45/nowifi", new String[] {CopyVdSetup.VD_HP_ERR_NOWIFI});
        m.put("V45/unknown", new String[] {CopyVdSetup.VD_HP_ERR_UNKNOWN});
        m.put("V46", new String[] {CopyVdSetup.VD_HP_NOTIF_PERM, CopyVdSetup.VD_HP_NOTIF_PERM_BTN,
                plain(CopyVdSetup.VD_HP_HELP_MANUAL), plain(CopyVdSetup.VD_HP_HELP_LOCKED), CopyVdSetup.VD_HP_MANUAL_LINK, CopyVdHelper.VD_HZ_LINK});
        m.put("V46/off", new String[] {CopyVdSetup.VD_HP_NOTIF_OFF, CopyVdSetup.VD_HP_NOTIF_OFF_BTN});
        m.put("V46/low", new String[] {CopyVdSetup.VD_HP_NOTIF_LOW, CopyVdSetup.VD_HP_NOTIF_LOW_BTN});
        m.put("V47", new String[] {CopyVdSetup.VD_HP_MANUAL_TITLE, CopyVdSetup.VD_HP_MANUAL_DESC,
                CopyVdSetup.VD_HP_MANUAL_SUBMIT});
        m.put("V47/port", new String[] {CopyVdSetup.VD_HP_MANUAL_PORT, CopyVdSetup.VD_HP_MANUAL_PORT_HINT});
        m.put("V48", new String[] {CopyVdSetup.VD_HS4_WORKING, CopyVdSetup.VD_HS4_BODY});
        m.put("V48/retry", new String[] {"正在准备镜投助手（第 3 次）…"});
        m.put("V48/confirm", new String[] {CopyVdSetup.VD_HS4_CONFIRM});
        m.put("V49", new String[] {CopyVdSetup.VD_HS4_FAILED, CopyVdSetup.VD_HS4_RETRY, CopyVdSetup.VD_HS4_REPAIR});
        m.put("V49/stopped", new String[] {CopyVdSetup.VD_HS4_FAILED_STOPPED});
        m.put("V49/home", new String[] {CopyVdSetup.VD_HR_FAILED_TITLE, CopyVdSetup.VD_HS4_FAILED_ONE, CopyVdHelper.VD_HM_ENTRY});
        m.put("V50", new String[] {CopyVdSetup.VD_HR_WD_TITLE, CopyVdSetup.VD_HR_WD_LEAD, CopyVdSetup.VD_HR_WD_STEP_TITLE,
                CopyVdSetup.VD_HR_WD_STEP_BODY, Copy.VD_REACT1_BTN});
        m.put("V50/na", new String[] {plain(CopyVdSetup.VD_HR_WD_LEAD_NA)});
        m.put("V51", new String[] {CopyVdSetup.VD_HR_WIFI_LEAD, CopyVdSetup.VD_HR_WIFI_BTN, CopyVdSetup.VD_HR_WIFI_HOTSPOT,
                CopyVdSetup.VD_HR_WIFI_TOSCREEN});
        m.put("V52", new String[] {CopyVdSetup.VD_HR_REPAIR_TITLE, plain(CopyVdSetup.VD_HR_REPAIR_LEAD), CopyVdSetup.VD_HS3_BTN});
        m.put("V52/key", new String[] {CopyVdSetup.VD_HR_REPAIR_LEAD_KEY});
        m.put("V53", new String[] {CopyVdSetup.VD_HR_DEV_TITLE, CopyVdSetup.VD_HR_DEV_LEAD, CopyVdSetup.VD_HS1_TITLE,
                CopyVdSetup.VD_HS2_TITLE});
        m.put("V10", new String[] {Copy.VD_OK_TITLE, CopyVdSetup.VD_HS_OK_BODY, CopyVdSetup.VD_HS_OK_AUTO,
                CopyVdSetup.VD_HC_CARD_TITLE, CopyVdSetup.VD_HC_CARD_BODY, CopyVdHelper.VD_HM_ENTRY, CopyVdSetup.VD_HS_SCOPE});
        m.put("V10/repair", new String[] {CopyVdSetup.VD_HR_REPAIR_OK_TITLE, CopyVdSetup.VD_HC_CARD_BODY_REPAIR});
        m.put("V10/refused", new String[] {CopyVdSetup.VD_HS_OK_AUTO_REFUSED});
        m.put("V01", new String[] {CopyVdSetup.VD_STATE_SETUP_IN, CopyVdSetup.VD_OPT_APP_DESC_IN});
        m.put("V02/nowd", new String[] {CopyVdSetup.VD_HR_STATE_NOWD});
        return m;
    }

    /** 不该出现的（主路径不提 Shizuku、页面上没有原来的 Shizuku 设置步骤）。 */
    private static final String[] NEVER = {Copy.VD_STEP1_TITLE, Copy.VD_STEP4_TITLE, Copy.VD_SETUP_LEAD};

    @Test public void everyStateAndVariantRenders() {
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, String[]> e : expectations().entrySet()) {
            String[] key = e.getKey().split("/");
            MainActivity a = launch(fixture(key[0], key.length > 1 ? key[1] : null));
            ShadowLooper.idleMainLooper();
            String shown = texts(a);
            for (String want : e.getValue()) if (!shown.contains(want)) missing.add(e.getKey() + " 少了「" + want + "」");
            if (!key[0].equals("V01") && !key[0].equals("V02")) {
                for (String no : NEVER) if (("\n" + shown).contains("\n" + no + "\n")) missing.add(e.getKey() + " 不该有「" + no + "」");
            }
            tearDown();
            VdBuiltinUi.override = true;
            controller = null;
        }
        assertEquals(new ArrayList<String>(), missing);
    }

    /** 每个变体名都在夹具表里（截图脚本按 reasons() 拍）。 */
    @Test public void reasonsCoverExpectations() {
        Map<String, String[]> m = expectations();
        for (TestExtras.VdCase c : TestExtras.VdCase.values()) {
            for (String r : VdSetupFixtures.reasons(c)) {
                if (VdSetupFixtures.of(c, r) == null) continue;
                String key = r.isEmpty() ? c.name() : c.name() + "/" + r;
                assertTrue(key, m.containsKey(key));
            }
        }
        // 第 1 步、第 2 步耗时只在没完成时显示
        MainActivity a = launch(fixture("V41", null));
        String shown = texts(a);
        assertFalse(shown.contains(CopyVdSetup.VD_HS1_TIME + "\n" + CopyVdSetup.VD_HS2_TITLE));
        assertTrue(shown.contains(CopyVdSetup.VD_HS3_TIME));
        assertFalse(shown.contains(CopyVdSetup.VD_HS2_TIME));
    }

    // ---------------- 正式流程（假引擎）----------------

    private VdBuiltinUi.Fake engine;

    private MainActivity real(VdBuiltinUi.State state, VdBuiltinUi.Sys sys, boolean single) {
        VdUi.setSingle(RuntimeEnvironment.getApplication(), single);
        controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.create();
        engine = new VdBuiltinUi.Fake(state);
        pages(controller.get()).useEngine(engine, sys);
        controller.start().resume().visible();
        ShadowLooper.idleMainLooper();
        return controller.get();
    }

    private static VdPages pages(MainActivity a) { return (VdPages) field(a, "vdPages"); }

    private static Object field(Object owner, String name) {
        try {
            var f = owner.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(owner);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static String page(MainActivity a) { return String.valueOf(field(pages(a), "page")); }

    private static final VdBuiltinUi.Sys GOOD = new VdBuiltinUi.Sys(true, true, Wd.ON);
    private static final Target TV = Target.of("示例电视", "192.0.2.10", 7000);

    private void set(VdBuiltinUi.State s) {
        engine.set(s);
        ShadowLooper.idleMainLooper();
    }

    @Test public void foregroundStartsHelperWhenPaired() {
        real(new VdBuiltinUi.Builder().paired(true).build(), GOOD, true);
        assertEquals(1, engine.prepares);
        assertEquals(VdBuiltinActions.Trigger.FOREGROUND, engine.lastTrigger);
        // 整个屏幕时回前台不启动
        tearDown();
        VdBuiltinUi.override = true;
        real(new VdBuiltinUi.Builder().paired(true).build(), GOOD, false);
        assertEquals(0, engine.prepares);
    }

    @Test public void startWhilePreparingWaitsThenContinues() {
        MainActivity a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.PREPARING).build(), GOOD, true);
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        assertEquals("NONE", page(a));
        assertEquals(TV, pages(a).preparingTarget());
        assertTrue(texts(a).contains(CopyVdSetup.VD_HR_CONNECTING_PREP));
        // 就绪：没选过 App → 去选 App，选完接着连这台电视
        set(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).build());
        assertNull(pages(a).preparingTarget());
        assertEquals("APPS", page(a));
        assertEquals(TV, field(pages(a), "next"));
    }

    @Test public void startAfterFailedRetriesOnceThenShowsV49() {
        MainActivity a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.FAILED).build(), GOOD, true);
        int before = engine.prepares;
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        assertEquals(before + 1, engine.prepares);
        assertEquals(VdBuiltinActions.Trigger.START_CAST, engine.lastTrigger);
        assertEquals("NONE", page(a));
        set(new VdBuiltinUi.Builder().paired(true).helper(Helper.PREPARING).attempt(2).build());
        assertEquals("NONE", page(a));
        set(new VdBuiltinUi.Builder().paired(true).helper(Helper.FAILED).build());
        assertEquals("BUILTIN", page(a));
        assertEquals(VdSetupFlow.Flow.FAILED, pages(a).builtin.flow);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HR_FAILED_TITLE));
    }

    @Test public void needWirelessPageClosesWhenReady() {
        VdBuiltinUi.Sys off = new VdBuiltinUi.Sys(true, true, Wd.OFF);
        MainActivity a = real(new VdBuiltinUi.Builder().paired(true).autoOn(false).build(), off, true);
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        assertEquals("BUILTIN", page(a));
        assertEquals(VdSetupFlow.Flow.WIRELESS, pages(a).builtin.flow);
        assertFalse("准备那一步要等无线调试打开后才出现", texts(a).contains(CopyVdSetup.VD_HS4_TITLE));
        pages(a).useEngine(engine, GOOD);
        set(new VdBuiltinUi.Builder().paired(true).helper(Helper.PREPARING).build());
        assertEquals("BUILTIN", page(a));
        assertTrue(texts(a).contains(CopyVdSetup.VD_HS4_WORKING));
        set(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).build());
        // 关页、轻提示，接着开始（没选过 App → 选 App 页）
        assertEquals("APPS", page(a));
        assertEquals(TV, field(pages(a), "next"));
    }

    @Test public void wifiPageSwitchesToWirelessAfterConnecting() {
        VdBuiltinUi.Sys noWifi = new VdBuiltinUi.Sys(false, true, Wd.OFF);
        MainActivity a = real(new VdBuiltinUi.Builder().paired(true).autoOn(false).build(), noWifi, true);
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.WIFI, pages(a).builtin.flow);
        pages(a).useEngine(engine, new VdBuiltinUi.Sys(true, true, Wd.OFF));
        set(engine.state);
        assertEquals(VdSetupFlow.Flow.WIRELESS, pages(a).builtin.flow);
        assertEquals(TV, field(pages(a), "next"));
        // TLS 被拒 → 直接换成重新配对
        set(engine.state.toBuilder().revoked(true).build());
        assertEquals(VdSetupFlow.Flow.REPAIR, pages(a).builtin.flow);
    }

    @Test public void setupStopsOnDonePageThenContinues() {
        VdBuiltinUi.Sys devOff = new VdBuiltinUi.Sys(true, false, Wd.OFF);
        MainActivity a = real(new VdBuiltinUi.Builder().build(), devOff, true);
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.SETUP, pages(a).builtin.flow);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HS1_BODY));
        pages(a).useEngine(engine, GOOD);
        set(new VdBuiltinUi.Builder().pair(Pair.WAITING).build());
        assertTrue(texts(a).contains(CopyVdSetup.VD_HP_WAITING));
        set(new VdBuiltinUi.Builder().paired(true).helper(Helper.PREPARING).build());
        assertTrue(texts(a).contains(CopyVdSetup.VD_HS4_WORKING));
        set(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).build());
        // 首次设置停在「设置好了」，主按钮是「接着投屏」
        assertEquals("BUILTIN", page(a));
        String shown = texts(a);
        assertTrue(shown.contains(CopyVdSetup.VD_HS_OK_CTA_START));
        assertTrue(shown.contains(CopyVdSetup.VD_HC_CARD_TITLE));
        pages(a).builtinDone();
        ShadowLooper.idleMainLooper();
        assertEquals("APPS", page(a));
        assertEquals(TV, field(pages(a), "next"));
    }

    @Test public void retryAndRepairFromFailedStep() {
        MainActivity a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.FAILED).build(), GOOD, true);
        pages(a).start(TV);
        set(new VdBuiltinUi.Builder().paired(true).helper(Helper.PREPARING).build());
        set(new VdBuiltinUi.Builder().paired(true).helper(Helper.FAILED).build());
        assertEquals(VdSetupFlow.Flow.FAILED, pages(a).builtin.flow);
        View repair = find(a.getWindow().getDecorView(), CopyVdSetup.VD_HS4_REPAIR);
        assertNotNull(repair);
        repair.performClick();
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.REPAIR, pages(a).builtin.flow);
        String shown = texts(a);
        assertTrue("回到配对那一步", shown.contains(CopyVdSetup.VD_HS3_BTN));
        assertEquals(TV, field(pages(a), "next"));
        int before = engine.prepares;
        // 再试一次
        tearDown();
        VdBuiltinUi.override = true;
        a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.FAILED).build(), GOOD, true);
        pages(a).start(TV);
        set(new VdBuiltinUi.Builder().paired(true).helper(Helper.PREPARING).build());
        set(new VdBuiltinUi.Builder().paired(true).helper(Helper.FAILED).build());
        before = engine.prepares;
        find(a.getWindow().getDecorView(), CopyVdSetup.VD_HS4_RETRY).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals(before + 1, engine.prepares);
        assertEquals(VdBuiltinActions.Trigger.USER_RETRY, engine.lastTrigger);
    }

    @Test public void manualCodeGoesToEngine() {
        MainActivity a = real(new VdBuiltinUi.Builder().pair(Pair.WAITING).build(), GOOD, true);
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        pages(a).openManual();
        ShadowLooper.idleMainLooper();
        Dialog d = ShadowDialog.getLatestDialog();
        assertTrue(d.isShowing());
        View root = d.getWindow().getDecorView();
        android.widget.EditText code = findEdit(root);
        code.setText("12345");
        find(root, CopyVdSetup.VD_HP_MANUAL_SUBMIT).performClick();
        assertNull("不是 6 位不提交", engine.lastCode);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HP_MANUAL_BAD));
        code.setText("123456");
        find(root, CopyVdSetup.VD_HP_MANUAL_SUBMIT).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals("123456", engine.lastCode);
        assertNull(engine.lastPort);
    }

    @Test public void helperSettingsEntryOpensRepair() {
        MainActivity a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).build(), GOOD, true);
        pages(a).openBuiltinSetup(true);
        ShadowLooper.idleMainLooper();
        assertEquals("BUILTIN", page(a));
        assertEquals(VdSetupFlow.Flow.REPAIR, pages(a).builtin.flow);
        assertTrue("钥匙还在也停在配对那一步", texts(a).contains(CopyVdSetup.VD_HS3_BTN));
        pages(a).close();
        pages(a).openBuiltinSetup(false);
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.SETUP, pages(a).builtin.flow);
    }

    @Test public void pairingNotificationOpensPairStep() {
        MainActivity a = real(new VdBuiltinUi.Builder().pair(Pair.WAITING).build(), GOOD, true);
        assertEquals("NONE", page(a));
        controller.newIntent(new Intent(a, MainActivity.class)
                .putExtra(com.local.mirror.sender.adb.AdbPairingNotifier.EXTRA_OPEN_PAIRING, true));
        ShadowLooper.idleMainLooper();
        assertEquals("BUILTIN", page(a));
        assertEquals(VdSetupFlow.Flow.SETUP, pages(a).builtin.flow);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HP_WAITING));
        // 已经配好的：当作重新配对
        tearDown();
        VdBuiltinUi.override = true;
        a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).pair(Pair.WAITING).build(), GOOD, true);
        controller.newIntent(new Intent(a, MainActivity.class)
                .putExtra(com.local.mirror.sender.adb.AdbPairingNotifier.EXTRA_OPEN_PAIRING, true));
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.REPAIR, pages(a).builtin.flow);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HP_WAITING));
    }

    private void openFromNotif(MainActivity a) {
        controller.newIntent(new Intent(a, MainActivity.class)
                .putExtra(com.local.mirror.sender.adb.AdbPairingNotifier.EXTRA_OPEN_PAIRING, true));
        ShadowLooper.idleMainLooper();
    }

    /** 检视 M3：会话已经结束（N7、N8、N9：配好了）时点通知，按选路走，不落到「重新配对」。 */
    @Test public void pairingNotificationAfterPairingFollowsRoute() {
        // N7：配好了、正在准备 → 首次设置页（第 3 步已打勾，停在第 4 步）
        MainActivity a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.PREPARING).build(), GOOD, true);
        openFromNotif(a);
        assertEquals("BUILTIN", page(a));
        assertEquals(VdSetupFlow.Flow.SETUP, pages(a).builtin.flow);
        assertFalse(pages(a).builtin.repairAgain);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HS4_WORKING));
        // N9：助手没起来 → V49
        tearDown();
        VdBuiltinUi.override = true;
        a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.FAILED).build(), GOOD, true);
        openFromNotif(a);
        assertEquals(VdSetupFlow.Flow.FAILED, pages(a).builtin.flow);
        assertFalse(pages(a).builtin.repairAgain);
        // N8：已就绪 → 留在首页，轻提示
        tearDown();
        VdBuiltinUi.override = true;
        a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).build(), GOOD, true);
        openFromNotif(a);
        assertEquals("NONE", page(a));
        assertTrue(texts(a).contains(CopyVdSetup.VD_HR_SNACK_READY));
        // 已配对、会话出错还开着（重新配对中码错了）→ 照旧当重新配对
        tearDown();
        VdBuiltinUi.override = true;
        a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).pair(Pair.ERR_CODE).build(), GOOD, true);
        openFromNotif(a);
        assertEquals(VdSetupFlow.Flow.REPAIR, pages(a).builtin.flow);
        assertTrue(pages(a).builtin.repairAgain);
    }

    /** 检视 M3「相关」：repairSessionSeen 和 repairAgain 一起存、一起恢复。 */
    @Test public void repairStateSurvivesSaveAndRestore() {
        MainActivity a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).pair(Pair.WAITING).build(), GOOD, true);
        openFromNotif(a);
        assertTrue(pages(a).builtin.repairAgain);
        assertTrue(pages(a).builtin.repairSessionSeen);
        android.os.Bundle out = new android.os.Bundle();
        pages(a).save(out);
        pages(a).builtin.repairSessionSeen = false;
        pages(a).builtin.repairAgain = false;
        pages(a).restore(out);
        assertTrue(pages(a).builtin.repairAgain);
        assertTrue(pages(a).builtin.repairSessionSeen);
        // 恢复后配好了（会话结束、助手不失败）：repairAgain 清掉，不停在 V41
        set(new VdBuiltinUi.Builder().paired(true).helper(Helper.PREPARING).build());
        assertFalse(pages(a).builtin.repairAgain);
    }

    /** 检视 m1：离开内置页时清掉看过的配对结果。 */
    @Test public void leavingBuiltinPageAcknowledgesPairingResult() {
        MainActivity a = real(new VdBuiltinUi.Builder().pair(Pair.ERR_TIMEOUT).build(), GOOD, true);
        openFromNotif(a);
        assertEquals("BUILTIN", page(a));
        assertEquals(0, engine.acks);
        pages(a).close();
        assertEquals(1, engine.acks);
        // 不在内置页时关页不调
        pages(a).close();
        assertEquals(1, engine.acks);
    }

    // ---------------- 集成检视修复（REVIEW-p1-int-flow M2、M5、m6、m10）----------------

    private static VdBuiltinUi.Builder paired() { return new VdBuiltinUi.Builder().paired(true); }

    /** M2：首页「正在准备」以引擎状态为准；引擎空闲时说点开始时会准备。 */
    @Test public void homeSaysPreparingOnlyWhenEngineIs() {
        MainActivity a = real(paired().build(), GOOD, true);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HR_ROW_IDLE));
        assertFalse(texts(a).contains(CopyVdSetup.VD_HR_ROW_PREPARING));
        set(paired().helper(Helper.PREPARING).build());
        a.refreshStatus();
        ShadowLooper.idleMainLooper();
        assertTrue(texts(a).contains(CopyVdSetup.VD_HR_ROW_PREPARING));
    }

    /** M2：读不到无线调试、又连不上：点开始直接进 V50，不在「正在准备」里干等。 */
    @Test public void connectFailedWithUnknownSwitchGoesToV50() {
        VdBuiltinUi.Sys unknown = new VdBuiltinUi.Sys(true, true, Wd.UNKNOWN);
        MainActivity a = real(paired().helper(Helper.FAILED).cause(VdBuiltinUi.Cause.CONNECT_FAILED).build(), unknown,
                true);
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        assertEquals("BUILTIN", page(a));
        assertEquals(VdSetupFlow.Flow.WIRELESS, pages(a).builtin.flow);
        assertEquals(TV, field(pages(a), "next"));
    }

    /** M2：这一轮开始过、引擎又空闲了（没报失败），或者等太久：不再无限等，进页。 */
    @Test public void waitingForHelperHasAnEnd() {
        MainActivity a = real(paired().build(), GOOD, true);
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        assertEquals(TV, pages(a).preparingTarget());
        set(paired().helper(Helper.PREPARING).build());
        assertEquals("NONE", page(a));
        set(paired().build());
        assertEquals("BUILTIN", page(a));
        assertEquals(VdSetupFlow.Flow.FAILED, pages(a).builtin.flow);
        assertNull(pages(a).preparingTarget());
        assertEquals(TV, field(pages(a), "next"));

        tearDown();
        VdBuiltinUi.override = true;
        a = real(paired().build(), GOOD, true);
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        assertEquals("NONE", page(a));
        ShadowLooper.idleMainLooper(VdPages.PREP_WAIT_MS + 1000, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertEquals("BUILTIN", page(a));
        assertEquals(VdSetupFlow.Flow.FAILED, pages(a).builtin.flow);
        assertEquals(TV, field(pages(a), "next"));
    }

    /** M5：第 4 步因为无线调试关着失败，给「打开无线调试」，不说试了 5 次；打开后自动再准备。 */
    @Test public void stepFourFailureFollowsCause() {
        MainActivity a = real(new VdBuiltinUi.Builder().build(), GOOD, true);
        pages(a).openBuiltinSetup(false);
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.SETUP, pages(a).builtin.flow);
        pages(a).useEngine(engine, new VdBuiltinUi.Sys(true, true, Wd.OFF));
        set(paired().helper(Helper.FAILED).cause(VdBuiltinUi.Cause.WIRELESS_OFF).build());
        String shown = texts(a);
        assertTrue(shown.contains(CopyVdSetup.VD_HS4_WD_OFF));
        assertFalse(shown.contains(CopyVdSetup.VD_HS4_FAILED));
        assertNotNull(find(a.getWindow().getDecorView(), Copy.VD_REACT1_BTN));
        assertNull("重新配对没用，不给", find(a.getWindow().getDecorView(), CopyVdSetup.VD_HS4_REPAIR));
        int before = engine.prepares;
        pages(a).useEngine(engine, GOOD);
        set(engine.state);
        assertEquals(before + 1, engine.prepares);
        assertEquals(VdBuiltinActions.Trigger.ENVIRONMENT_CHANGED, engine.lastTrigger);
        set(engine.state);
        assertEquals("同一次失败只自动再来一次", before + 1, engine.prepares);
    }

    /** M5：V50 上第 2 步失败点「重新配对」，换成重新配对页（原来点了没反应）；红字不提「上一步」。 */
    @Test public void repairLinkWorksOnOneStepPages() {
        VdBuiltinUi.Sys off = new VdBuiltinUi.Sys(true, true, Wd.OFF);
        MainActivity a = real(paired().autoOn(false).build(), off, true);
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.WIRELESS, pages(a).builtin.flow);
        pages(a).useEngine(engine, GOOD);
        set(paired().helper(Helper.FAILED).cause(VdBuiltinUi.Cause.OTHER).build());
        assertEquals(VdSetupFlow.Flow.WIRELESS, pages(a).builtin.flow);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HS4_FAILED_ONE));
        find(a.getWindow().getDecorView(), CopyVdSetup.VD_HS4_REPAIR).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.REPAIR, pages(a).builtin.flow);
        String shown = texts(a);
        assertTrue(shown.contains(CopyVdSetup.VD_HS3_BTN));
        // m6：配对没失效，不说「以前的配对失效了」
        assertTrue(shown.contains(CopyVdSetup.VD_HR_REPAIR_LEAD_AGAIN));
        assertFalse(shown.contains(plain(CopyVdSetup.VD_HR_REPAIR_LEAD)));
        assertEquals(TV, field(pages(a), "next"));
    }

    /** m10：从内置页进 V55 再点「重新配对」，保留「接着投屏」。 */
    @Test public void helperSettingsKeepsContinuation() {
        MainActivity a = real(new VdBuiltinUi.Builder().build(), GOOD, true);
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.SETUP, pages(a).builtin.flow);
        assertEquals(TV, field(pages(a), "next"));
        pages(a).openBuiltinSetup(true);
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.REPAIR, pages(a).builtin.flow);
        assertEquals(TV, field(pages(a), "next"));
        // 从首页进来的没有可保留的
        pages(a).close();
        pages(a).openBuiltinSetup(true);
        assertNull(field(pages(a), "next"));
    }

    /** m2：V10 上打开「不让配对过期」后，卡片留着（开关变成开），不因为快照变了整张消失。 */
    @Test public void expireCardStaysAfterTurningOn() {
        MainActivity a = real(new VdBuiltinUi.Builder().build(), GOOD, true);
        pages(a).openBuiltinSetup(false);
        set(paired().helper(Helper.READY).build());
        assertEquals("BUILTIN", page(a));
        assertTrue(texts(a).contains(CopyVdSetup.VD_HC_CARD_TITLE));
        set(paired().helper(Helper.READY).expireOff(true).build());
        assertTrue(texts(a).contains(CopyVdSetup.VD_HC_CARD_TITLE));
        // 进成功页时已经不过期：不显示
        tearDown();
        VdBuiltinUi.override = true;
        a = real(new VdBuiltinUi.Builder().build(), GOOD, true);
        pages(a).openBuiltinSetup(false);
        set(paired().helper(Helper.READY).expireOff(true).build());
        assertEquals("BUILTIN", page(a));
        assertFalse(texts(a).contains(CopyVdSetup.VD_HC_CARD_TITLE));
    }

    @Test public void panelUsesRouteTexts() {
        MainActivity a = real(new VdBuiltinUi.Builder().paired(true).revoked(true).build(), GOOD, true);
        a.showVdOptions();
        ShadowLooper.idleMainLooper();
        String shown = texts(a);
        assertTrue(shown.contains(CopyVdSetup.VD_HR_STATE_REPAIR));
        assertTrue(shown.contains(CopyVdSetup.VD_OPT_APP_DESC_IN));
        assertFalse(shown.contains(Copy.VD_OPT_APP_DESC));
    }

    @Test public void disabledBuiltinKeepsShizukuFlow() {
        VdBuiltinUi.override = false;
        MainActivity a = real(new VdBuiltinUi.Builder().build(), GOOD, true);
        assertEquals(0, engine.prepares);
        a.showVdOptions();
        ShadowLooper.idleMainLooper();
        assertTrue(texts(a).contains(Copy.VD_OPT_APP_DESC));
    }

    private static View find(View v, String text) {
        if (v instanceof TextView && text.contentEquals(((TextView) v).getText())) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = find(g.getChildAt(i), text);
                if (f != null) return f;
            }
        }
        return null;
    }

    private static android.widget.EditText findEdit(View v) {
        if (v instanceof android.widget.EditText) return (android.widget.EditText) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                android.widget.EditText f = findEdit(g.getChildAt(i));
                if (f != null) return f;
            }
        }
        return null;
    }
}
