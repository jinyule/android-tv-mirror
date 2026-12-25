package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ShortcutManager;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 电视改了名，开着的首页自己跟着变（第 69 节）。真 MainActivity，电视由 {@link FakeLan} 给。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TvLiveNameTest {
    private static final String ID_A = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";
    private static final String ID_B = "b7c10000-0000-4000-8000-000000000002";
    private static final String HOST_A = "192.0.2.11";
    private static final String HOST_B = "192.0.2.12";
    private static final int PORT = 27183;
    private static final DeviceDiscovery.Found A = tv("示例甲", HOST_A, ID_A);
    private static final DeviceDiscovery.Found B = tv("示例乙", HOST_B, ID_B);
    /** 电视甲改了名以后的应答。 */
    private static final DeviceDiscovery.Found A2 = tv("新甲", HOST_A, ID_A);
    private static final String OLD = "示例甲-3F2A";
    private static final String NEW = "新甲-3F2A";

    private ActivityController<MainActivity> controller;
    private MainActivity a;

    private static DeviceDiscovery.Found tv(String name, String host, String id) {
        return new DeviceDiscovery.Found(name, host, PORT, id, 1);
    }

    @Before public void setUp() {
        ScreenCastReminder.markSeen(ctx());
        DeviceHistory.remember(ctx(), B.name, B.host, B.port, B.tvId);
        DeviceHistory.remember(ctx(), A.name, A.host, A.port, A.tvId);
        FakeLan.get().answer(A, B);
    }

    @After public void tearDown() {
        if (controller != null) controller.pause().stop().destroy();
    }

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private void launch() {
        controller = Robolectric.buildActivity(MainActivity.class, new Intent()).setup();
        a = controller.get();
        idle(600);
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    private <T> T field(String name) {
        return ReflectionHelpers.getField(a, name);
    }

    private static String plain(CharSequence s) {
        return s.toString().replaceAll("[\u2060\u200b]", "").replace((char) 0xa0, ' ');
    }

    private static void collect(View v, StringBuilder out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof TextView) out.append(plain(((TextView) v).getText())).append('\n');
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) collect(((ViewGroup) v).getChildAt(i), out);
        }
    }

    private static String texts(View v) {
        StringBuilder out = new StringBuilder();
        collect(v, out);
        return out.toString();
    }

    private String home() {
        return texts(a.getWindow().getDecorView());
    }

    private ViewGroup list() {
        return field("tvSection");
    }

    private static View find(View v, String text) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (v instanceof TextView && plain(((TextView) v).getText()).equals(text)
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
        View v = find(in, text);
        assertNotNull("找不到「" + text + "」：\n" + texts(in), v);
        while (!v.isClickable()) v = (View) v.getParent();
        v.performClick();
        idle(300);
    }

    private static View dialog() {
        View open = null;
        for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) open = d.getWindow().getDecorView();
        return open;
    }

    private SwipeRow row(String id) {
        Map<String, SwipeRow> rows = ReflectionHelpers.getField(field("manage"), "rows");
        return rows.get("tv-" + id);
    }

    private static String saved() {
        StringBuilder out = new StringBuilder();
        for (DeviceHistory.Entry e : DeviceHistory.load(ctx())) {
            out.append(e.name).append(' ').append(e.address()).append(' ').append(e.tvId).append('\n');
        }
        return out.toString();
    }

    private static final String SAVED = "示例甲 " + HOST_A + ":27183 " + ID_A + "\n示例乙 " + HOST_B + ":27183 " + ID_B + "\n";
    private static final String SAVED_NEW = SAVED.replace("示例甲", "新甲");

    private static int looks() {
        return FakeLan.get().looks().size();
    }

    /** 到下一次单独问发出去、压着没答的时候。 */
    private void lookInFlight() {
        FakeLan.get().holdLooks();
        int n = looks();
        for (int i = 0; i < 14 && looks() == n; i++) idle(500);
        assertEquals("问出去了", n + 1, looks());
    }

    private void answerNow(DeviceDiscovery.Found... found) {
        FakeLan.get().releaseLook(found);
        idle(20);
    }

    // ---------------- 问谁、多久问一次 ----------------

    @Test public void everyKnownTvIsAskedEveryFiveSeconds() {
        DeviceHistory.remember(ctx(), "没编号的", "192.0.2.13", PORT, null);
        FakeLan.get().answer(A, tv("只是搜到的", "192.0.2.14", "c8d20000-0000-4000-8000-000000000003"));
        launch();
        assertTrue("甲在线、乙没找到：" + home(), home().contains(HOST_A + " · " + Copy.P_DEV_ONLINE)
                && home().contains(HOST_B + " · " + Copy.P_DEV_MISSING));
        idle(30_000);
        assertEquals("30 秒 6 次", 6, looks());
        for (List<String> hosts : FakeLan.get().looks()) {
            assertEquals("在线的、没找到的都问，没编号的、没投过的不问", Arrays.asList(HOST_A, HOST_B), hosts);
        }
        assertEquals("没有另外搜索", 1, FakeLan.get().searches());
    }

    // ---------------- 改名跟着变 ----------------

    @Test public void renamedTvShowsItsNewNameEverywhere() {
        ShortcutManager sm = ctx().getSystemService(ShortcutManager.class);
        shadowOf(sm).setIsRequestPinShortcutSupported(true);
        launch();
        CastShortcuts.requestPin(a, DeviceHistory.load(ctx()).get(0), ok -> { });
        idle(200);
        String before = home();
        assertTrue(before, before.contains(OLD));
        FakeLan.get().answer(A2, B);
        idle(5_500);
        assertEquals("首页上每一处都换了，别的字一个没动", before.replace("示例甲", "新甲"), home());
        assertEquals("记录里只换了名字", SAVED_NEW, saved());
        assertEquals("投到 " + NEW, sm.getDynamicShortcuts().get(0).getLongLabel().toString());
        assertEquals(NEW, sm.getPinnedShortcuts().get(0).getShortLabel().toString());
        assertEquals("不是靠重新搜索", 1, FakeLan.get().searches());
        List<DeviceDiscovery.Found> found = ReflectionHelpers.getStaticField(MainActivity.class, "lastFound");
        assertEquals("能显示二维码没丢", 1, found.get(0).pairQr);
        assertEquals(2, found.size());
    }

    /** 手动选了第二台：它改名以后选中的还是它，次序不变。 */
    @Test public void selectionStaysOnTheRenamedTv() {
        launch();
        click(list(), "示例乙-B7C1");
        FakeLan.get().answer(A, tv("新乙", HOST_B, ID_B));
        idle(5_500);
        List<TvList.Item> items = ReflectionHelpers.callInstanceMethod(a, "items");
        TvList.Item sel = ReflectionHelpers.callInstanceMethod(a, "selected",
                ReflectionHelpers.ClassParameter.from(List.class, items));
        assertEquals(ID_B, sel.tvId);
        assertEquals("新乙", sel.target.name);
        assertEquals(ID_A, items.get(0).tvId);
        assertEquals(SAVED.replace("示例乙", "新乙"), saved());
    }

    @Test public void nameGivenOnThePhoneIsNeverReplaced() {
        TvNames.rename(ctx(), Target.of(A.name, HOST_A, PORT), ID_A, "我起的");
        ShortcutManager sm = ctx().getSystemService(ShortcutManager.class);
        launch();
        FakeLan.get().answer(A2, B);
        idle(5_500);
        String t = home();
        assertTrue(t, t.contains("我起的") && !t.contains(OLD));
        assertTrue("只有小字里的原名跟着变：" + t, t.contains(Copy.f(CopyHome.HM_NAME_WAS, NEW)));
        assertEquals("我起的", TvNames.given(Target.of("新甲", HOST_A, PORT), ID_A));
        assertEquals("投到 我起的", sm.getDynamicShortcuts().get(0).getLongLabel().toString());
    }

    /** 写着「没找到」的电视，开机时名字也改了：一次变两样。 */
    @Test public void missingTvComesBackWithItsNewName() {
        FakeLan.get().answer(B);
        launch();
        assertTrue(home(), home().contains(HOST_A + " · " + Copy.P_DEV_MISSING));
        FakeLan.get().answer(A2, B);
        idle(5_500);
        assertTrue(home(), home().contains(HOST_A + " · " + Copy.P_DEV_ONLINE) && home().contains(NEW));
        assertFalse(home(), home().contains(OLD));
    }

    /** 刚扫了码、还没搜过一轮：在线是按扫码算的，名字也要换。 */
    @Test public void tvOnlineBecauseItWasJustScannedAlsoChanges() {
        FakeLan.get().answer(B);
        launch();
        controller.pause();
        idle(1_000);
        ScanAdded.add(com.jinyule.mirror.proto.DiscoveryQr.parse(com.jinyule.mirror.proto.DiscoveryQr.buildLegacy(
                java.util.Collections.singletonList(HOST_A), PORT, ID_A, A.name, "ABCD2345")), HOST_A, SystemClock.elapsedRealtime());
        controller.resume();
        idle(100);
        assertTrue(home(), home().contains(HOST_A + " · " + Copy.P_DEV_ONLINE) && home().contains(OLD));
        FakeLan.get().answer(A2, B);
        idle(5_000);
        assertEquals("没有重新搜", 1, FakeLan.get().searches());
        assertTrue(home(), home().contains(HOST_A + " · " + Copy.P_DEV_ONLINE) && home().contains(NEW));
    }

    // ---------------- 不该变的 ----------------

    @Test public void silenceNeverTakesOnlineAway() {
        launch();
        String before = home();
        FakeLan.get().answer();
        idle(40_000);
        assertTrue(looks() >= 7);
        assertEquals(before, home());
        assertEquals(SAVED, saved());
    }

    @Test public void wrongIdOrWrongAddressChangesNothing() {
        launch();
        String before = home();
        lookInFlight();
        answerNow(tv("冒名的", HOST_A, "c8d20000-0000-4000-8000-000000000003"), tv("没编号的", HOST_A, null),
                tv("换了地址的", "192.0.2.77", ID_A), tv("串了地址的", HOST_A, ID_B));
        idle(1_000);
        assertEquals(before, home());
        assertEquals(SAVED, saved());
    }

    /** 名字空的、全是看不见的字的、和原来一样的：不写记录，列表也不重画（读屏的焦点不会丢）。 */
    @Test public void emptyBlankOrSameNameWritesNothingAndRedrawsNothing() {
        launch();
        String before = home();
        View row = list().getChildAt(list().getChildCount() - 1);
        int[] writes = {0};
        SharedPreferences.OnSharedPreferenceChangeListener count = (p, k) -> writes[0]++;
        ctx().getSharedPreferences(DeviceHistory.PREFS, Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(count);
        List<DeviceDiscovery.Found> last = ReflectionHelpers.getStaticField(MainActivity.class, "lastFound");
        for (String name : new String[] {null, "", "  \n ", "\u3000\u3000", "\u200b\u200d\ufeff", "\u0001\u0007", "\ud83d",
                "镜投-", HOST_A, "示例甲", " 示例甲 ", "镜投-示例甲"}) {
            FakeLan.get().answer(tv(name, HOST_A, ID_A), B);
            int n = looks();
            idle(5_500);
            assertTrue("问过了", looks() > n);
            assertEquals("「" + name + "」", before, home());
            assertSame("「" + name + "」列表没重画", row, list().getChildAt(list().getChildCount() - 1));
            assertSame("「" + name + "」没刷新", last, ReflectionHelpers.getStaticField(MainActivity.class, "lastFound"));
        }
        assertEquals(SAVED, saved());
        assertEquals("一次都没写", 0, writes[0]);
        FakeLan.get().answer(A2, B);
        idle(20_000);
        assertEquals("真改了只写一次", 1, writes[0]);
        row = list().getChildAt(list().getChildCount() - 1);
        idle(10_000);
        assertSame("之后不再重画", row, list().getChildAt(list().getChildCount() - 1));
    }

    /** 名字空着、但答了话：照样从「没找到」变「在线」，名字用记录里的。 */
    @Test public void missingTvAnsweringWithoutANameKeepsTheOldOne() {
        FakeLan.get().answer(B);
        launch();
        FakeLan.get().answer(tv("\u200b", HOST_A, ID_A), B);
        idle(5_500);
        assertTrue(home(), home().contains(HOST_A + " · " + Copy.P_DEV_ONLINE) && home().contains(OLD));
        assertEquals(SAVED, saved());
    }

    @Test public void renameHeardMatchesIdAndAddressOnly() {
        String raw = "示例甲\t" + HOST_A + "\t27183\t" + ID_A + "\n老记录\t" + HOST_B + "\t27190\n";
        assertEquals(raw.replace("示例甲", "新甲"), DeviceHistory.renamedHeard(raw, HOST_A, ID_A, "镜投-新甲"));
        assertSame("地址不对", raw, DeviceHistory.renamedHeard(raw, HOST_B, ID_A, "新甲"));
        assertSame("编号不对", raw, DeviceHistory.renamedHeard(raw, HOST_A, ID_B, "新甲"));
        assertSame("没有编号的记录不动", raw, DeviceHistory.renamedHeard(raw, HOST_B, ID_B, "新甲"));
        assertSame(raw, DeviceHistory.renamedHeard(raw, HOST_B, null, "新甲"));
        assertSame("空的", raw, DeviceHistory.renamedHeard(raw, HOST_A, ID_A, " "));
        assertSame("一样的", raw, DeviceHistory.renamedHeard(raw, HOST_A, ID_A, "示例甲"));
        assertFalse(DeviceHistory.renameHeard(ctx(), HOST_A, ID_A, A.name));
        assertTrue(DeviceHistory.renameHeard(ctx(), HOST_A, ID_A, A2.name));
        assertFalse(DeviceHistory.renameHeard(ctx(), HOST_A, ID_A, A2.name));
    }

    // ---------------- 用户手上正做着事 ----------------

    @Test public void renamingInProgressIsNotInterrupted() {
        launch();
        click(list(), Copy.f(CopyHome.HM_NAME_PEN, OLD));
        Dialog sheet = field("sheet");
        EditText input = ((HomePanels.Rename) field("rename")).field;
        input.requestFocus();
        input.setText("我正在写");
        input.setSelection(2);
        lookInFlight();
        answerNow(A2, B);
        assertSame(sheet, field("sheet"));
        assertTrue(sheet.isShowing());
        assertSame(input, ((HomePanels.Rename) field("rename")).field);
        assertEquals("我正在写", input.getText().toString());
        assertEquals("光标没动", 2, input.getSelectionStart());
        assertTrue(input.hasFocus());
        click(dialog(), CopyHome.HM_NAME_OK);
        assertEquals("照样起到这台上", "我正在写", TvNames.given(Target.of("新甲", HOST_A, PORT), ID_A));
        assertTrue(home(), home().contains("我正在写"));
        assertEquals(SAVED_NEW, saved());
    }

    @Test public void swipeInProgressIsNotInterrupted() {
        launch();
        TvDeleteUiTest.Finger f = press().move(-dp(90), 0);
        SwipeRow before = row(ID_A);
        lookInFlight();
        answerNow(A2, B);
        assertSame("手指底下的行没换", before, row(ID_A));
        f.up();
        idle(600);
        assertNotSame("松手以后补画", before, row(ID_A));
        assertTrue("还是划开的", row(ID_A).isOpen());
        assertTrue(texts(list()), texts(list()).contains(NEW));
    }

    private TvDeleteUiTest.Finger press() {
        SwipeRow r = row(ID_A);
        ((View) field("scroll")).scrollTo(0, list().getTop());
        idle(100);
        return new TvDeleteUiTest.Finger(r, r.getWidth() * .85f, r.getHeight() * .5f);
    }

    private int dp(float v) {
        return Math.round(v * a.getResources().getDisplayMetrics().density);
    }

    /** 划开放着的行：名字换了，还是划开的。 */
    @Test public void openRowStaysOpen() {
        launch();
        press().move(-dp(90), 0).up();
        assertTrue(row(ID_A).isOpen());
        FakeLan.get().answer(A2, B);
        idle(6_000);
        assertTrue(texts(list()), texts(list()).contains(NEW));
        assertTrue(row(ID_A).isOpen());
    }

    /** 问出去以后删的：晚到的应答不能让它回来；撤销条还在，撤销还能用，之后照样跟着变。 */
    @Test public void deletedTvStaysGoneAndUndoStillWorks() {
        launch();
        lookInFlight();
        click(list(), Copy.f(CopyTvDelete.TD_ICON, OLD));
        ViewGroup snack = field("snackSlot");
        View bar = snack.getChildAt(0);
        answerNow(A2, tv("新乙", HOST_B, ID_B));
        assertFalse(texts(list()), texts(list()).contains("3F2A"));
        assertTrue("别的电视照样换：" + texts(list()), texts(list()).contains("新乙-B7C1"));
        assertEquals("新乙 " + HOST_B + ":27183 " + ID_B + "\n", saved());
        assertSame("撤销条没换", bar, snack.getChildAt(0));
        FakeLan.get().answer(A2, tv("新乙", HOST_B, ID_B));
        click(snack, CopyTvDelete.TD_UNDO);
        assertEquals("位置、名字原样回来", SAVED.replace("示例乙", "新乙"), saved());
        idle(5_500);
        assertEquals("撤销以后再问到，也换", SAVED_NEW.replace("示例乙", "新乙"), saved());
    }

    /** 删了的不再问。 */
    @Test public void deletedTvIsNotAsked() {
        launch();
        click(list(), Copy.f(CopyTvDelete.TD_ICON, OLD));
        int n = looks();
        FakeLan.get().answer(A2, B);
        idle(12_000);
        assertTrue(looks() > n);
        for (List<String> hosts : FakeLan.get().looks().subList(n, looks())) {
            assertEquals(java.util.Collections.singletonList(HOST_B), hosts);
        }
        assertFalse(texts(list()), texts(list()).contains("3F2A"));
    }

    /** 多选、正问着「要删吗」：勾还在，对话框还在，点了照删。 */
    @Test public void questionBeforeDeletingIsNotInterrupted() {
        launch();
        click(list(), CopyTvDelete.TD_MANAGE);
        click(list(), OLD);
        TvManage manage = field("manage");
        manage.button.performClick();
        idle(300);
        Dialog asking = field("confirmation");
        lookInFlight();
        answerNow(A2, B);
        assertSame(asking, field("confirmation"));
        assertTrue(asking.isShowing());
        assertTrue(manage.on());
        assertEquals(Copy.f(CopyTvDelete.TD_DELETE_N, 1), plain(manage.button.getText()));
        click(dialog(), CopyTvDelete.TD_DELETE);
        assertEquals("删的是勾上的那台", "示例乙 " + HOST_B + ":27183 " + ID_B + "\n", saved());
    }

    // ---------------- 什么时候停 ----------------

    private void lateAnswerIsDropped(String when, Runnable leave) {
        lookInFlight();
        leave.run();
        answerNow(A2, B);
        assertEquals(when, SAVED, saved());
        assertFalse(when, home().contains(NEW));
        int n = looks();
        FakeLan.get().answer(A2, B);
        idle(20_000);
        assertEquals(when + "，不再问", n, looks());
        assertEquals(when, SAVED, saved());
    }

    @Test public void stopsInBackground() {
        launch();
        lateAnswerIsDropped("进后台", () -> controller.pause().stop());
        controller.start().resume(); // tearDown 从前台收
    }

    @Test public void stopsOnOtherPages() {
        launch();
        VdPages pages = field("vdPages");
        lateAnswerIsDropped("打开了别的页面", () -> pages.openApps(true, null, ""));
    }

    @Test public void stopsWhileWaitingForConsent() {
        launch();
        lateAnswerIsDropped("等系统授权", () -> {
            ReflectionHelpers.setField(a, "pendingHost", HOST_A);
            ReflectionHelpers.setField(a, "pendingPort", PORT);
        });
        ReflectionHelpers.setField(a, "pendingHost", null);
    }

    @Test public void stopsWhileCasting() throws Exception {
        launch();
        TipSessionTest.Rig rig = new TipSessionTest.Rig();
        try {
            lookInFlight();
            ReflectionHelpers.setStaticField(MirrorService.class, "session", rig.session);
            rig.start();
            answerNow(A2, B);
            assertEquals(SAVED, saved());
            int n = looks();
            idle(20_000);
            assertEquals("投着的时候不问", n, looks());
        } finally {
            ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
            rig.close();
        }
    }

    /** 问着的时候又正常搜了一轮：以搜索为准，早问的不盖回去。 */
    @Test public void answerOlderThanASearchIsDropped() {
        launch();
        lookInFlight();
        FakeLan.get().answer(A2, B);
        ReflectionHelpers.callInstanceMethod(a, "discover");
        idle(100);
        assertEquals(SAVED_NEW, saved());
        answerNow(A, B);
        assertEquals(SAVED_NEW, saved());
        assertTrue(home(), home().contains(NEW) && !home().contains(OLD));
    }

    // ---------------- 不打扰 ----------------

    @Test public void asksSilently() {
        launch();
        String before = home();
        lookInFlight();
        assertEquals("问的时候不转圈、不写「正在搜索」", before, home());
        answerNow(A2, B);
        assertEquals("不弹提示", 0, ((ViewGroup) field("snackSlot")).getChildCount());
        assertNull(dialog());
        assertEquals(new ArrayList<>(), ShadowDialog.getShownDialogs());
    }
}
