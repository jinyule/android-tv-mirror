package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.ScrollView;
import android.widget.TextView;

import com.jinyule.mirror.proto.DiscoveryQr;
import com.jinyule.mirror.sender.VdBuiltinUi.Helper;
import com.jinyule.mirror.sender.vd.VdRoute.Wd;

import java.util.Collections;
import java.util.List;
import java.util.Map;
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
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

/** 首页列表里删电视（BEHAVIOR-SPEC §61）：图标、划动、多选、撤销。真 MainActivity，电视由 {@link FakeLan} 给。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TvDeleteUiTest {
    private static final String ID_A = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";
    private static final String ID_B = "b7c10000-0000-4000-8000-000000000002";
    private static final String ID_C = "c8d20000-0000-4000-8000-000000000003";
    private static final int PORT = 27183;
    private static final DeviceDiscovery.Found A = new DeviceDiscovery.Found("示例甲", "10.0.0.11", PORT, ID_A);
    private static final DeviceDiscovery.Found B = new DeviceDiscovery.Found("示例乙", "10.0.0.12", PORT, ID_B);
    /** 只是搜到的。 */
    private static final DeviceDiscovery.Found NEW = new DeviceDiscovery.Found("示例丙", "10.0.0.13", PORT, ID_C);
    private static final String SHOWN_A = "示例甲-3F2A";
    private static final String SHOWN_B = "示例乙-B7C1";
    private static final String SHOWN_NEW = "示例丙-C8D2";

    private ActivityController<MainActivity> controller;
    private MainActivity a;

    @Before public void setUp() {
        ScreenCastReminder.markSeen(ctx());
        DeviceHistory.remember(ctx(), B.name, B.host, B.port, B.tvId);
        DeviceHistory.remember(ctx(), A.name, A.host, A.port, A.tvId);
        FakeLan.get().answer(A, B, NEW);
    }

    @After public void tearDown() {
        VdBuiltinUi.override = null;
        if (controller != null) controller.pause().stop().destroy();
        ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
        ReflectionHelpers.setStaticField(MirrorService.class, "lastEnd", null);
    }

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private void launch(Bundle saved) {
        VdBuiltinUi.override = true;
        controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        a = controller.get();
        a.getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.create(saved);
        VdPages pages = ReflectionHelpers.getField(a, "vdPages");
        pages.sdkOverride = 36;
        pages.useEngine(new VdBuiltinUi.Fake(new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).build()),
                new VdBuiltinUi.Sys(true, true, Wd.ON));
        controller.start().resume().visible();
        idle(600);
        scroll().scrollTo(0, list().getTop());
        idle(100);
    }

    private void recreate() {
        Bundle saved = new Bundle();
        controller.pause().stop().saveInstanceState(saved).destroy();
        launch(saved);
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    private ScrollView scroll() {
        return ReflectionHelpers.getField(a, "scroll");
    }

    private View list() {
        return ReflectionHelpers.getField(a, "tvSection");
    }

    private View snack() {
        return ReflectionHelpers.getField(a, "snackSlot");
    }

    private View home() {
        return a.getWindow().getDecorView();
    }

    private TvManage manage() {
        return ReflectionHelpers.getField(a, "manage");
    }

    private SwipeRow row(String id) {
        Map<String, SwipeRow> rows = ReflectionHelpers.getField(manage(), "rows");
        return rows.get("tv-" + id);
    }

    private static String plain(CharSequence s) {
        return s.toString().replaceAll("[\u2060\u200b]", "");
    }

    private static String texts(View v) {
        StringBuilder out = new StringBuilder();
        collect(v, out);
        return out.toString();
    }

    private static void collect(View v, StringBuilder out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof TextView) out.append(plain(((TextView) v).getText())).append('\n');
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) collect(((ViewGroup) v).getChildAt(i), out);
        }
    }

    private boolean lists(String name) {
        return texts(list()).contains(name);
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

    private static View clickable(View in, String text) {
        View v = find(in, text);
        assertNotNull("找不到「" + text + "」：\n" + texts(in), v);
        while (!v.isClickable()) v = (View) v.getParent();
        return v;
    }

    private static void click(View in, String text) {
        clickable(in, text).performClick();
        idle(500);
    }

    private static View dialog() {
        View open = null;
        for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) open = d.getWindow().getDecorView();
        return open;
    }

    private void trash(String shown) {
        click(list(), Copy.f(CopyTvDelete.TD_ICON, shown));
    }

    private static int records() {
        return DeviceHistory.load(ctx()).size();
    }

    private void search() {
        click(list(), CopyScan.SC_TOGGLE_SEARCH);
    }

    private TvList.Item selected() {
        List<TvList.Item> items = ReflectionHelpers.callInstanceMethod(a, "items");
        return ReflectionHelpers.callInstanceMethod(a, "selected", ReflectionHelpers.ClassParameter.from(List.class, items));
    }

    /** 一根手指：事件从窗口最外层派发，和真的一样经过滚动区。 */
    static final class Finger {
        private final View root;
        private final long downAt = SystemClock.uptimeMillis();
        private long at = downAt;
        private float x;
        private float y;

        Finger(View in, float inX, float inY) {
            root = in.getRootView();
            int[] p = new int[2];
            in.getLocationInWindow(p);
            x = p[0] + inX;
            y = p[1] + inY;
            send(MotionEvent.ACTION_DOWN);
        }

        /** 分 10 步慢慢移过去。 */
        Finger move(float dx, float dy) {
            return move(dx, dy, 16);
        }

        Finger move(float dx, float dy, long stepMs) {
            for (int i = 0; i < 10; i++) {
                x += dx / 10;
                y += dy / 10;
                at += stepMs;
                send(MotionEvent.ACTION_MOVE);
            }
            return this;
        }

        /** 停一下再松手：没有甩的速度。 */
        void up() {
            for (int i = 0; i < 10; i++) {
                at += 30;
                send(MotionEvent.ACTION_MOVE);
            }
            end(MotionEvent.ACTION_UP);
        }

        void fling() {
            end(MotionEvent.ACTION_UP);
        }

        void cancel() {
            end(MotionEvent.ACTION_CANCEL);
        }

        private void end(int action) {
            send(action);
            idle(600);
        }

        private void send(int action) {
            MotionEvent e = MotionEvent.obtain(downAt, at, action, x, y, 0);
            root.dispatchTouchEvent(e);
            e.recycle();
        }
    }

    private Finger press(String id) {
        SwipeRow r = row(id);
        return new Finger(r, r.getWidth() * .85f, r.getHeight() * .5f);
    }

    private int dp(float v) {
        return Math.round(v * a.getResources().getDisplayMetrics().density);
    }

    // ---------------- 垃圾桶和撤销 ----------------

    /** 点一下就删，不问；开着的电视马上又应答，也先不出现，直到用户自己点搜索。 */
    @Test public void trashDeletesAtOnceAndTvStaysGoneUntilSearched() {
        launch(null);
        trash(SHOWN_A);
        assertNull("不弹确认", dialog());
        assertEquals(1, records());
        assertFalse(texts(list()), lists(SHOWN_A));
        assertTrue(texts(snack()), texts(snack()).contains(Copy.f(CopyTvDelete.TD_DONE, SHOWN_A)));
        assertEquals("选中落到下一台", ID_B, selected().tvId);

        ReflectionHelpers.callInstanceMethod(a, "discover"); // 自动搜的一轮
        idle(500);
        assertFalse(lists(SHOWN_A));
        search();
        assertTrue(texts(list()), lists(SHOWN_A));
        assertNull("只是搜到的，没有记录可删", find(list(), Copy.f(CopyTvDelete.TD_ICON, SHOWN_A)));
        assertEquals(1, records());
    }

    /** 搜索进行到一半时删的：那一轮的结果晚到，也不出现。 */
    @Test public void resultOfSearchInProgressDoesNotBringItBack() {
        launch(null);
        FakeLan.get().hold();
        ReflectionHelpers.callInstanceMethod(a, "discover");
        trash(SHOWN_A);
        FakeLan.get().release();
        idle(500);
        assertFalse(lists(SHOWN_A));
        assertTrue(lists(SHOWN_B));
        assertEquals(1, records());
    }

    @Test public void scanningItsCodeShowsItAgain() {
        launch(null);
        trash(SHOWN_A);
        ScanAdded.add(DiscoveryQr.parse(DiscoveryQr.buildLegacy(Collections.singletonList(A.host), PORT, ID_A, A.name, null)),
                A.host, SystemClock.elapsedRealtime());
        controller.pause().resume();
        idle(500);
        assertTrue(lists(SHOWN_A));
        assertEquals(1, records());
    }

    @Test public void undoBringsBackOrderNameAndSelection() {
        TvNames.rename(ctx(), Target.of(B.name, B.host, B.port), ID_B, "客厅");
        launch(null);
        click(list(), "客厅");
        assertEquals(ID_B, selected().tvId);
        trash("客厅");
        assertEquals(ID_A, selected().tvId);
        click(snack(), CopyTvDelete.TD_UNDO);
        assertEquals("选中也还原", ID_B, selected().tvId);
        assertTrue(texts(snack()).contains(Copy.f(CopyTvDelete.TD_RESTORED, "客厅")));
        List<DeviceHistory.Entry> h = DeviceHistory.load(ctx());
        assertEquals(ID_A, h.get(0).tvId);
        assertEquals(ID_B, h.get(1).tvId);
        String shown = texts(list());
        assertTrue(shown, shown.contains("客厅"));
        assertTrue("马上又是在线", shown.contains("10.0.0.12 · " + Copy.P_DEV_ONLINE));
    }

    /** 删默认选中的（没手动选过）：撤销后还是它。 */
    @Test public void undoRestoresDefaultSelection() {
        launch(null);
        trash(SHOWN_A);
        click(snack(), CopyTvDelete.TD_UNDO);
        assertEquals(ID_A, selected().tvId);
    }

    @Test public void secondDeleteSettlesTheFirst() {
        launch(null);
        trash(SHOWN_A);
        trash(SHOWN_B);
        assertTrue(texts(snack()).contains(SHOWN_B));
        click(snack(), CopyTvDelete.TD_UNDO);
        List<DeviceHistory.Entry> h = DeviceHistory.load(ctx());
        assertEquals(1, h.size());
        assertEquals("只撤销后一台", ID_B, h.get(0).tvId);
    }

    @Test public void undoBarStaysAboutSixSeconds() {
        launch(null);
        trash(SHOWN_A);
        idle(5000);
        assertNotNull(find(snack(), CopyTvDelete.TD_UNDO));
        idle(1500);
        assertNull(find(snack(), CopyTvDelete.TD_UNDO));
        assertNull(TvDelete.undo(SystemClock.elapsedRealtime()));
    }

    /** 系统设置里延长了操作时间：跟着延长。 */
    @Test public void undoBarFollowsAccessibilityTimeout() {
        ReflectionHelpers.setField(ctx().getSystemService(AccessibilityManager.class), "mInteractiveUiTimeout", 30_000);
        launch(null);
        trash(SHOWN_A);
        idle(20_000);
        assertNotNull(find(snack(), CopyTvDelete.TD_UNDO));
    }

    /** 别的提示顶掉了撤销条：说完以后还有时间就放回来。 */
    @Test public void undoBarComesBackAfterAnotherMessage() {
        launch(null);
        trash(SHOWN_A);
        a.showSnack("别的提示", "info", 2000);
        idle(1000);
        assertNull(find(snack(), CopyTvDelete.TD_UNDO));
        idle(1300);
        click(snack(), CopyTvDelete.TD_UNDO);
        assertEquals(2, records());
    }

    /** 切日夜、旋转：删已经生效，撤销条还在、还能用。 */
    @Test public void undoSurvivesRecreate() {
        launch(null);
        trash(SHOWN_A);
        recreate();
        assertFalse(lists(SHOWN_A));
        click(snack(), CopyTvDelete.TD_UNDO);
        assertEquals(2, records());
        assertTrue(lists(SHOWN_A));
    }

    /** 开始投屏以后历史的次序变了：不能再撤销。 */
    @Test public void startingACastSettlesTheDelete() {
        launch(null);
        trash(SHOWN_A);
        MainActivity.clearManualChoice();
        a.refreshStatus();
        idle(500);
        assertNull(find(snack(), CopyTvDelete.TD_UNDO));
    }

    @Test public void deletingTheLastRecordShowsTheEmptyPage() {
        FakeLan.get().answer(A, B);
        launch(null);
        trash(SHOWN_A);
        trash(SHOWN_B);
        String shown = texts(list());
        assertTrue(shown, shown.contains(plain(CopyHome.HM_FIND_SCAN_T)));
        assertNull("没有记录，不出现管理", find(list(), CopyTvDelete.TD_MANAGE));
        assertNull(selected());
    }

    /** 重新打开镜投（没有保存的状态）：可以再显示，作为搜到的。 */
    @Test public void reopeningShowsItAsFound() {
        launch(null);
        trash(SHOWN_A);
        controller.pause().stop().destroy();
        launch(null);
        assertTrue(texts(list()), lists(SHOWN_A));
        assertNull(find(list(), Copy.f(CopyTvDelete.TD_ICON, SHOWN_A)));
    }

    /** 结束说明里说的就是这台：一起收掉，不然点「重新投屏」又回来了。 */
    @Test public void resultCardOfDeletedTvGoesAway() {
        launch(null);
        MirrorService.showStartResult(EndReason.Kind.AUTH_CANCELLED, Target.of(A.name, A.host, A.port));
        trash(SHOWN_A);
        assertTrue(MirrorService.lastEndDismissed());
    }

    // ---------------- 正在投的 ----------------

    private void casting() {
        TvDeleteShotsTest.casting(Target.of(A.name, A.host, A.port));
    }

    @Test public void castingTvCannotBeDeletedButOthersCan() {
        casting();
        launch(null);
        ReflectionHelpers.setField(a, "expanded", true);
        a.refreshStatus();
        idle(200);
        assertNull("投屏中不给管理", find(list(), CopyTvDelete.TD_MANAGE));
        assertNull("划不动", row(ID_A));
        click(list(), Copy.f(CopyTvDelete.TD_ICON_BUSY, SHOWN_A));
        assertTrue(texts(snack()), texts(snack()).contains(Copy.f(CopyTvDelete.TD_BUSY, SHOWN_A)));
        assertEquals(2, records());
        trash(SHOWN_B);
        assertEquals(1, records());
        assertFalse(lists(SHOWN_B));
        clickable(list(), SHOWN_NEW).performLongClick();
        assertFalse(manage().on());
    }

    /** 刚叫服务开始投、会话还没建起来：也算正在投。 */
    @Test public void startingTvCannotBeDeleted() {
        launch(null);
        MirrorService.start(ctx(), Target.of(A.name, A.host, A.port), "quality", 0, null);
        a.deleteTvs(Collections.singletonList(new TvList.Item(Target.of(A.name, "10.0.0.11", PORT), ID_A, true, true)));
        assertEquals(2, records());
        idle(11_000);
        a.deleteTvs(Collections.singletonList(new TvList.Item(Target.of(A.name, "10.0.0.11", PORT), ID_A, true, true)));
        assertEquals("服务一直没起来就不再算", 1, records());
    }

    @Test public void waitingForCaptureConsentCountsAsCasting() {
        launch(null);
        a.beginStart(Target.of(A.name, A.host, A.port), null);
        idle(200);
        a.deleteTvs(Collections.singletonList(new TvList.Item(Target.of(A.name, A.host, A.port), ID_A, true, true)));
        assertEquals(2, records());
    }

    // ---------------- 划 ----------------

    @Test public void halfSwipeRevealsButtonAndButtonDeletes() {
        launch(null);
        press(ID_A).move(-dp(90), 0).up();
        assertTrue(row(ID_A).isOpen());
        assertEquals(-dp(SwipeRow.ACTION_DP), row(ID_A).offset(), 1f);
        assertEquals("只是露出来，还没删", 2, records());
        SwipeRow r = row(ID_A);
        new Finger(r, r.getWidth() - dp(40), r.getHeight() / 2f).fling();
        assertEquals(1, records());
        assertFalse(lists(SHOWN_A));
        assertNotNull(find(snack(), CopyTvDelete.TD_UNDO));
    }

    @Test public void swipingAllTheWayDeletes() {
        launch(null);
        Finger f = press(ID_A).move(-row(ID_A).getWidth() * .7f, 0);
        assertTrue(texts(row(ID_A)).contains(CopyTvDelete.TD_RELEASE));
        assertEquals("松手才删", 2, records());
        f.up();
        assertEquals(1, records());
        assertFalse(lists(SHOWN_A));
    }

    /** 划过头又划回来再松手：不删。 */
    @Test public void swipingBackBeforeReleaseDoesNotDelete() {
        launch(null);
        press(ID_A).move(-row(ID_A).getWidth() * .7f, 0).move(row(ID_A).getWidth() * .68f, 0).up();
        assertEquals(2, records());
        assertFalse(row(ID_A).isOpen());
        assertEquals(0, row(ID_A).offset(), 0);
        assertFalse(texts(row(ID_A)).contains(CopyTvDelete.TD_RELEASE));
    }

    @Test public void tinySwipeSpringsBackAndSelectsNothing() {
        launch(null);
        press(ID_B).move(-dp(30), 0).up();
        assertFalse(row(ID_B).isOpen());
        assertEquals(0, row(ID_B).offset(), 0);
        assertEquals("划一下不算点了这台", ID_A, selected().tvId);
    }

    /** 快速甩一下、没过半行：只露出按钮，不会一甩就删。 */
    @Test public void quickFlingOnlyReveals() {
        launch(null);
        press(ID_A).move(-dp(60), 0, 3).fling();
        assertEquals(2, records());
        assertTrue(row(ID_A).isOpen());
    }

    /** 斜着、竖着：归列表滚动。 */
    @Test public void verticalAndDiagonalMovesScroll() {
        launch(null);
        scroll().scrollTo(0, 0);
        idle(200);
        press(ID_A).move(-dp(40), -dp(80)).up();
        assertTrue("滚动了", scroll().getScrollY() > 0);
        assertFalse(row(ID_A).isOpen());
        assertEquals(0, row(ID_A).offset(), 0);
    }

    /** 页面不用滚动时，先竖着再横着、或斜得厉害，也不算划。 */
    @Test @Config(qualifiers = "w384dp-h2000dp-xhdpi") public void sloppyMovesAreNotSwipesEvenWithoutScrolling() {
        launch(null);
        assertFalse("这一页放得下", scroll().canScrollVertically(1) || scroll().canScrollVertically(-1));
        Finger f = press(ID_A).move(0, dp(30)).move(-dp(120), 0);
        assertEquals("先竖着的整下都不算", 0, row(ID_A).offset(), 0);
        f.up();
        f = press(ID_A).move(-dp(48), dp(40));
        assertEquals("横的没有明显多过竖的", 0, row(ID_A).offset(), 0);
        f.up();
        f = press(ID_A).move(-dp(60), dp(20));
        assertTrue("差不多横着的算", row(ID_A).offset() < 0);
        f.up();
    }

    /** 从系统返回手势的地方起手：不划。 */
    @Test public void startingAtTheScreenEdgeIsLeftToTheSystem() {
        launch(null);
        android.view.WindowInsets in = new android.view.WindowInsets.Builder().setInsets(
                android.view.WindowInsets.Type.systemGestures(), android.graphics.Insets.of(dp(30), 0, dp(30), 0)).build();
        ReflectionHelpers.setField(home().getRootView().getParent(), "mLastWindowInsets", in);
        SwipeRow r = row(ID_A);
        assertEquals(dp(30), r.getRootWindowInsets().getInsets(android.view.WindowInsets.Type.systemGestures()).right);
        int[] at = new int[2];
        r.getLocationInWindow(at);
        float edge = home().getWidth() - dp(30) - at[0]; // 手势区从这里开始（行内坐标）
        new Finger(r, edge + 2, r.getHeight() / 2f).move(-dp(120), 0).up();
        assertFalse(r.isOpen());
        new Finger(r, edge - 2, r.getHeight() / 2f).move(-dp(120), 0).up();
        assertTrue("差一点不在里面的照常划", r.isOpen());
    }

    @Test public void rightSwipeDoesNothing() {
        launch(null);
        SwipeRow r = row(ID_A);
        new Finger(r, dp(60), r.getHeight() / 2f).move(dp(150), 0).up();
        assertEquals(0, r.offset(), 0);
        assertEquals(2, records());
    }

    @Test public void cancelledGestureGoesBack() {
        launch(null);
        press(ID_A).move(-row(ID_A).getWidth() * .7f, 0).cancel();
        assertEquals("系统接走了手势，不能当成松手删掉", 2, records());
        assertEquals(0, row(ID_A).offset(), 0);
    }

    @Test public void onlyOneRowOpenAndTouchingElsewhereCloses() {
        launch(null);
        press(ID_A).move(-dp(90), 0).up();
        press(ID_B).move(-dp(90), 0).up();
        assertFalse(row(ID_A).isOpen());
        assertTrue(row(ID_B).isOpen());
        SwipeRow b = row(ID_B);
        new Finger(b, dp(60), b.getHeight() / 2f).fling();
        assertFalse("点划开那一行的前面：收回去", row(ID_B).isOpen());
        assertEquals("不算选中它", ID_A, selected().tvId);

        press(ID_A).move(-dp(90), 0).up();
        new Finger(home(), dp(100), dp(30)).fling();
        assertFalse(row(ID_A).isOpen());

        press(ID_A).move(-dp(90), 0).up();
        scroll().scrollBy(0, -dp(20));
        idle(500);
        assertFalse("滚动收回", row(ID_A).isOpen());

        press(ID_A).move(-dp(90), 0).up();
        controller.pause().resume();
        idle(500);
        assertFalse(row(ID_A).isOpen());
    }

    /** 划开着的时候搜索出了结果、列表重画：接着开着。 */
    @Test public void openRowSurvivesListRefresh() {
        launch(null);
        press(ID_A).move(-dp(90), 0).up();
        SwipeRow before = row(ID_A);
        a.finishDiscovery(Collections.singletonList(B));
        idle(200);
        assertFalse("真的重画了", before == row(ID_A));
        assertTrue(row(ID_A).isOpen());
        assertEquals(-dp(SwipeRow.ACTION_DP), row(ID_A).offset(), 1f);
    }

    /** 正按着划的时候列表不重画，手底下的行不会没了。 */
    @Test public void listIsNotRedrawnUnderTheFinger() {
        launch(null);
        Finger f = press(ID_A).move(-dp(90), 0);
        SwipeRow before = row(ID_A);
        a.finishDiscovery(Collections.singletonList(B));
        assertTrue(before == row(ID_A));
        f.up();
        idle(600);
        assertFalse("松手以后补画", before == row(ID_A));
    }

    @Test public void foundOnlyTvHasNoTrashAndDoesNotSwipe() {
        launch(null);
        assertNull(find(list(), Copy.f(CopyTvDelete.TD_ICON, SHOWN_NEW)));
        assertNull(row(ID_C));
    }

    // ---------------- 多选 ----------------

    @Test public void manageTicksInsteadOfSelectingAndDeletesAfterAsking() {
        launch(null);
        click(list(), CopyTvDelete.TD_MANAGE);
        String shown = texts(list());
        assertTrue(shown, shown.contains(CopyTvDelete.TD_ROW_FOUND));
        assertFalse("多选时没有垃圾桶", shown.contains(Copy.f(CopyTvDelete.TD_ICON, SHOWN_A)));
        assertNull(find(home(), Copy.P_CTA_START));
        assertFalse(manage().button.isEnabled());
        click(list(), SHOWN_B);
        assertEquals("勾选不是选中", ID_A, selected().tvId);
        assertEquals("删除（1）", plain(manage().button.getText()));
        click(list(), SHOWN_A);
        assertNotNull(find(list(), CopyTvDelete.TD_NONE));
        manage().button.performClick();
        assertTrue(texts(dialog()), texts(dialog()).contains(Copy.f(CopyTvDelete.TD_ASK_2, SHOWN_A, SHOWN_B)));
        assertEquals("点了确认才删", 2, records());
        click(dialog(), CopyTvDelete.TD_DELETE);
        assertEquals(0, records());
        assertFalse(manage().on());
        assertTrue(texts(snack()).contains(Copy.f(CopyTvDelete.TD_DONE_N, 2)));
        click(snack(), CopyTvDelete.TD_UNDO);
        assertEquals(2, records());
        assertEquals(ID_A, DeviceHistory.load(ctx()).get(0).tvId);
    }

    @Test public void askNamesTwoAndCountsTheRest() {
        DeviceHistory.remember(ctx(), NEW.name, NEW.host, NEW.port, NEW.tvId);
        launch(null);
        click(list(), CopyTvDelete.TD_MANAGE);
        click(list(), CopyTvDelete.TD_ALL);
        manage().button.performClick();
        assertTrue(texts(dialog()), texts(dialog()).contains(Copy.f(CopyTvDelete.TD_ASK_N, SHOWN_NEW, SHOWN_A, 3)));
        click(dialog(), CopyTvDelete.TD_ASK_CANCEL);
        assertEquals(3, records());
        assertTrue("取消了还在多选，勾也在", manage().on());
        assertEquals("删除（3）", plain(manage().button.getText()));
        click(list(), CopyTvDelete.TD_NONE);
        assertFalse(manage().button.isEnabled());
    }

    @Test public void longPressEntersWithThatRowTicked() {
        launch(null);
        clickable(list(), SHOWN_B).performLongClick();
        idle(200);
        assertTrue(manage().on());
        assertEquals("删除（1）", plain(manage().button.getText()));
        assertTrue(info(clickable(list(), SHOWN_B)).isChecked());
        assertFalse(info(clickable(list(), SHOWN_A)).isChecked());
    }

    /** 返回键：退出多选，不退出镜投。Android 13 起走系统的返回回调，按键注入走按键分发，两条都要管。 */
    @Test public void backLeavesManageNotTheApp() {
        launch(null);
        click(list(), CopyTvDelete.TD_MANAGE);
        a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK));
        a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK));
        assertFalse(manage().on());
        assertFalse(a.isFinishing());
        click(list(), CopyTvDelete.TD_MANAGE);
        assertNotNull("要向系统登记", ReflectionHelpers.getField(a, "removeVdBack"));
        a.onBackPressed();
        assertFalse(manage().on());
        assertFalse(a.isFinishing());
        assertNull("退出后还给系统", ReflectionHelpers.getField(a, "removeVdBack"));
        assertNotNull("主按钮回来了", find(home(), Copy.P_CTA_START + " · " + SHOWN_A));
    }

    @Test public void ticksAndQuestionSurviveRecreate() {
        launch(null);
        clickable(list(), SHOWN_B).performLongClick();
        idle(200);
        recreate();
        assertTrue(manage().on());
        assertEquals("删除（1）", plain(manage().button.getText()));
        assertEquals(View.VISIBLE, manage().button.getVisibility());
        assertNull(dialog());
        manage().button.performClick();
        recreate();
        click(dialog(), CopyTvDelete.TD_DELETE);
        assertEquals(1, records());
        assertEquals(ID_A, DeviceHistory.load(ctx()).get(0).tvId);
    }

    /** 多选着，从桌面图标等别处开始投了：退出多选，底下换回平时的按钮。 */
    @Test public void castingEndsManageMode() {
        launch(null);
        clickable(list(), SHOWN_B).performLongClick();
        casting();
        a.refreshStatus();
        idle(200);
        assertFalse(manage().on());
        assertEquals(View.GONE, manage().button.getVisibility());
        assertNull(find(list(), CopyTvDelete.TD_PICK_TITLE));
        assertNull(ReflectionHelpers.getField(a, "removeVdBack"));
    }

    /** 问的时候开始投其中一台：那台不删，别的照删。 */
    @Test public void castStartedWhileAskingIsSpared() {
        launch(null);
        click(list(), CopyTvDelete.TD_MANAGE);
        click(list(), CopyTvDelete.TD_ALL);
        manage().button.performClick();
        casting();
        click(dialog(), CopyTvDelete.TD_DELETE);
        assertEquals(1, records());
        assertEquals(ID_A, DeviceHistory.load(ctx()).get(0).tvId);
        assertFalse("开始投屏就退出多选", manage().on());
    }

    // ---------------- 读屏 ----------------

    private static AccessibilityNodeInfo info(View v) {
        return v.createAccessibilityNodeInfo();
    }

    @Test public void screenReaderCanDeleteWithoutSwiping() {
        launch(null);
        View r = clickable(list(), SHOWN_A);
        AccessibilityNodeInfo.AccessibilityAction action = null;
        for (AccessibilityNodeInfo.AccessibilityAction x : info(r).getActionList()) {
            if (x.getId() == R.id.action_delete_tv) action = x;
        }
        assertNotNull(action);
        assertEquals(CopyTvDelete.TD_DELETE, action.getLabel().toString());
        assertTrue(r.performAccessibilityAction(R.id.action_delete_tv, null));
        idle(500);
        assertEquals(1, records());
    }

    @Test public void manageRowsAreCheckBoxesToScreenReaders() {
        launch(null);
        click(list(), CopyTvDelete.TD_MANAGE);
        View r = clickable(list(), SHOWN_A);
        assertEquals("android.widget.CheckBox", info(r).getClassName());
        assertTrue(info(r).isCheckable());
        assertEquals(CopyTvDelete.TD_UNCHECKED, r.getStateDescription());
        r.performClick();
        assertEquals(CopyTvDelete.TD_CHECKED, r.getStateDescription());
        assertTrue("没重画，焦点不会丢", r.isAttachedToWindow());
    }

    /** 点得准：垃圾桶至少 48dp 见方。 */
    @Test public void trashIsBigEnough() {
        launch(null);
        View bin = clickable(list(), Copy.f(CopyTvDelete.TD_ICON, SHOWN_A));
        assertTrue(bin.getWidth() >= dp(48) && bin.getHeight() >= dp(48));
    }

    // ---------------- 桌面图标 ----------------

    /** 菜单换成下一台；桌面上单独放的变灰、写已失效，点它仍打开镜投说明；撤销后原样。 */
    @Test public void shortcutsFollow() {
        ShortcutManager sm = ctx().getSystemService(ShortcutManager.class);
        shadowOf(sm).setIsRequestPinShortcutSupported(true);
        launch(null);
        CastShortcuts.requestPin(a, DeviceHistory.load(ctx()).get(0), ok -> { });
        idle(200);
        CastShortcuts.sync(ctx());
        String label = sm.getPinnedShortcuts().get(0).getShortLabel().toString();
        assertEquals(SHOWN_A, label);
        trash(SHOWN_A);
        assertEquals("投到 " + SHOWN_B, sm.getDynamicShortcuts().get(0).getLongLabel().toString());
        ShortcutInfo off = sm.getPinnedShortcuts().get(0);
        assertEquals("已失效 " + SHOWN_A, off.getShortLabel().toString());
        assertEquals("灰的", R.drawable.ic_shortcut_cast_off, icon(off));
        assertEquals("菜单里的还是彩色", R.drawable.ic_shortcut_cast, icon(sm.getDynamicShortcuts().get(0)));
        assertTrue(off.isEnabled());
        CastShortcuts.sync(ctx());
        assertEquals("不会一直往前加", "已失效 " + SHOWN_A, sm.getPinnedShortcuts().get(0).getShortLabel().toString());
        assertFalse(CastShortcuts.isPinned(CastShortcuts.Ref.of(DeviceHistory.load(ctx()).get(0))));

        click(snack(), CopyTvDelete.TD_UNDO);
        assertEquals(label, sm.getPinnedShortcuts().get(0).getShortLabel().toString());
        assertEquals("撤销后又是彩色", R.drawable.ic_shortcut_cast, icon(sm.getPinnedShortcuts().get(0)));
        assertEquals("投到 " + SHOWN_A, sm.getDynamicShortcuts().get(0).getLongLabel().toString());
    }

    private static int icon(ShortcutInfo s) {
        android.graphics.drawable.Icon i = ReflectionHelpers.callInstanceMethod(s, "getIcon");
        return i.getResId();
    }

    // ---------------- 收回以后 ----------------

    /** 划开的那行收回去了：之后列表重画（搜索刷新、点选中）都不能自己又划开。 */
    private void staysClosed(String how) {
        idle(600);
        assertFalse(how, row(ID_B).isOpen());
        for (int i = 0; i < 2; i++) {
            SwipeRow before = row(ID_B);
            a.finishDiscovery(i == 0 ? Collections.singletonList(A) : java.util.Arrays.asList(A, B, NEW));
            idle(600);
            assertFalse(how + "：真的重画了", before == row(ID_B));
            assertFalse(how + "：重画后又划开了", row(ID_B).isOpen());
            assertEquals(how, 0, row(ID_B).offset(), 0);
        }
        SwipeRow r = row(ID_B);
        new Finger(r, dp(60), r.getHeight() / 2f).fling();
        assertEquals(how + "：点一下就是选中", ID_B, selected().tvId);
        assertFalse(how + "：选中后又划开了", row(ID_B).isOpen());
        assertEquals(how, 0, row(ID_B).offset(), 0);
        r = row(ID_A);
        new Finger(r, dp(60), r.getHeight() / 2f).fling();
        assertEquals(ID_A, selected().tvId);
    }

    @Test public void closedRowStaysClosedAfterRedraw() {
        launch(null);
        press(ID_B).move(-dp(30), 0).up();
        staysClosed("划一点松手弹回");

        press(ID_B).move(-dp(90), 0).up();
        assertTrue(row(ID_B).isOpen());
        SwipeRow r = row(ID_B);
        new Finger(r, dp(60), r.getHeight() / 2f).fling();
        staysClosed("点前面收回");

        press(ID_B).move(-dp(90), 0).up();
        assertTrue(row(ID_B).isOpen());
        r = row(ID_B);
        new Finger(r, dp(60), r.getHeight() / 2f).move(dp(90), 0).up();
        staysClosed("往右划回");

        press(ID_B).move(-dp(60), 0).cancel();
        staysClosed("系统接走手势");
    }

    /** 收回的是别的行，正划开着的那行不受影响。 */
    @Test public void closingAnotherRowDoesNotForgetTheOpenOne() {
        launch(null);
        press(ID_A).move(-dp(90), 0).up();
        manage().onSwipeClosed(row(ID_B));
        a.finishDiscovery(Collections.singletonList(B));
        idle(600);
        assertTrue(row(ID_A).isOpen());
    }

    // ---------------- 正在用的不能删、撤销什么时候作废 ----------------

    private static TvList.Item item(DeviceDiscovery.Found f) {
        return new TvList.Item(Target.of(f.name, f.host, f.port), f.tvId, true, true);
    }

    /** 正在从甲切换到乙：两台都不能删。 */
    @Test public void tvBeingSwitchedToCannotBeDeleted() {
        casting();
        MirrorSession s = MirrorService.session();
        // 假会话没有控制线程，切换这一步直接放进去
        Class<?> sw = ReflectionHelpers.loadClass(getClass().getClassLoader(), MirrorSession.class.getName() + "$Switch");
        ReflectionHelpers.setField(s, "sw", ReflectionHelpers.callConstructor(sw,
                ReflectionHelpers.ClassParameter.from(int.class, 1),
                ReflectionHelpers.ClassParameter.from(Target.class, Target.of(B.name, B.host, B.port)),
                ReflectionHelpers.ClassParameter.from(RetryPolicy.class, new RetryPolicy(0))));
        assertNotNull("真的在切换", s.status().switching);
        launch(null);
        assertTrue(a.tvBusy(item(B)));
        a.deleteTvs(java.util.Arrays.asList(item(A), item(B)));
        assertEquals(2, records());
    }

    /** 只投一个 App 还在准备的那台也不能删。 */
    @Test public void tvBeingPreparedForSingleAppCannotBeDeleted() {
        launch(null);
        VdPages pages = ReflectionHelpers.getField(a, "vdPages");
        ReflectionHelpers.setField(pages, "prepTarget", Target.of(B.name, B.host, B.port));
        a.deleteTvs(Collections.singletonList(item(B)));
        assertEquals(2, records());
        ReflectionHelpers.setField(pages, "prepTarget", null);
        a.deleteTvs(Collections.singletonList(item(B)));
        assertEquals(1, records());
    }

    /** 删了乙，再切换到另一台：次序要变，不能再撤销。 */
    @Test public void switchingTvSettlesTheDelete() {
        casting();
        launch(null);
        a.deleteTvs(Collections.singletonList(item(B)));
        assertNotNull(TvDelete.undo(SystemClock.elapsedRealtime()));
        ReflectionHelpers.callInstanceMethod(a, "confirmSwitch",
                ReflectionHelpers.ClassParameter.from(Target.class, Target.of(NEW.name, NEW.host, NEW.port)));
        idle(300);
        assertNotNull("只是问，还能撤销", TvDelete.undo(SystemClock.elapsedRealtime()));
        click(dialog(), SessionUi.ask(MirrorService.session().status(), Target.of(NEW.name, NEW.host, NEW.port), t -> "").ok);
        assertNull(TvDelete.undo(SystemClock.elapsedRealtime()));
    }

    /** 手动输入刚删的那台的地址：又可以显示。 */
    @Test public void typingItsAddressShowsItAgain() {
        launch(null);
        trash(SHOWN_A);
        List<DeviceDiscovery.Found> found = Collections.singletonList(A);
        assertTrue(TvDelete.visible(ctx(), found).isEmpty());
        ReflectionHelpers.callInstanceMethod(a, "showAddressPanel",
                ReflectionHelpers.ClassParameter.from(String.class, A.host), ReflectionHelpers.ClassParameter.from(int.class, -1),
                ReflectionHelpers.ClassParameter.from(int.class, -1), ReflectionHelpers.ClassParameter.from(boolean.class, false));
        idle(300);
        PhonePanels.Address panel = ReflectionHelpers.getField(a, "address");
        panel.field.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_GO);
        idle(300);
        assertEquals(found, TvDelete.visible(ctx(), found));
    }

    /** 从图标进来留下的「没找到」说的就是删掉的那台：一起收掉；说别的电视的留着。 */
    @Test public void notFoundCardOfDeletedTvGoesAway() {
        launch(null);
        HomeShortcut.post(HomeShortcut.Kind.NOT_FOUND, CastShortcuts.Ref.of(DeviceHistory.load(ctx()).get(0)), SHOWN_A);
        a.deleteTvs(Collections.singletonList(item(B)));
        assertNotNull(HomeShortcut.notice());
        a.deleteTvs(Collections.singletonList(item(A)));
        assertNull(HomeShortcut.notice());
    }

    /** 确认的时候第一台已经不在了、只删掉第二台：提示写真删掉的那台。 */
    @Test public void messageNamesTheTvReallyDeleted() {
        launch(null);
        a.deleteTvs(java.util.Arrays.asList(item(NEW), item(B)));
        idle(300);
        assertTrue(texts(snack()), texts(snack()).contains(Copy.f(CopyTvDelete.TD_DONE, SHOWN_B)));
    }
}
