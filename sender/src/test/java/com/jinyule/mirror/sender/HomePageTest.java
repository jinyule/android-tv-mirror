package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.graphics.Rect;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.sender.VdBuiltinUi.Helper;
import com.jinyule.mirror.sender.vd.VdRoute.Wd;

import org.junit.After;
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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 首页：两种投法、第一次投整个屏幕前的提醒、给电视起名、找不到电视。真 MainActivity，电视由 {@link FakeLan} 给。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class HomePageTest {
    private static final String ID = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";
    private static final String ID2 = "b7c10000-0000-4000-8000-000000000002";
    private static final DeviceDiscovery.Found TV = new DeviceDiscovery.Found("示例电视", "10.0.0.11", 27183, ID);
    private static final DeviceDiscovery.Found TV2 = new DeviceDiscovery.Found("示例电视", "10.0.0.12", 27183, ID2);
    private static final VdUi.App APP = new VdUi.App("com.example.video", "示例视频");

    private ActivityController<MainActivity> controller;

    @After public void tearDown() {
        VdBuiltinUi.override = null;
        if (controller != null) controller.pause().stop().destroy();
        ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
    }

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    /** 助手就绪的内置路径，按 {@code sdk} 这个系统版本。 */
    private MainActivity launch(int sdk) {
        return launch(sdk, new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).build(), new Intent(), null);
    }

    private MainActivity launch(int sdk, VdBuiltinUi.State state, Intent intent, Bundle saved) {
        VdBuiltinUi.override = sdk >= 31;
        controller = Robolectric.buildActivity(MainActivity.class, intent);
        MainActivity a = controller.get();
        a.getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.create(saved);
        pages(a).sdkOverride = sdk;
        pages(a).useEngine(new VdBuiltinUi.Fake(state), new VdBuiltinUi.Sys(true, true, Wd.ON));
        controller.start().resume().visible();
        ShadowLooper.idleMainLooper();
        return a;
    }

    private static VdPages pages(MainActivity a) {
        return ReflectionHelpers.getField(a, "vdPages");
    }

    private static View choice(MainActivity a) {
        return ReflectionHelpers.getField(a, "vdChoice");
    }

    private static View home(MainActivity a) {
        return a.getWindow().getDecorView();
    }

    /** 正在显示的面板（没有为 null）。 */
    private static View sheet() {
        Dialog open = null;
        for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) open = d;
        return open == null ? null : open.getWindow().getDecorView();
    }

    /** 看得到的全部文字，一行一个（去掉不断行用的零宽字符）。 */
    private static String texts(View v) {
        StringBuilder out = new StringBuilder();
        collect(v, out);
        return out.toString();
    }

    private static String plain(CharSequence s) {
        return s.toString().replaceAll("[\u2060\u200b]", "").replace((char) 0xa0, (char) 0x20);
    }

    private static void collect(View v, StringBuilder out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof TextView) out.append(plain(((TextView) v).getText())).append('\n');
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) collect(((ViewGroup) v).getChildAt(i), out);
        }
    }

    private static boolean shows(View v, String text) {
        return texts(v).contains(plain(text));
    }

    /** 文字或读屏说明等于 {@code text} 的第一个视图。 */
    private static View find(View v, String text) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (v instanceof TextView && plain(((TextView) v).getText()).equals(plain(text))
                || text.contentEquals(String.valueOf(v.getContentDescription()))) return v;
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) {
                View f = find(((ViewGroup) v).getChildAt(i), text);
                if (f != null) return f;
            }
        }
        return null;
    }

    private static void click(View in, String text) {
        assertNotNull(in);
        View v = find(in, text);
        assertNotNull("找不到「" + text + "」：\n" + texts(in), v);
        while (!v.isClickable()) v = (View) v.getParent();
        v.performClick();
        ShadowLooper.idleMainLooper();
    }

    private static String startedAction(MainActivity a) {
        Intent i = shadowOf(a).getNextStartedActivity();
        return i == null ? null : i.getAction();
    }

    /** 点主按钮「开始投屏 · 电视名」。 */
    private static void start(MainActivity a) {
        View primary = ReflectionHelpers.getField(a, "primary");
        assertTrue(texts(primary), shows(primary, Copy.P_CTA_START));
        primary.performClick();
        ShadowLooper.idleMainLooper();
    }

    /** 选过这个 App（手机上装着）。 */
    private static void chooseApp() {
        var pm = shadowOf(ctx().getPackageManager());
        PackageInfo info = new PackageInfo();
        info.packageName = APP.pkg;
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = APP.pkg;
        info.applicationInfo.nonLocalizedLabel = APP.label;
        pm.installPackage(info);
        ComponentName main = new ComponentName(APP.pkg, APP.pkg + ".MainActivity");
        pm.addActivityIfNotPresent(main);
        IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
        filter.addCategory(Intent.CATEGORY_LAUNCHER);
        pm.addIntentFilterForActivity(main, filter);
        VdUi.chooseApp(ctx(), APP);
    }

    /** 正在等系统录屏询问 / 权限询问，即真的开始了。 */
    private static boolean starting(MainActivity a) {
        return ReflectionHelpers.getField(a, "pendingHost") != null;
    }

    // ---------------- 两种投法 ----------------

    @Test public void bothWaysAreOnHomeAndSwitchInPlace() {
        chooseApp();
        VdUi.setSingle(ctx(), false);
        MainActivity a = launch(36);
        assertTrue(shows(choice(a), CopyHome.HM_SCREEN_ALL));
        assertTrue(shows(choice(a), CopyHome.HM_SCREEN_COST));
        assertTrue(shows(choice(a), Copy.f(CopyHome.HM_APP_LAST, APP.label)));
        click(choice(a), Copy.VD_OPT_APP);
        assertTrue(VdUi.single(ctx()));
        assertNull("直接选上，不弹面板", sheet());
        assertTrue(shows(choice(a), Copy.f(CopyHome.HM_APP_PICKED, APP.label)));
        click(choice(a), CopyHome.HM_SCREEN);
        assertFalse(VdUi.single(ctx()));
    }

    /** 「锁屏不断」只在安卓 13 及以上写；做不到单独投的安卓 10 一条好处都不写，也点不动。 */
    @Test public void benefitsMatchWhatThePhoneCanDo() {
        String shown = texts(choice(launch(33)));
        assertTrue(shown.contains(CopyHome.HM_APP_FREE));
        assertTrue(shown.contains(CopyHome.HM_APP_LOCK));
        assertTrue(shown.contains(CopyHome.HM_APP_PRIVATE));
    }

    @Test public void android12HasNoLockBenefit() {
        String shown = texts(choice(launch(32)));
        assertTrue(shown.contains(CopyHome.HM_APP_FREE));
        assertFalse(shown.contains(CopyHome.HM_APP_LOCK));
        assertTrue(shown.contains(CopyHome.HM_APP_PRIVATE));
    }

    @Test public void android10ShowsReasonOnly() {
        MainActivity a = launch(29);
        String shown = texts(choice(a));
        assertTrue(shown.contains(CopyHome.HM_SCREEN_ALL));
        assertTrue(shown, shown.contains(plain(Copy.f(Copy.VD_STATE_OLD, 10))));
        for (String s : new String[] {CopyHome.HM_APP_FREE, CopyHome.HM_APP_LOCK, CopyHome.HM_APP_PRIVATE}) {
            assertFalse(s, shown.contains(s));
        }
        View card = find(choice(a), Copy.VD_OPT_APP);
        while (card.isEnabled()) card = (View) card.getParent();
        assertFalse(card.isClickable());
    }

    /** 没设置过：选着整个屏幕也写「第一次要设置」；点了进设置，没做完之前投法不变。 */
    @Test public void needsSetupSaysSoAndOpensSetup() {
        MainActivity a = launch(36, new VdBuiltinUi.Builder().build(), new Intent(), null);
        assertTrue(shows(choice(a), CopyVdSetup.VD_ROW_APP_SETUP_IN));
        click(choice(a), Copy.VD_OPT_APP);
        assertEquals("BUILTIN", ReflectionHelpers.getField(pages(a), "page").toString());
        assertFalse(VdUi.single(ctx()));
    }

    /** 还没设置也能从使用提示回到首页「投什么」，不再弹一个一样的面板。 */
    @Test @Config(qualifiers = "w384dp-h560dp-xxhdpi") public void showOptionsRevealsHomeInsteadOfSheet() {
        MainActivity a = launch(31, new VdBuiltinUi.Builder().build(), new Intent(), null);
        checkHelpRevealsChoice(a, CopyVdSetup.VD_HELP_TIP_IN);
    }

    private static void checkHelpRevealsChoice(MainActivity a, String tip) {
        View options = choice(a);
        Rect visible = new Rect();
        assertTrue(options.getHeight() > 0);
        assertFalse("前提：「投什么」在屏幕外", options.getLocalVisibleRect(visible));
        click(home(a), Copy.P_HELP);
        assertTrue(shows(sheet(), tip));
        click(sheet(), Copy.VD_HELP_TIP_TITLE);
        assertNull(sheet());
        // Robolectric 不自动绘制滚动帧，推进虚拟时间后取出平滑滚动的结果。
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS);
        ScrollView scroll = ReflectionHelpers.getField(a, "scroll");
        scroll.computeScroll();
        assertTrue("应滚到「投什么」", options.getLocalVisibleRect(visible));
        assertEquals(options.getHeight(), visible.height());
    }

    /** 假的投屏会话：正在连示例电视。 */
    private static void casting() {
        MirrorSession.Env env = (MirrorSession.Env) java.lang.reflect.Proxy.newProxyInstance(
                HomePageTest.class.getClassLoader(), new Class<?>[] {MirrorSession.Env.class},
                (p, m, args) -> m.getReturnType() == long.class ? 0L : m.getReturnType() == int.class ? 0
                        : m.getReturnType() == boolean.class ? false : null);
        ReflectionHelpers.setStaticField(MirrorService.class, "session", new MirrorSession(env,
                Target.of(TV.name, TV.host, TV.port), Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080, true, null));
    }

    private static View helpWithoutSingleApp(MainActivity a) {
        click(home(a), Copy.P_HELP);
        View help = sheet();
        assertNotNull(help);
        assertTrue(shows(help, Copy.P_HELP_LOCK));
        assertTrue(shows(help, Copy.P_HELP_LOCK_SUB));
        assertTrue(shows(help, Copy.P_HELP_NOTIF));
        assertTrue(shows(help, Copy.P_HELP_PROTECTED));
        assertTrue(shows(help, Copy.P_HELP_BOOT));
        assertFalse(shows(help, Copy.VD_HELP_TIP_TITLE));
        assertFalse(shows(help, Copy.VD_OPT_APP));
        return help;
    }

    @Test @Config(sdk = 29) public void android10HelpSkipsSingleAppTip() {
        MainActivity a = launch(29, new VdBuiltinUi.Builder().build(), new Intent(), null);
        View help = helpWithoutSingleApp(a);
        click(help, Copy.P_HELP_SEARCH);
        assertTrue(shows(sheet(), CopyHome.HM_FIND_STEP1));
    }

    @Test public void helpSkipsSingleAppTipWhenWirelessDebuggingIsUnavailable() {
        MainActivity a = launch(36, new VdBuiltinUi.Builder().noWd(true).build(), new Intent(), null);
        helpWithoutSingleApp(a);
    }

    @Test @Config(sdk = 30, qualifiers = "w384dp-h560dp-xxhdpi") public void android11HelpStillExplainsShizuku() {
        MainActivity a = launch(30, new VdBuiltinUi.Builder().build(), new Intent(), null);
        checkHelpRevealsChoice(a, Copy.VD_HELP_TIP);
    }

    /** 投屏中若仍能单独投，点提示会弹投法面板；打开提示后能力失效时只能关掉提示。 */
    @Test public void helpRechecksSingleAppBeforeOpeningOptions() {
        casting();
        MainActivity a = launch(36);
        click(home(a), Copy.P_HELP);
        helper(a, new VdBuiltinUi.Builder().noWd(true));
        click(sheet(), Copy.VD_HELP_TIP_TITLE);
        assertNull(sheet());
    }

    /** 投屏中首页没有「投什么」这一块，面板是唯一入口；使用提示里的入口也先关提示再弹它。 */
    @Test public void whileCastingOptionsOpenAsSheet() {
        casting();
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        assertEquals(View.GONE, choice(a).getVisibility());
        a.showVdOptions();
        ShadowLooper.idleMainLooper();
        assertNotNull(sheet());
        assertTrue(texts(sheet()), shows(sheet(), Copy.VD_SHEET_DESC_LIVE));
        ShadowDialog.getLatestDialog().dismiss();
        ShadowLooper.idleMainLooper();
        click(home(a), Copy.P_HELP);
        assertTrue(shows(sheet(), CopyVdSetup.VD_HELP_TIP_IN));
        click(sheet(), Copy.VD_HELP_TIP_TITLE);
        assertTrue(texts(sheet()), shows(sheet(), Copy.VD_SHEET_DESC_LIVE));
    }

    /** 选着只投一个 App，可是这台手机没有无线调试：点开始不能没反应。 */
    @Test public void startSaysWhenThisPhoneCannotDoSingleApp() {
        chooseApp();
        FakeLan.get().answer(TV);
        MainActivity a = launch(36, new VdBuiltinUi.Builder().noWd(true).build(), new Intent(), null);
        assertTrue("主按钮上面那行也照实说", shows(home(a), CopyVdSetup.VD_HR_DOCK_NOWD));
        assertFalse(shows(home(a), Copy.VD_DOCK_PRE));
        start(a);
        assertFalse(starting(a));
        assertTrue(texts(home(a)), shows(home(a), CopyHome.HM_APP_CANT));
    }

    // ---------------- 第一次投整个屏幕前的提醒 ----------------

    @Test public void firstScreenCastRemindsOnce() {
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        start(a);
        assertTrue(shows(sheet(), CopyHome.HM_REMIND_TITLE));
        assertFalse("没点继续之前不开始", starting(a));
        click(sheet(), CopyHome.HM_REMIND_GO);
        assertNull(sheet());
        assertTrue(starting(a));
        assertFalse(ScreenCastReminder.needed(ctx()));
    }

    @Test public void backFromReminderNeitherStartsNorCounts() {
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        start(a);
        ShadowDialog.getLatestDialog().cancel();
        ShadowLooper.idleMainLooper();
        assertFalse(starting(a));
        assertTrue(ScreenCastReminder.needed(ctx()));
        start(a);
        assertTrue("下次还提醒", shows(sheet(), CopyHome.HM_REMIND_TITLE));
    }

    @Test public void noReminderAfterSeen() {
        ScreenCastReminder.markSeen(ctx());
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        start(a);
        assertNull(sheet());
        assertTrue(starting(a));
    }

    @Test public void singleAppNeverReminds() {
        chooseApp();
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        start(a);
        assertTrue(sheet() == null || !shows(sheet(), CopyHome.HM_REMIND_TITLE));
        assertTrue(ScreenCastReminder.needed(ctx()));
    }

    /** 「改用只投一个 App」：选过 App、助手就绪 → 直接投那个 App。 */
    @Test public void reminderCanSwitchToSingle() {
        chooseApp();
        VdUi.setSingle(ctx(), false);
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        start(a);
        click(sheet(), CopyHome.HM_REMIND_APP);
        assertTrue(VdUi.single(ctx()));
        assertTrue(starting(a));
        VdUi.App pending = ReflectionHelpers.getField(a, "pendingVdApp");
        assertEquals(APP.pkg, pending.pkg);
        assertFalse(ScreenCastReminder.needed(ctx()));
    }

    private static VdBuiltinUi.Builder paired() {
        return new VdBuiltinUi.Builder().paired(true);
    }

    /** 助手的状态变了。 */
    private static void helper(MainActivity a, VdBuiltinUi.Builder state) {
        ((VdBuiltinUi.Fake) pages(a).engine()).set(state.build());
        ShadowLooper.idleMainLooper();
    }

    /** 从提醒里「改用」，助手还没准备好。 */
    private MainActivity switchWhilePreparing() {
        chooseApp();
        VdUi.setSingle(ctx(), false);
        FakeLan.get().answer(TV);
        MainActivity a = launch(36, paired().helper(Helper.PREPARING).build(), new Intent(), null);
        start(a);
        click(sheet(), CopyHome.HM_REMIND_APP);
        assertFalse("准备好之前不记投法", VdUi.single(ctx()));
        assertTrue(texts(home(a)), shows(home(a), CopyVdSetup.VD_HR_CONNECTING_PREP));
        return a;
    }

    @Test public void switchedMethodIsSavedOnlyWhenHelperIsReady() {
        MainActivity a = switchWhilePreparing();
        start(a); // 等的时候又点一次开始：还是等着投那个 App，不能变成投整个屏幕
        assertFalse(starting(a));
        helper(a, paired().helper(Helper.READY));
        assertTrue(starting(a));
        assertEquals(APP.pkg, ((VdUi.App) ReflectionHelpers.getField(a, "pendingVdApp")).pkg);
        assertTrue(VdUi.single(ctx()));
    }

    @Test public void switchedMethodIsNotSavedWhenHelperFails() {
        MainActivity a = switchWhilePreparing();
        helper(a, paired().helper(Helper.FAILED));
        assertEquals("BUILTIN", ReflectionHelpers.getField(pages(a), "page").toString());
        a.onBackPressed();
        ShadowLooper.idleMainLooper();
        assertFalse(VdUi.single(ctx()));
        assertFalse(starting(a));
    }

    /** 失败后在那一页上弄好了：接着投那个 App，这时才记下。 */
    @Test public void switchedMethodIsSavedAfterRecovery() {
        MainActivity a = switchWhilePreparing();
        helper(a, paired().helper(Helper.FAILED));
        helper(a, paired().helper(Helper.READY));
        assertTrue(starting(a));
        assertTrue(VdUi.single(ctx()));
    }

    /** 等的时候点了「整个屏幕」：不等了，准备好也不自己开始。 */
    @Test public void choosingScreenStopsWaitingForHelper() {
        MainActivity a = switchWhilePreparing();
        click(choice(a), CopyHome.HM_SCREEN);
        assertFalse(shows(home(a), CopyVdSetup.VD_HR_CONNECTING_PREP));
        helper(a, paired().helper(Helper.READY));
        assertFalse(starting(a));
        assertFalse(VdUi.single(ctx()));
    }

    /** 还没选过 App：先去选，选之前投法不变。 */
    @Test public void reminderSwitchWithoutAppOpensPicker() {
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        start(a);
        click(sheet(), CopyHome.HM_REMIND_APP);
        assertEquals("APPS", ReflectionHelpers.getField(pages(a), "page").toString());
        assertFalse(starting(a));
    }

    @Test public void reminderOnOldPhoneHasNoSwitch() {
        FakeLan.get().answer(TV);
        MainActivity a = launch(29);
        start(a);
        assertFalse(shows(sheet(), "只投一个 App"));
        assertNotNull(find(sheet(), CopyHome.HM_REMIND_GO));
    }

    /** 联调脚本自动开始时不弹（没人点）。 */
    @Test public void autostartSkipsReminder() {
        DeviceHistory.remember(ctx(), "示例电视", "10.0.0.11", 27183, ID);
        MainActivity a = launch(36, new VdBuiltinUi.Builder().build(), new Intent().putExtra("autostart", true), null);
        assertNull(sheet());
        assertTrue(starting(a));
        assertTrue("不算提醒过", ScreenCastReminder.needed(ctx()));
    }

    // ---------------- 起名 ----------------

    @Test public void presetNamesTvEverywhere() {
        FakeLan.get().answer(TV, TV2);
        MainActivity a = launch(36);
        assertTrue(shows(home(a), "示例电视-3F2A"));
        assertTrue("同名的两台靠短号分", shows(home(a), "示例电视-B7C1"));
        click(home(a), Copy.f(CopyHome.HM_NAME_PEN, "示例电视-3F2A"));
        assertTrue(shows(sheet(), "原名 示例电视-3F2A"));
        assertNull("没起过名，不给恢复", find(sheet(), CopyHome.HM_NAME_RESTORE));
        click(sheet(), "客厅");
        assertNull("点一下就好", sheet());
        String shown = texts(home(a));
        assertTrue(shown, shown.contains("改好了，叫「客厅」"));
        assertTrue(shown, shown.contains("\n客厅\n"));
        assertTrue("小字写原名", shown.contains("原名 示例电视-3F2A"));

        click(home(a), "客厅"); // 选中它：银幕卡和主按钮
        shown = texts(home(a));
        assertTrue(shown, count(shown, "客厅") >= 3);

        click(home(a), Copy.f(CopyHome.HM_NAME_PEN, "客厅"));
        click(sheet(), CopyHome.HM_NAME_RESTORE);
        shown = texts(home(a));
        assertTrue(shown, shown.contains("已恢复原名「示例电视-3F2A」"));
        assertFalse(shown.contains("客厅"));
    }

    /** 选中的电视这个进程里还没应答过（扫码加的、列表里留着的）：银幕卡、主按钮和列表一样带短号。 */
    @Test public void pickedTvWithoutReplyKeepsCodeEverywhere() {
        ReflectionHelpers.setStaticField(MainActivity.class, "manualItem",
                new TvList.Item(Target.of(TV.name, TV.host, TV.port), ID, false, false));
        String shown = texts(home(launch(36)));
        assertEquals(shown, 3, count(shown, "示例电视-3F2A"));
    }

    /** 窄屏加大字号：名字再长也留住短号，标签和笔不把它挤没。 */
    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi", fontScale = 1.5f)
    public void longNameKeepsCodeOnNarrowBigFont() {
        FakeLan.get().answer(new DeviceDiscovery.Found("名字特别长的那台示例智能电视 65 英寸", "10.0.0.113", 27183,
                "c8d20000-0000-4000-8000-000000000003"));
        String shown = texts(home(launch(36)));
        assertEquals(shown, 2, count(shown, "…-C8D2")); // 银幕卡、列表；主按钮这么窄时只放得下名字开头
        assertFalse("没有被截掉的整名", shown.contains("英寸-C8D2"));
        String full = "名字特别长的那台示例智能电视 65 英寸-C8D2";
        List<String> said = new ArrayList<>();
        descriptions(home(controller.get()), said);
        assertEquals("读屏读完整的名字：" + said, 2, said.stream().filter(full::equals).count());
        assertTrue("「在线」不能一个字一个字地读：" + said, said.contains("10.0.0.113:27183 · " + Copy.P_DEV_ONLINE)
                || said.contains("10.0.0.113 · " + Copy.P_DEV_ONLINE));
    }

    private static void descriptions(View v, List<String> out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v.getContentDescription() != null) out.add(v.getContentDescription().toString());
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) descriptions(((ViewGroup) v).getChildAt(i), out);
        }
    }

    private static int count(String s, String part) {
        return s.split(part, -1).length - 1;
    }

    @Test public void ownNameChecksEmptyAndTaken() {
        TvNames.rename(ctx(), Target.of(TV2.name, TV2.host, TV2.port), ID2, "主卧");
        FakeLan.get().answer(TV, TV2);
        MainActivity a = launch(36);
        click(home(a), Copy.f(CopyHome.HM_NAME_PEN, "示例电视-3F2A"));
        click(sheet(), CopyHome.HM_NAME_OK);
        assertTrue(shows(sheet(), CopyHome.HM_NAME_EMPTY));
        click(sheet(), "主卧");
        assertTrue("和另一台重名不存", shows(sheet(), CopyHome.HM_NAME_TAKEN));
        EditText field = ((HomePanels.Rename) ReflectionHelpers.getField(a, "rename")).field;
        field.setText(" 阳台 ");
        click(sheet(), CopyHome.HM_NAME_OK);
        assertNull(sheet());
        assertEquals("阳台", TvNames.show(Target.of(TV.name, TV.host, TV.port)));
    }

    /** 中文输入法打出来的是全角空格：也算没写名字。 */
    @Test public void blankNameIsNotSaved() {
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        click(home(a), Copy.f(CopyHome.HM_NAME_PEN, "示例电视-3F2A"));
        ((HomePanels.Rename) ReflectionHelpers.getField(a, "rename")).field.setText("\u3000\u3000");
        click(sheet(), CopyHome.HM_NAME_OK);
        assertTrue(shows(sheet(), CopyHome.HM_NAME_EMPTY));
        assertNull(TvNames.given(Target.of(TV.name, TV.host, TV.port), ID));
    }

    /** 输入框按字数限 12 个：表情算一个字，也不会截成半个；中间插字、换掉一段都按剩下的算。 */
    @Test public void fieldCountsCharactersNotCodeUnits() {
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        click(home(a), Copy.f(CopyHome.HM_NAME_PEN, "示例电视-3F2A"));
        EditText field = ((HomePanels.Rename) ReflectionHelpers.getField(a, "rename")).field;
        String tv = "\ud83d\udcfa";
        field.setText(tv.repeat(14));
        assertEquals(tv.repeat(12), field.getText().toString());
        field.getText().insert(0, "客");
        assertEquals("满了就插不进去", tv.repeat(12), field.getText().toString());
        field.getText().replace(0, 4, "客厅电视");
        assertEquals("客厅" + tv.repeat(10), field.getText().toString());
        click(sheet(), CopyHome.HM_NAME_OK);
        assertEquals("客厅" + tv.repeat(10), TvNames.show(Target.of(TV.name, TV.host, TV.port)));
    }

    /** 投屏中改名：页面和通知都马上换成新名字。 */
    @Test public void renameWhileCastingUpdatesPageAndNotification() {
        casting();
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        ReflectionHelpers.setField(a, "expanded", true);
        a.refreshStatus();
        ShadowLooper.idleMainLooper();
        click(home(a), Copy.f(CopyHome.HM_NAME_PEN, "示例电视-3F2A"));
        click(sheet(), "书房");
        String shown = texts(home(a));
        assertTrue(shown, shown.contains("书房"));
        assertFalse(shown, shown.replace("原名 示例电视-3F2A", "").contains("示例电视-3F2A"));

        Intent told = shadowOf(a).getNextStartedService();
        while (told != null && !MirrorService.ACTION_NAME_CHANGED.equals(told.getAction())) {
            told = shadowOf(a).getNextStartedService();
        }
        assertNotNull("要告诉投屏服务", told);
        Robolectric.buildService(MirrorService.class, told).create().startCommand(0, 1);
        android.app.Notification n = shadowOf(ctx().getSystemService(android.app.NotificationManager.class)).getNotification(1);
        assertNotNull(n);
        String said = n.extras.getCharSequence(android.app.Notification.EXTRA_TITLE) + "\n"
                + n.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT);
        assertTrue(said, said.contains("书房"));
    }

    /** 屏幕旋转、切夜间后面板还在，输入框里的字也在。 */
    @Test public void renameSheetSurvivesRecreate() {
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        click(home(a), Copy.f(CopyHome.HM_NAME_PEN, "示例电视-3F2A"));
        ((HomePanels.Rename) ReflectionHelpers.getField(a, "rename")).field.setText("阳");
        Bundle saved = new Bundle();
        controller.saveInstanceState(saved).pause().stop().destroy();
        a = launch(36, new VdBuiltinUi.Builder().build(), new Intent(), saved);
        HomePanels.Rename r = ReflectionHelpers.getField(a, "rename");
        assertNotNull(r);
        assertEquals("阳", r.field.getText().toString());
        assertTrue(shows(sheet(), "原名 示例电视-3F2A"));
    }

    @Test public void reminderSurvivesRecreate() {
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        start(a);
        Bundle saved = new Bundle();
        controller.saveInstanceState(saved).pause().stop().destroy();
        a = launch(36, new VdBuiltinUi.Builder().build(), new Intent(), saved);
        click(sheet(), CopyHome.HM_REMIND_GO);
        assertTrue(starting(a));
        assertEquals("10.0.0.11", ReflectionHelpers.getField(a, "pendingHost"));
    }

    // ---------------- 找不到电视 ----------------

    @Test public void emptyListExplainsAndOpensWifiSettings() {
        MainActivity a = launch(36);
        String shown = texts(home(a));
        assertTrue(shown, shown.contains(plain(CopyHome.HM_FIND_SCAN_T)));
        assertTrue(shown.contains(plain(CopyHome.HM_FIND_STEP1)));
        assertFalse("加粗标记不能露出来", shown.contains("**"));
        assertNull("说明已经摆着，不再给一行入口", find(home(a), CopyHome.HM_FIND_ROW));
        click(home(a), CopyHome.HM_FIND_WIFI_BTN);
        assertEquals(Settings.ACTION_WIFI_SETTINGS, startedAction(a));
    }

    /** 已经知道一台都没有时再搜：说明留着，只在上面加一行，不缩回去再弹出来。 */
    @Test public void searchingAgainKeepsTheExplanation() {
        FakeLan.get().hold();
        MainActivity a = launch(36);
        assertTrue(shows(home(a), Copy.P_LIST_SEARCHING));
        assertFalse("第一次还没搜完，先不说找不到", shows(home(a), CopyHome.HM_FIND_STEP1));
        a.finishDiscovery(new ArrayList<>());
        assertTrue(shows(home(a), CopyHome.HM_FIND_STEP1));
        assertFalse(shows(home(a), Copy.P_LIST_SEARCHING));
        ReflectionHelpers.callInstanceMethod(a, "discover");
        ShadowLooper.idleMainLooper();
        assertTrue(shows(home(a), Copy.P_LIST_SEARCHING));
        assertTrue(shows(home(a), CopyHome.HM_FIND_STEP1));
    }

    /** 使用提示里的「搜不到电视？」：先关提示，再打开同一份说明。 */
    @Test public void helpOpensFindPanel() {
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        click(home(a), Copy.P_HELP);
        click(sheet(), Copy.P_HELP_SEARCH);
        assertNotNull(sheet());
        assertTrue(texts(sheet()), shows(sheet(), CopyHome.HM_FIND_STEP1));
    }

    @Test public void findRowOpensSameHelpWhenSomeTvIsListed() {
        FakeLan.get().answer(TV);
        MainActivity a = launch(36);
        assertFalse(shows(home(a), CopyHome.HM_FIND_STEP1));
        click(home(a), CopyHome.HM_FIND_ROW);
        assertTrue(shows(sheet(), CopyHome.HM_FIND_STEP1));
        click(sheet(), CopyHome.HM_FIND_WIFI_BTN);
        assertEquals(Settings.ACTION_WIFI_SETTINGS, startedAction(a));
        click(sheet(), CopyHome.HM_FIND_SCAN_BTN);
        assertNull(sheet());
        assertEquals(ScanActivity.class.getName(), shadowOf(a).getNextStartedActivity().getComponent().getClassName());
    }

    /** 不为了显示 Wi‑Fi 名去申请定位权限。 */
    @Test public void noLocationPermission() throws Exception {
        String[] asked = ctx().getPackageManager().getPackageInfo(ctx().getPackageName(),
                android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions;
        for (String p : asked) assertFalse(p, p.contains("LOCATION"));
    }
}
