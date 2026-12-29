package com.jinyule.mirror.sender;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.NoExpiry;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Dialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.jinyule.mirror.sender.VdBuiltinUi.Helper;
import com.jinyule.mirror.sender.VdBuiltinUi.Pair;
import com.jinyule.mirror.sender.vd.VdRoute.Wd;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;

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
        // 搜电视走 HermeticTestApp 装好的 FakeLan（默认谁都搜不到，每个测试前清掉进程级的搜索结果）；
        // 要搜到什么用 FakeLan.get().answer(...)，要在页面打开后送达一轮结果就直接 finishDiscovery(...)。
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
                CopyVdSetup.VD_HP_SKETCH_CAP, CopyVdSetup.VD_HS3_BTN, CopyVdSetup.VD_HP_HELP_TITLE, CopyVdSetup.VD_HS3_NOLOCK,
                CopyVdSetup.VD_HP_QR_NONE + " ·", CopyVdSetup.VD_HP_QR_FIND});
        // 没找到能显示二维码的电视：配对码版下面一行（用户 12-19 拍板 Q4-A）
        m.put("V41/qr_back", new String[] {CopyVdSetup.VD_HS3_TITLE, CopyVdSetup.VD_HS3_BTN, CopyVdSetup.VD_HP_TOQR});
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
        m.put("V46/qr", new String[] {CopyVdSetup.VD_HQ3_TITLE, CopyVdSetup.VD_HQ_NOTIF_PERM, CopyVdSetup.VD_HP_NOTIF_PERM_BTN,
                CopyVdSetup.VD_HQ_BTN});
        m.put("V46/qr_off", new String[] {CopyVdSetup.VD_HQ_NOTIF_OFF, CopyVdSetup.VD_HP_NOTIF_OFF_BTN});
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
        m.put("V52/qr", new String[] {CopyVdSetup.VD_HR_REPAIR_TITLE, CopyVdSetup.VD_HQ3_TITLE, CopyVdSetup.VD_HQ_BTN});
        // DESIGN-qr-pairing §3.9：二维码版
        m.put("V62", new String[] {CopyVdSetup.VD_HQ3_TITLE, CopyVdSetup.VD_HQ3_TIME, plain(CopyVdSetup.VD_HQ3_A),
                plain(CopyVdSetup.VD_HQ3_B), CopyVdSetup.VD_HQ3_C, CopyVdSetup.VD_HQ3_NOLOCK, CopyVdSetup.VD_HQ_SKETCH_CAP,
                "二维码会显示在「示例电视」上", CopyVdSetup.VD_HQ_BTN, CopyVdSetup.VD_HQ_TOCODE, CopyVdSetup.VD_HP_HELP_TITLE});
        m.put("V62/multi", new String[] {CopyVdSetup.VD_HQ_TV_CHANGE});
        m.put("V62/repair", new String[] {CopyVdSetup.VD_HR_REPAIR_TITLE, CopyVdSetup.VD_HQ_BTN});
        m.put("V63", new String[] {"正在让「示例电视」显示二维码…", CopyVdSetup.VD_HQ_TOCODE});
        m.put("V64", new String[] {"「示例电视」上已经显示二维码，还剩 2:41。", CopyVdSetup.VD_HQ_REOPEN, CopyVdSetup.VD_HQ_STOP});
        m.put("V64/locked", new String[] {CopyVdSetup.VD_HQ_WARN_LOCKED, plain(CopyVdSetup.VD_HQ_HELP_STUCK)});
        m.put("V64/foreign", new String[] {"只扫电视上写着来自「" + TestExtras.PHONE_NAME + "」的那一个"});
        m.put("V64/stuck", new String[] {plain(CopyVdSetup.VD_HQ_HELP_STUCK), plain(CopyVdSetup.VD_HQ_HELP_NOENTRY)});
        m.put("V65", new String[] {CopyVdSetup.VD_HQ_WORKING});
        m.put("V66", new String[] {CopyVdSetup.VD_HQ_ERR_TIMEOUT, CopyVdSetup.VD_HQ_AGAIN, CopyVdSetup.VD_HQ_TOCODE_LINK,
                plain(CopyVdSetup.VD_HQ_HELP_PIP)});
        m.put("V66/failed", new String[] {CopyVdSetup.VD_HQ_ERR_FAILED, CopyVdSetup.VD_HQ_AGAIN});
        m.put("V66/hijack", new String[] {plain(CopyVdSetup.VD_HQ_ERR_HIJACK), CopyVdSetup.VD_HQ_AGAIN});
        m.put("V66/tvclosed", new String[] {CopyVdSetup.VD_HQ_ERR_TVCLOSED});
        m.put("V66/nowifi", new String[] {CopyVdSetup.VD_HQ_ERR_NOWIFI, CopyVdSetup.VD_HQ_AGAIN});
        m.put("V66/tvlost", new String[] {Copy.f(CopyVdSetup.VD_HQ_ERR_TVLOST, "示例电视"), CopyVdSetup.VD_HQ_AGAIN});
        m.put("V66/tvoff", new String[] {Copy.f(CopyVdSetup.VD_HQ_ERR_TVOFF, "示例电视"), CopyVdSetup.VD_HQ_TOCODE_BTN,
                CopyVdSetup.VD_HQ_RETRY});
        m.put("V66/tvold", new String[] {Copy.f(CopyVdSetup.VD_HQ_ERR_TVOLD, "示例电视"), CopyVdSetup.VD_HQ_TOCODE_BTN});
        m.put("V66/tvbusy", new String[] {Copy.f(CopyVdSetup.VD_HQ_ERR_TVBUSY, "示例电视"), CopyVdSetup.VD_HQ_RETRY});
        // V67 小窗本身在 QrPairPipActivityTest 里看；这里是小窗后面的设置页
        m.put("V67", new String[] {CopyVdSetup.VD_HQ_REOPEN});
        m.put("V67/full", new String[] {"还剩 5:00"});
        m.put("V67/working", new String[] {CopyVdSetup.VD_HQ_WORKING});
        m.put("V67/done", new String[] {CopyVdSetup.VD_HS4_WORKING});
        m.put("V67/failed", new String[] {CopyVdSetup.VD_HQ_ERR_FAILED});
        m.put("V68", new String[] {CopyVdSetup.VD_HQ_PICK_TITLE, "备用电视", CopyVdSetup.VD_HQ_PICK_NOTE});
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

    @Test public void notificationSketchKeepsEachRoutesCopyAndOneAccessibilityTarget() {
        MainActivity a = launch(fixture("V41", null));
        checkSketch(a, CopyVdSetup.VD_HP_SKETCH_CAP, CopyVdSetup.VD_HP_SKETCH_APP,
                CopyVdSetup.VD_HP_SKETCH_TITLE, CopyVdSetup.VD_HP_SKETCH_BTN, CopyVdSetup.VD_HP_SKETCH_FIELD);
        controller.newIntent(fixture("V34", null));
        ShadowLooper.idleMainLooper();
        checkSketch(a, Copy.VD_SKETCH_CAP, Copy.VD_SKETCH_APP,
                Copy.VD_SKETCH_TITLE, Copy.VD_SKETCH_INPUT, Copy.VD_SKETCH_FIELD);
    }

    private static void checkSketch(MainActivity a, String caption, String... labels) {
        View text = find(a.getWindow().getDecorView(), caption);
        assertNotNull(caption, text);
        ViewGroup box = (ViewGroup) text.getParent();
        assertTrue(box.isScreenReaderFocusable());
        assertEquals(caption, box.getContentDescription().toString());
        for (int i = 0; i < box.getChildCount(); i++) {
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                    box.getChildAt(i).getImportantForAccessibility());
        }
        for (String label : labels) assertNotNull(label, find(box, label));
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

    /** debug 的 {@code debug_repair}：已就绪也能直接进「重新配对」页；release 构建不处理。 */
    @Test public void debugRepairExtraOpensRepairOnlyInDebug() {
        MainActivity a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).build(), GOOD, true);
        a.getApplicationInfo().flags &= ~ApplicationInfo.FLAG_DEBUGGABLE;
        a.onNewIntent(new Intent().putExtra(TestExtras.EXTRA_REPAIR, true));
        ShadowLooper.idleMainLooper();
        assertEquals("NONE", page(a));
        a.getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        a.onNewIntent(new Intent().putExtra(TestExtras.EXTRA_REPAIR, true));
        ShadowLooper.idleMainLooper();
        assertEquals("BUILTIN", page(a));
        assertEquals(VdSetupFlow.Flow.REPAIR, pages(a).builtin.flow);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HR_REPAIR_TITLE));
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

    /** 叫法在后台线程读：先用默认的画，读到后重画成这台手机的（m8）。 */
    @Test public void settingsNamesLoadInBackgroundThenRedraw() throws Exception {
        FakeSettings settings = FakeSettings.install("com.android.settings");
        MainActivity a = real(new VdBuiltinUi.Builder().build(), new VdBuiltinUi.Sys(true, false, Wd.OFF), true);
        pages(a).start(TV);
        for (int i = 0; i < 500 && !texts(a).contains("设置，关于手机，版本号"); i++) {
            Thread.sleep(10);
            ShadowLooper.idleMainLooper();
        }
        assertTrue(texts(a), texts(a).contains("设置，关于手机，版本号"));
        assertTrue(texts(a).contains("打开「开发人员选项」"));
        synchronized (settings.readers) {
            assertFalse(settings.readers.isEmpty());
            assertFalse("不在主线程读", settings.readers.contains(Thread.currentThread()));
        }
    }

    /** 首次设置的「帮你点」卡上先说好：有的手机要自己打开那个开关（M2）。 */
    @Test public void firstSetupCardSaysTheSwitchMayNeedTheUser() {
        MainActivity a = real(new VdBuiltinUi.Builder().build(), new VdBuiltinUi.Sys(true, false, Wd.OFF), true);
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        assertTrue(texts(a).contains(CopyA11y.A11Y_BTN_ENABLE));
        assertTrue(texts(a), texts(a).contains("要你自己打开最上面的开关"));
    }

    /** 能直接帮点的卡：镜投提示了才自己打开，不和镜投抢着拨（m2）。 */
    @Test public void readyCardAsksUserOnlyWhenPrompted() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.WRITE_SECURE_SETTINGS);
        MainActivity a = real(new VdBuiltinUi.Builder().build(), new VdBuiltinUi.Sys(true, false, Wd.OFF), true);
        pages(a).start(TV);
        ShadowLooper.idleMainLooper();
        assertTrue(texts(a).contains(CopyA11y.A11Y_BTN_GO));
        assertTrue(texts(a), texts(a).contains("镜投提示你时再自己打开"));
        assertFalse(texts(a).contains("到那一页请你自己打开"));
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

    @Test public void helperSettingsOpensAboveDonePage() {
        MainActivity a = launch(fixture("V10", null));
        View setup = (View) field(a, "vdOverlay");
        assertNotNull(find(setup, Copy.VD_OK_TITLE));

        click(a, CopyVdHelper.VD_HM_ENTRY);

        View helper = (View) field(a, "vdTop");
        assertNotNull(helper);
        assertTrue(a.root().indexOfChild(setup) < a.root().indexOfChild(helper));
        assertTrue(a.root().indexOfChild(helper) < a.root().indexOfChild((View) field(a, "snackSlot")));
        assertTrue(a.vdHelper().back());
        assertNull(field(a, "vdTop"));
        assertSame(setup, field(a, "vdOverlay"));
    }

    @Test public void qrSettingsUsesDedicatedTask() {
        MainActivity a = real(new VdBuiltinUi.Builder().pair(Pair.QR_WAITING).build(), GOOD, true);
        shadowOf(RuntimeEnvironment.getApplication()).checkActivities(true);
        var pm = shadowOf(a.getPackageManager());
        ComponentName developer = new ComponentName("com.android.settings",
                "com.android.settings.Settings$DevelopmentSettingsActivity");
        pm.addActivityIfNotPresent(developer);
        IntentFilter filter = new IntentFilter(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        filter.addCategory(Intent.CATEGORY_DEFAULT);
        pm.addIntentFilterForActivity(developer, filter);

        pages(a).openQrPip(false);
        shadowOf(a).getNextStartedActivity(); // 先拉起画中画。
        ShadowLooper.idleMainLooper(500, java.util.concurrent.TimeUnit.MILLISECONDS);

        Intent opened = shadowOf(a).getNextStartedActivity();
        assertNotNull(opened);
        assertEquals(new ComponentName(a, QrPairSettingsActivity.class), opened.getComponent());
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, opened.getFlags());
    }

    @Test public void wirelessDebuggingClearsSettingsTaskOnEveryFallback() {
        MainActivity a = real(new VdBuiltinUi.Builder().build(), GOOD, true);
        shadowOf(RuntimeEnvironment.getApplication()).checkActivities(true);
        var pm = shadowOf(a.getPackageManager());
        ComponentName home = new ComponentName("com.android.settings", "com.android.settings.Settings");
        ComponentName development = new ComponentName("com.android.settings", "com.android.settings.DevelopmentSettings");
        ComponentName wireless = new ComponentName("com.android.settings", "com.android.settings.Settings$WirelessDebuggingActivity");

        pm.addActivityIfNotPresent(home);
        IntentFilter settingsFilter = new IntentFilter(Settings.ACTION_SETTINGS);
        settingsFilter.addCategory(Intent.CATEGORY_DEFAULT);
        pm.addIntentFilterForActivity(home, settingsFilter);
        pages(a).wirelessDebugging();
        assertSettingsLaunch(shadowOf(a).getNextStartedActivity(), Settings.ACTION_SETTINGS, null);

        pm.addActivityIfNotPresent(development);
        IntentFilter developmentFilter = new IntentFilter(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        developmentFilter.addCategory(Intent.CATEGORY_DEFAULT);
        pm.addIntentFilterForActivity(development, developmentFilter);
        pages(a).wirelessDebugging();
        Intent developerIntent = shadowOf(a).getNextStartedActivity();
        assertSettingsLaunch(developerIntent, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, null);
        assertEquals("toggle_adb_wireless", developerIntent.getStringExtra(":settings:fragment_args_key"));

        pm.addActivityIfNotPresent(wireless);
        pages(a).wirelessDebugging();
        assertSettingsLaunch(shadowOf(a).getNextStartedActivity(), null, wireless);
    }

    private static void assertSettingsLaunch(Intent intent, String action, ComponentName component) {
        assertNotNull(intent);
        assertEquals(action, intent.getAction());
        assertEquals(component, intent.getComponent());
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK, intent.getFlags());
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

    /** test-hermetic：第 3 步跟着搜到的电视走——搜到支持 pairQr 的电视时是二维码版（V62），写着码会显示在哪台上。 */
    @Test public void step3IsQrVersionWhenQrTvFound() {
        FakeLan.get().answer(new DeviceDiscovery.Found("示例电视", "10.0.0.98", 27183,
                "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab", 1));
        MainActivity a = real(paired().helper(Helper.READY).build(), GOOD, true);
        assertTrue("回前台搜过一轮", FakeLan.get().searches() >= 1);
        pages(a).openBuiltinSetup(true);
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.REPAIR, pages(a).builtin.flow);
        String shown = texts(a);
        assertTrue("二维码版", shown.contains(CopyVdSetup.VD_HQ_BTN));
        assertTrue("码显示在搜到的那台上", shown.contains(Copy.f(CopyVdSetup.VD_HQ_TV, "示例电视-3F2A")));
        assertFalse("不是配对码版", shown.contains(CopyVdSetup.VD_HS3_BTN));
        assertFalse(shown.contains(CopyVdSetup.VD_HP_QR_NONE));
    }

    /** test-hermetic：搜不到电视时，第 3 步是配对码版，下面一行「没找到能显示二维码的电视」。 */
    @Test public void step3IsCodeVersionWithQrNoneWhenNothingFound() {
        checkCodeVersionWithQrNone();
    }

    /** test-hermetic：只搜到不支持 pairQr 的老电视时，同样是配对码版加「没找到能显示二维码的电视」。 */
    @Test public void step3IsCodeVersionWithQrNoneWhenOnlyOldTvFound() {
        FakeLan.get().answer(new DeviceDiscovery.Found("老电视", "10.0.0.97", 27183, null, 0));
        checkCodeVersionWithQrNone();
    }

    private void checkCodeVersionWithQrNone() {
        MainActivity a = real(paired().helper(Helper.READY).build(), GOOD, true);
        assertTrue("搜过，只是没有能显示二维码的", FakeLan.get().searches() >= 1);
        pages(a).openBuiltinSetup(true);
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.REPAIR, pages(a).builtin.flow);
        String shown = texts(a);
        assertTrue("配对码版", shown.contains(CopyVdSetup.VD_HS3_BTN));
        assertTrue(shown.contains(CopyVdSetup.VD_HP_QR_NONE));
        assertFalse(shown.contains(CopyVdSetup.VD_HQ_BTN));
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
                .putExtra(com.jinyule.mirror.sender.adb.AdbPairingNotifier.EXTRA_OPEN_PAIRING, true));
        ShadowLooper.idleMainLooper();
        assertEquals("BUILTIN", page(a));
        assertEquals(VdSetupFlow.Flow.SETUP, pages(a).builtin.flow);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HP_WAITING));
        // 已经配好的：当作重新配对
        tearDown();
        VdBuiltinUi.override = true;
        a = real(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).pair(Pair.WAITING).build(), GOOD, true);
        controller.newIntent(new Intent(a, MainActivity.class)
                .putExtra(com.jinyule.mirror.sender.adb.AdbPairingNotifier.EXTRA_OPEN_PAIRING, true));
        ShadowLooper.idleMainLooper();
        assertEquals(VdSetupFlow.Flow.REPAIR, pages(a).builtin.flow);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HP_WAITING));
    }

    /** 帮你点等不到用户打开开关、超时回来：配对会话还开着，无线调试关着，页面停在「打开无线调试」；打开后接着配对。 */
    @Test public void liveSessionWithWirelessOffShowsWirelessStep() {
        VdBuiltinUi.State waiting = new VdBuiltinUi.Builder().pair(Pair.WAITING).build();
        MainActivity a = real(waiting, new VdBuiltinUi.Sys(true, true, Wd.OFF), true);
        openFromNotif(a);
        assertEquals(VdSetupFlow.Flow.SETUP, pages(a).builtin.flow);
        assertTrue(texts(a).contains(plain(CopyVdSetup.VD_HS2_BODY)));
        assertTrue(texts(a).contains(Copy.VD_REACT1_BTN));
        assertFalse(texts(a).contains(CopyVdSetup.VD_HP_WAITING));
        pages(a).useEngine(engine, GOOD);
        pages(a).refreshBuiltin();
        ShadowLooper.idleMainLooper();
        assertTrue(texts(a).contains(CopyVdSetup.VD_HP_WAITING));
        assertFalse(texts(a).contains(plain(CopyVdSetup.VD_HS2_BODY)));
    }

    private void openFromNotif(MainActivity a) {
        controller.newIntent(new Intent(a, MainActivity.class)
                .putExtra(com.jinyule.mirror.sender.adb.AdbPairingNotifier.EXTRA_OPEN_PAIRING, true));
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
        set(paired().helper(Helper.READY).expiry(NoExpiry.ON_BY_MIRROR, false).build());
        assertTrue(texts(a).contains(CopyVdSetup.VD_HC_CARD_TITLE));
        // 进成功页时已经不过期：不显示
        tearDown();
        VdBuiltinUi.override = true;
        a = real(new VdBuiltinUi.Builder().build(), GOOD, true);
        pages(a).openBuiltinSetup(false);
        set(paired().helper(Helper.READY).expiry(NoExpiry.ON_BY_MIRROR, false).build());
        assertEquals("BUILTIN", page(a));
        assertFalse(texts(a).contains(CopyVdSetup.VD_HC_CARD_TITLE));
        set(paired().helper(Helper.READY).expiry(NoExpiry.OFF, false).build());
        assertTrue(texts(a).contains(CopyVdSetup.VD_HC_CARD_TITLE));
    }

    @Test public void homeChoiceUsesRouteTexts() {
        MainActivity a = real(new VdBuiltinUi.Builder().paired(true).revoked(true).build(), GOOD, true);
        String shown = texts(a);
        assertTrue(shown.contains(CopyVdSetup.VD_HR_STATE_REPAIR));
        assertTrue(shown.contains(CopyHome.HM_APP_FREE));
        assertTrue(shown.contains(CopyHome.HM_APP_LOCK));
    }

    @Test public void disabledBuiltinKeepsShizukuFlow() {
        VdBuiltinUi.override = false;
        MainActivity a = real(new VdBuiltinUi.Builder().build(), GOOD, true);
        assertEquals(0, engine.prepares);
        assertTrue("首页那张卡写的是 Shizuku 那套", texts(a).contains(Copy.VD_ROW_APP_SETUP));
    }

    // ---------------- 第 3 步 · 二维码版（DESIGN-qr-pairing §2.1、§3.1–§3.4；协调者 12-19 裁定）----------------

    private static final java.util.List<VdBuiltinUi.QrTv> TWO_TVS = java.util.Arrays.asList(TestExtras.QR_TV, TestExtras.QR_TV2);

    /** 第 3 步当前（开发者选项、无线调试都好、没配对），能显示二维码的电视按 {@code tvs}。 */
    private MainActivity qrSetup(VdBuiltinUi.State s, VdBuiltinUi.Sys sys, java.util.List<VdBuiltinUi.QrTv> tvs) {
        MainActivity a = real(s, sys, true);
        pages(a).qrTvsOverride = tvs;
        pages(a).openBuiltinSetup(false);
        ShadowLooper.idleMainLooper();
        return a;
    }

    private static void click(MainActivity a, String text) {
        View v = find(a.getWindow().getDecorView(), text);
        assertNotNull("找不到「" + text + "」", v);
        clickable(v).performClick();
        ShadowLooper.idleMainLooper();
    }

    /** 文字本身不可点时点它所在的那一行。 */
    private static View clickable(View v) {
        View at = v;
        while (at != null && !at.isClickable() && at.getParent() instanceof View) at = (View) at.getParent();
        return at != null && at.isClickable() ? at : v;
    }

    private static boolean pipStarted(MainActivity a) {
        Intent i;
        while ((i = org.robolectric.Shadows.shadowOf(a).getNextStartedActivity()) != null) {
            if (i.getComponent() != null && i.getComponent().getClassName().equals(QrPairPipActivity.class.getName())) return true;
        }
        return false;
    }

    /** 点主按钮：开二维码会话（默认第一台）→ V63；电视显示后才进画中画（§3.1 第 2、3 条）。 */
    @Test public void showQrStartsSessionThenPipAfterShown() {
        MainActivity a = qrSetup(new VdBuiltinUi.Builder().build(), GOOD, TWO_TVS);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HQ3_TITLE));
        click(a, CopyVdSetup.VD_HQ_BTN);
        assertEquals(1, engine.qrStarts);
        assertEquals(TestExtras.QR_TV, engine.lastQrTv);
        assertEquals(0, engine.starts);
        set(new VdBuiltinUi.Builder().pair(Pair.TV_PENDING).qrTv("示例电视").build());
        assertTrue(texts(a).contains("正在让「示例电视」显示二维码…"));
        assertFalse("电视还没显示，不进小窗", pipStarted(a));
        set(new VdBuiltinUi.Builder().pair(Pair.QR_WAITING).qrTv("示例电视")
                .qrDeadline(android.os.SystemClock.elapsedRealtime() + 300_000).build());
        assertTrue(pipStarted(a));
        assertTrue(texts(a).contains("还剩 5:00"));
    }

    /** 电视没显示成（连不上）：不进小窗，主按钮是「用配对码配对」，次要「再试一次」（§3.2 主次规则）。 */
    @Test public void unusableTvMakesCodeThePrimary() {
        MainActivity a = qrSetup(new VdBuiltinUi.Builder().build(), GOOD, TWO_TVS);
        click(a, CopyVdSetup.VD_HQ_BTN);
        set(new VdBuiltinUi.Builder().pair(Pair.ERR_QR_TVOFF).qrTv("示例电视").build());
        assertFalse(pipStarted(a));
        click(a, CopyVdSetup.VD_HQ_TOCODE_BTN);
        assertEquals(1, engine.toCode);
        click(a, CopyVdSetup.VD_HQ_RETRY);
        assertEquals(2, engine.qrStarts);
        assertEquals("再试一次用同一台", TestExtras.QR_TV, engine.lastQrTv);
    }

    /** V68：换一台 → 面板里点「备用电视」→ 再点主按钮显示在它上面。 */
    @Test public void pickAnotherTv() {
        MainActivity a = qrSetup(new VdBuiltinUi.Builder().build(), GOOD, TWO_TVS);
        click(a, CopyVdSetup.VD_HQ_TV_CHANGE);
        Dialog d = ShadowDialog.getLatestDialog();
        assertTrue(d.isShowing());
        clickable(find(d.getWindow().getDecorView(), "备用电视")).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals("只选中，不立即显示", 0, engine.qrStarts);
        assertTrue(texts(a).contains("二维码会显示在「备用电视」上"));
        click(a, CopyVdSetup.VD_HQ_BTN);
        assertEquals(TestExtras.QR_TV2, engine.lastQrTv);
    }

    /** 只有一台时没有「换一台」。 */
    @Test public void singleTvHasNoChangeLink() {
        MainActivity a = qrSetup(new VdBuiltinUi.Builder().build(), GOOD, java.util.Collections.singletonList(TestExtras.QR_TV));
        assertFalse(texts(a).contains(CopyVdSetup.VD_HQ_TV_CHANGE));
    }

    /** 「电视不在旁边？用配对码」只换页面、不开会话；V41 qr_back 的链接换回二维码版（§2.1）。 */
    @Test public void fallbackLinkSwitchesVariantWithoutSession() {
        MainActivity a = qrSetup(new VdBuiltinUi.Builder().build(), GOOD, TWO_TVS);
        click(a, CopyVdSetup.VD_HQ_TOCODE);
        String t = texts(a);
        assertTrue(t.contains(CopyVdSetup.VD_HS3_TITLE));
        assertTrue(t.contains(CopyVdSetup.VD_HP_TOQR));
        assertFalse(t.contains(CopyVdSetup.VD_HP_QR_NONE));
        assertEquals(0, engine.starts + engine.qrStarts + engine.toCode);
        click(a, CopyVdSetup.VD_HP_TOQR);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HQ_BTN));
        // 关页重进重新判断
        click(a, CopyVdSetup.VD_HQ_TOCODE);
        pages(a).close();
        pages(a).openBuiltinSetup(false);
        ShadowLooper.idleMainLooper();
        assertTrue(texts(a).contains(CopyVdSetup.VD_HQ_BTN));
    }

    /** 用户 12-19 拍板 Q4-A：没找到能显示二维码的电视 → 配对码版 + 一行「没找到… · 找电视」；找到了换成二维码版。 */
    @Test public void noQrTvShowsCodeWithFindLink() {
        MainActivity a = qrSetup(new VdBuiltinUi.Builder().build(), GOOD, java.util.Collections.emptyList());
        String t = texts(a);
        assertTrue(t.contains(CopyVdSetup.VD_HS3_BTN));
        assertTrue(t.contains(CopyVdSetup.VD_HP_QR_NONE + " ·"));
        assertFalse(t.contains(CopyVdSetup.VD_HQ_BTN));
        click(a, CopyVdSetup.VD_HP_QR_FIND);
        assertTrue("还是没找到：原样不动", texts(a).contains(CopyVdSetup.VD_HS3_BTN));
        pages(a).qrTvsOverride = TWO_TVS;
        click(a, CopyVdSetup.VD_HP_QR_FIND);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HQ_BTN));
        // 括号那句挪进「遇到问题？」（协调者 12-19 裁定 2）
        pages(a).qrTvsOverride = java.util.Collections.emptyList();
        pages(a).refreshBuiltin();
        ShadowLooper.idleMainLooper();
        click(a, CopyVdSetup.VD_HP_HELP_TITLE);
        assertTrue(texts(a).contains(plain(CopyVdSetup.VD_HP_HELP_QR_NONE)));
    }

    private static final DeviceDiscovery.Found QR_FOUND = new DeviceDiscovery.Found(TV.name, TV.host, TV.port, null, 1);

    @Test public void discoverySwitchesUntouchedPairStepToQr() {
        MainActivity a = real(new VdBuiltinUi.Builder().build(), GOOD, true);
        pages(a).openBuiltinSetup(false);
        assertTrue(texts(a).contains(CopyVdSetup.VD_HS3_BTN));

        a.finishDiscovery(List.of(new DeviceDiscovery.Found(TV.name, TV.host, TV.port, null)));
        assertFalse(texts(a).contains(CopyVdSetup.VD_HQ_BTN));
        a.finishDiscovery(List.of(QR_FOUND));

        assertTrue(texts(a).contains(CopyVdSetup.VD_HQ_BTN));
        assertFalse(texts(a).contains(CopyVdSetup.VD_HS3_BTN));
        assertEquals(0, engine.starts + engine.qrStarts);
    }

    @Test public void discoveryKeepsCodeStepAfterStartWhileSessionIsPending() {
        MainActivity a = real(new VdBuiltinUi.Builder().build(), GOOD, true);
        pages(a).openBuiltinSetup(false);
        click(a, CopyVdSetup.VD_HS3_BTN);
        assertEquals(1, engine.starts);
        assertEquals(Pair.NONE, engine.state().pair);
        View setup = (View) field(a, "vdOverlay");

        a.finishDiscovery(List.of(QR_FOUND));

        assertSame(setup, field(a, "vdOverlay"));
        assertTrue(texts(a).contains(CopyVdSetup.VD_HS3_BTN));
        assertFalse(texts(a).contains(CopyVdSetup.VD_HQ_BTN));
    }

    /** 走查 #11（第 25 轮）：往下翻后点「遇到问题？」展开，整页重画但停在原处，不跳回顶部。 */
    @Test public void helpExpandKeepsScrollPosition() {
        MainActivity a = real(new VdBuiltinUi.Builder().build(), GOOD, true);
        pages(a).openBuiltinSetup(false);
        ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS);
        android.widget.ScrollView before = scrollOf((View) field(a, "vdOverlay"));
        assertNotNull(before);
        int max = before.getChildAt(0).getHeight() - before.getHeight();
        assertTrue("页面要比屏幕长：" + max + " " + before.getHeight() + " " + before.getChildAt(0).getHeight()
                + " " + before.isLaidOut(), max > 50);
        before.scrollTo(0, max);
        int y = before.getScrollY();
        assertTrue(y > 0);
        click(a, CopyVdSetup.VD_HP_HELP_TITLE);
        ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS);
        android.widget.ScrollView after = scrollOf((View) field(a, "vdOverlay"));
        assertNotSame("展开时整页重画", before, after);
        assertTrue(texts(a).contains(plain(CopyVdSetup.VD_HP_HELP_MANUAL)));
        assertEquals(y, after.getScrollY());
    }

    private static android.widget.ScrollView scrollOf(View v) {
        if (v instanceof android.widget.ScrollView) return (android.widget.ScrollView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                android.widget.ScrollView s = scrollOf(g.getChildAt(i));
                if (s != null) return s;
            }
        }
        return null;
    }

    @Test public void discoveryKeepsCodeStepWhileTypingManually() {
        MainActivity a = real(new VdBuiltinUi.Builder().build(), GOOD, true);
        pages(a).openBuiltinSetup(false);
        click(a, CopyVdSetup.VD_HP_HELP_TITLE);
        click(a, CopyVdSetup.VD_HP_MANUAL_LINK);
        Dialog dialog = ShadowDialog.getLatestDialog();
        android.widget.EditText code = findEdit(dialog.getWindow().getDecorView());
        code.setText("12");
        View setup = (View) field(a, "vdOverlay");

        a.finishDiscovery(List.of(QR_FOUND));

        assertSame(setup, field(a, "vdOverlay"));
        assertTrue(dialog.isShowing());
        assertEquals("12", code.getText().toString());
        assertTrue(texts(a).contains(CopyVdSetup.VD_HS3_BTN));
        assertFalse(texts(a).contains(CopyVdSetup.VD_HQ_BTN));
        dialog.dismiss();
    }

    @Test public void qrCountdownIsQuietAndStopsAfterLeavingThePage() {
        VdBuiltinUi.State waiting = new VdBuiltinUi.Builder().pair(Pair.QR_WAITING).qrTv("示例电视")
                .qrDeadline(android.os.SystemClock.elapsedRealtime() + 161_000).build();
        MainActivity a = qrSetup(waiting, GOOD, TWO_TVS);
        View root = a.getWindow().getDecorView();
        TextView label = (TextView) find(root, VdSetupFlow.qrStatus(Pair.QR_WAITING, "示例电视", "2:41"));
        assertNotNull(label);
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_NONE, ((View) label.getParent()).getAccessibilityLiveRegion());
        ShadowLooper.idleMainLooper(1100, java.util.concurrent.TimeUnit.MILLISECONDS);
        // 系统设置名称可能异步返回，导致整页重绘。检查当前可见的标签。
        label = (TextView) find(root, VdSetupFlow.qrStatus(Pair.QR_WAITING, "示例电视", "2:40"));
        assertNotNull(texts(a), label);

        set(new VdBuiltinUi.Builder().pair(Pair.WAITING).build());
        View code = find(root, CopyVdSetup.VD_HP_WAITING);
        assertNotNull(code);
        assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, ((View) code.getParent()).getAccessibilityLiveRegion());
        assertFalse(label.isAttachedToWindow());
        ShadowLooper.idleMainLooper(2, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(VdSetupFlow.qrStatus(Pair.QR_WAITING, "示例电视", "2:40"), label.getText().toString());
    }

    /** V64：「回去扫码」不换新码（只进小窗）；「改用配对码」交给引擎（撤码、开配对码会话）。 */
    @Test public void waitingReopenAndSwitch() {
        VdBuiltinUi.State waiting = new VdBuiltinUi.Builder().pair(Pair.QR_WAITING).qrTv("示例电视")
                .qrDeadline(android.os.SystemClock.elapsedRealtime() + 161_000).build();
        MainActivity a = qrSetup(waiting, GOOD, TWO_TVS);
        click(a, CopyVdSetup.VD_HQ_REOPEN);
        assertTrue(pipStarted(a));
        assertEquals(0, engine.qrStarts);
        click(a, CopyVdSetup.VD_HQ_STOP);
        assertEquals(1, engine.toCode);
    }

    /** 协调者 12-19 裁定 5：二维码会话中点返回 = 取消（电视撤码、撤通知）；配对码会话返回不取消。 */
    @Test public void backCancelsOnlyQrSession() {
        MainActivity a = qrSetup(new VdBuiltinUi.Builder().pair(Pair.QR_WAITING).qrTv("示例电视").build(), GOOD, TWO_TVS);
        assertTrue(pages(a).back());
        assertEquals(1, engine.cancels);
        tearDown();
        VdBuiltinUi.override = true;
        controller = null;
        a = qrSetup(new VdBuiltinUi.Builder().pair(Pair.WAITING).build(), GOOD, TWO_TVS);
        pages(a).back();
        assertEquals(0, engine.cancels);
    }

    /** V66 nowifi：没 Wi‑Fi 时「再显示一次」不可点。 */
    @Test public void againNeedsWifi() {
        MainActivity a = qrSetup(new VdBuiltinUi.Builder().pair(Pair.ERR_QR_NOWIFI).qrTv("示例电视").build(),
                new VdBuiltinUi.Sys(false, true, Wd.ON), TWO_TVS);
        click(a, CopyVdSetup.VD_HQ_AGAIN);
        assertEquals(0, engine.qrStarts);
    }

    /** 会话开着时跟着会话的模式：二维码会话中电视从名单里消失也还是二维码版（§2.1）。 */
    @Test public void openSessionKeepsVariant() {
        MainActivity a = qrSetup(new VdBuiltinUi.Builder().pair(Pair.QR_WORKING).qrTv("示例电视").build(), GOOD,
                java.util.Collections.emptyList());
        String t = texts(a);
        assertTrue(t.contains(CopyVdSetup.VD_HQ_WORKING));
        assertFalse(t.contains(CopyVdSetup.VD_HP_QR_NONE));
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
