package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;

/** 等待页面板里的「记住的手机」（BEHAVIOR-SPEC 第 59 节）：逐台忘、全部忘、取消、防误按、滚动、切走再回来。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class PhonesPageTest {
    private static final int OK = KeyEvent.KEYCODE_DPAD_CENTER;
    private static final int UP = KeyEvent.KEYCODE_DPAD_UP;
    private static final int DOWN = KeyEvent.KEYCODE_DPAD_DOWN;
    private static final int BACK = KeyEvent.KEYCODE_BACK;

    private ActivityController<MainActivity> page;
    private TrustStore store;

    @Before
    public void setUp() {
        MirrorHub.resetTakeoverForTest();
    }

    @After
    public void tearDown() {
        page.pause().stop().destroy();
        FixedNics.restore();
        MirrorHub.resetTakeoverForTest();
    }

    /** 打开说明面板；名字按「最近用过的在前」给，id 是 phone-0、phone-1… */
    private void open(String... names) {
        openAt(0, names);
    }

    /** 同上，上次投屏都记成 wall。 */
    private void openAt(long wall, String... names) {
        store = new TrustStore(new TextStorage.Memory(), "tv-test-1");
        for (int i = names.length - 1; i >= 0; i--) store.remember("phone-" + i, names[i], "", wall);
        page = Robolectric.buildActivity(MainActivity.class).setup();
        MirrorHub.useTrustStore(store);
        press(OK);
        assertTrue(helpShown());
    }

    private void openMany(int n) {
        String[] names = new String[n];
        for (int i = 0; i < n; i++) names[i] = "手机" + (char) ('A' + i);
        open(names);
    }

    private void key(int action, int key, int repeat) {
        long now = SystemClock.uptimeMillis();
        page.get().dispatchKeyEvent(new KeyEvent(now, now, action, key, repeat));
    }

    private void press(int key) {
        key(KeyEvent.ACTION_DOWN, key, 0);
        key(KeyEvent.ACTION_UP, key, 0);
        idle(20);
    }

    /** 等「确认」亮起来再按。 */
    private void pressArmed() {
        idle(PhonesPage.ARM_MS);
        press(OK);
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    private static List<String> left() {
        List<String> l = new ArrayList<String>();
        for (TrustStore.Item p : MirrorHub.PHONES.list()) l.add(p.id);
        return l;
    }

    private boolean shows(String text) {
        return find(page.get().getWindow().getDecorView(), text) != null;
    }

    /** 面板停在按键说明（等待页底行也有「遥控器怎么用」几个字，不能拿它认）。 */
    private boolean helpShown() {
        return shows("画面填充方式");
    }

    private static TextView find(View v, String text) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (v instanceof TextView && ((TextView) v).getText().toString().contains(text)) return (TextView) v;
        if (!(v instanceof ViewGroup)) return null;
        for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) {
            TextView t = find(((ViewGroup) v).getChildAt(i), text);
            if (t != null) return t;
        }
        return null;
    }

    /** 选中的那行写着什么；没选中任何一行为 null。 */
    private String selected() {
        List<TextView> on = new ArrayList<TextView>();
        collectInk(page.get().getWindow().getDecorView(), on);
        return on.isEmpty() ? null : on.get(0).getText().toString();
    }

    private static void collectInk(View v, List<TextView> out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof TextView && ((TextView) v).getCurrentTextColor() == TvTokens.Colors.INK) out.add((TextView) v);
        if (!(v instanceof ViewGroup)) return;
        for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) collectInk(((ViewGroup) v).getChildAt(i), out);
    }

    @Test
    public void forgetsOnlyTheChosenPhone() {
        open("甲", "乙", "丙");
        assertTrue(shows("看记住的手机（3 台）"));
        press(DOWN);
        assertTrue(shows("记住的手机"));
        assertFalse("说明收起来了", helpShown());
        assertEquals("最近用过的在前，先选中它", "甲", selected());
        press(DOWN);
        assertEquals("乙", selected());
        press(OK);
        assertTrue(shows("忘掉这台手机？"));
        assertTrue("问的是哪一台", shows("乙"));
        assertEquals("问的时候还没动", 3, left().size());
        pressArmed();
        assertEquals(Arrays.asList("phone-0", "phone-2"), left());
        assertTrue(shows("已忘掉「乙」"));
        assertNull("忘完谁都不选", selected());
        press(DOWN);
        assertEquals("往下是它后面那台", "丙", selected());
        press(BACK);
        assertTrue("回到说明，台数跟着变", shows("看记住的手机（2 台）"));
        assertFalse(shows("已忘掉"));
        press(BACK);
        assertFalse(helpShown());
        assertFalse(page.get().isFinishing());
    }

    /** 旧码作废了，屏幕上的码当场换新的；只是看看、取消，不换。 */
    @Test
    public void forgettingChangesTheCodeAtOnce() {
        open("甲", "乙");
        DiscoveryQrRefresh qr = org.robolectric.util.ReflectionHelpers.getField(page.get(), "qr");
        java.util.List<String> ip = java.util.Collections.singletonList("10.0.0.98");
        String before = qr.update(SystemClock.elapsedRealtime(), ip, 27183);
        assertNotNull(before);
        press(DOWN);
        press(OK);
        press(BACK);
        assertEquals(before, qr.update(SystemClock.elapsedRealtime(), ip, 27183));
        press(OK);
        pressArmed();
        assertNotEquals(before, qr.update(SystemClock.elapsedRealtime(), ip, 27183));
    }

    @Test
    public void upAfterForgettingPicksThePhoneAbove() {
        open("甲", "乙", "丙");
        press(DOWN);
        press(DOWN);
        press(OK);
        pressArmed();
        press(UP);
        assertEquals("甲", selected());
    }

    /** 忘掉最后一台手机以后，按一下「下」先落到新的最后一台，「全部忘掉」要再按一下：照「下、确认、确认」往下忘的人不会一下问到全部。 */
    @Test
    public void downAfterForgettingTheLastPhoneStopsAtAPhone() {
        open("甲", "乙", "丙");
        press(DOWN);
        press(DOWN);
        press(DOWN);
        assertEquals("丙", selected());
        press(OK);
        pressArmed();
        press(DOWN);
        assertEquals("乙", selected());
        press(DOWN);
        assertEquals("全部忘掉（2 台）", selected());
    }

    /** 名单开着、正问着的时候，名单在后台变了（别的手机投了一次排到最前、又多记了一台）：忘掉的仍是画面上那台。 */
    @Test
    public void listChangingMeanwhileForgetsThePhoneOnScreen() {
        open("甲", "乙", "丙");
        press(DOWN);
        press(DOWN);
        assertEquals("乙", selected());
        store.touch("phone-2", "丙", 0);
        store.remember("phone-9", "新来的", "", 0);
        press(OK);
        assertTrue(shows("乙"));
        store.touch("phone-0", "甲", 0);
        pressArmed();
        assertEquals(3, left().size());
        assertFalse(left().contains("phone-1"));
    }

    /**
     * 等待页要把电视现在的时间交给名单，不然永远写不出「今天」。
     * 页面用的 System.currentTimeMillis() 在这里拨不动，是电脑的真实时间，所以上次投屏也记成此刻，不写死日期。
     */
    @Test
    public void pageTellsTheListWhatDayItIs() {
        long now = System.currentTimeMillis();
        FixedNics.wifi();
        openAt(now, "甲");
        press(DOWN);
        if (shows("上次投屏：今天 ")) return;
        // 只有跑到一半正好过了零点，才可以是「昨天」
        String after = WaitingPage.phoneWhen(now, System.currentTimeMillis(), TimeZone.getDefault());
        assertTrue(after, after.startsWith("昨天 ") && shows("上次投屏：昨天 "));
    }

    /** 还剩一台同名的：说清只忘了一台，免得以为没忘掉。 */
    @Test
    public void saysOneOfTheTwinsIsGone() {
        open("甲", "乙", "甲");
        press(DOWN);
        press(OK);
        pressArmed();
        assertEquals(Arrays.asList("phone-1", "phone-2"), left());
        assertTrue(shows("已忘掉一台「甲」"));
    }

    @Test
    public void backCancelsAndKeepsSelection() {
        open("甲", "乙");
        press(DOWN);
        press(DOWN);
        press(OK);
        idle(PhonesPage.ARM_MS);
        press(BACK);
        assertEquals("回到名单，还选着它", "乙", selected());
        assertEquals(2, left().size());
        press(BACK);
        assertTrue(helpShown());
        press(OK);
        assertFalse("这时确认是关面板", helpShown());
        assertEquals(2, left().size());
    }

    @Test
    public void lastRowForgetsAllAfterAsking() {
        open("甲", "乙");
        press(DOWN);
        press(DOWN);
        press(DOWN);
        assertEquals("全部忘掉（2 台）", selected());
        press(DOWN);
        assertEquals("到底了不绕回去", "全部忘掉（2 台）", selected());
        press(OK);
        assertTrue(shows("忘掉全部 2 台手机？"));
        press(BACK);
        assertEquals(2, left().size());
        press(OK);
        pressArmed();
        assertEquals(0, left().size());
        assertTrue(shows("已全部忘掉"));
        assertTrue(shows("现在没有记住的手机"));
        press(DOWN);
        press(OK);
        assertTrue("空名单上按什么都没事", shows("现在没有记住的手机"));
        press(BACK);
        assertFalse("说明里也没有这一行了", shows("看记住的手机"));
    }

    /** 忘掉唯一的一台：名单空了，不会再问「全部忘掉」。 */
    @Test
    public void forgettingTheOnlyPhone() {
        open("甲");
        press(DOWN);
        press(OK);
        pressArmed();
        assertTrue(shows("已忘掉「甲」"));
        assertTrue(shows("现在没有记住的手机"));
        assertFalse(shows("全部忘掉"));
    }

    @Test
    public void nothingToForget() {
        open();
        assertFalse(shows("记住的手机"));
        press(DOWN);
        assertFalse(shows("记住的手机"));
        assertTrue(helpShown());
    }

    /** 按住「确认」不放：问出来就停在那儿。松手以后等它亮了再按才算。 */
    @Test
    public void holdingConfirmForgetsNothing() {
        openMany(3);
        press(DOWN);
        key(KeyEvent.ACTION_DOWN, OK, 0);
        idle(500);
        for (int i = 1; i <= 100; i++) {
            key(KeyEvent.ACTION_DOWN, OK, i);
            idle(50);
        }
        key(KeyEvent.ACTION_UP, OK, 0);
        assertTrue(shows("忘掉这台手机？"));
        assertTrue(shows("稍等，等「确认」亮了再按"));
        assertEquals(3, left().size());
        idle(FirstVisitActivity.EARLY_GAP_MS);
        assertFalse(shows("稍等"));
        press(OK);
        assertEquals(2, left().size());
    }

    /** 「确认」亮了以后才到的重复键（按住时第一下重复来得晚）也不算，还要重新等。 */
    @Test
    public void repeatAfterArmingDoesNotCount() {
        openMany(2);
        press(DOWN);
        key(KeyEvent.ACTION_DOWN, OK, 0);
        idle(PhonesPage.ARM_MS + 100);
        key(KeyEvent.ACTION_DOWN, OK, 1);
        assertEquals(2, left().size());
        assertTrue(shows("稍等"));
    }

    /** 连按「确认」：间隔再怎么变，也最多忘掉选中的那一台。 */
    @Test
    public void mashingConfirmNeverForgetsASecondPhone() {
        for (int gap : new int[] {80, 300, 550, 700, 1100, 2000}) {
            if (page != null) tearDown();
            openMany(5);
            press(DOWN);
            for (int i = 0; i < 40; i++) {
                press(OK);
                idle(gap - 20);
            }
            if (gap < FirstVisitActivity.EARLY_GAP_MS) assertEquals("间隔 " + gap, 5, left().size());
            else assertEquals("间隔 " + gap, Arrays.asList("phone-1", "phone-2", "phone-3", "phone-4"), left());
        }
    }

    /** 主线程卡住时，问出来之前按的那几下会晚到：按按下的时刻算，不算数。 */
    @Test
    public void latePressesFromBeforeTheQuestionDoNotCount() {
        openMany(2);
        press(DOWN);
        press(OK);
        long asked = SystemClock.uptimeMillis();
        idle(PhonesPage.ARM_MS + 100);
        page.get().dispatchKeyEvent(new KeyEvent(asked, asked + 10, KeyEvent.ACTION_DOWN, OK, 0));
        assertEquals(2, left().size());
    }

    /** 按住「下」能一直往下翻，但停在最后一台手机上，不会滑到「全部忘掉」；进名单的那一下按住也不翻。 */
    @Test
    public void holdingDownScrollsButStopsAtLastPhone() {
        openMany(20);
        key(KeyEvent.ACTION_DOWN, DOWN, 0);
        for (int i = 1; i < 20; i++) {
            idle(50);
            key(KeyEvent.ACTION_DOWN, DOWN, i);
        }
        key(KeyEvent.ACTION_UP, DOWN, 0);
        assertEquals("手机A", selected());
        assertTrue(shows("下面还有 14 台"));
        assertFalse(shows("上面还有"));
        key(KeyEvent.ACTION_DOWN, DOWN, 0);
        for (int i = 1; i < 200; i++) {
            idle(50);
            key(KeyEvent.ACTION_DOWN, DOWN, i);
            if (i == 6) assertTrue("一行一行挪，不是一下到底：" + selected(), "手机D".compareTo(selected()) >= 0);
        }
        key(KeyEvent.ACTION_UP, DOWN, 0);
        assertEquals("手机T", selected());
        assertTrue(shows("上面还有 14 台"));
        assertTrue(shows("下面还有「全部忘掉」"));
        press(DOWN);
        assertEquals("全部忘掉（20 台）", selected());
        assertFalse(shows("下面还有"));
        for (int i = 0; i < 25; i++) press(UP);
        assertEquals("手机A", selected());
        assertEquals(20, left().size());
    }

    /** 选中的那行一直在看得见的六行里。 */
    @Test
    public void selectionStaysInView() {
        openMany(20);
        press(DOWN);
        for (int i = 0; i < 41; i++) {
            TextView t = find(page.get().getWindow().getDecorView(), selected());
            View row = (View) t.getParent();
            View rows = (View) row.getParent();
            View window = (View) rows.getParent();
            idle(20);
            float y = row.getTop() + rows.getTranslationY();
            assertTrue(selected() + " 在 " + y, y >= 0 && y + row.getHeight() <= window.getHeight());
            press(i < 20 ? DOWN : UP);
        }
    }

    @Test
    public void otherKeysDoNothing() {
        open("甲", "乙");
        press(DOWN);
        press(KeyEvent.KEYCODE_DPAD_LEFT);
        press(KeyEvent.KEYCODE_DPAD_RIGHT);
        assertEquals("甲", selected());
        press(OK);
        idle(PhonesPage.ARM_MS);
        press(DOWN);
        press(KeyEvent.KEYCODE_DPAD_LEFT);
        assertTrue(shows("忘掉这台手机？"));
        press(KeyEvent.KEYCODE_MENU);
        assertEquals("菜单和返回一样", "甲", selected());
        assertEquals(2, left().size());
    }

    /** 问到一半切走、被系统浮层盖住：回来是等待页，再打开从头开始，这时按「确认」忘不了手机。 */
    @Test
    public void leavingStartsOver() {
        for (int i = 0; i < 2; i++) {
            if (page != null) tearDown();
            open("甲", "乙");
            press(DOWN);
            press(DOWN);
            press(OK);
            idle(PhonesPage.ARM_MS);
            if (i == 0) page.pause().resume();
            else page.windowFocusChanged(false).windowFocusChanged(true);
            assertFalse(shows("忘掉这台手机？"));
            assertFalse(helpShown());
            press(OK);
            assertTrue(shows("看记住的手机（2 台）"));
            press(DOWN);
            assertEquals("甲", selected());
            assertEquals(2, left().size());
        }
    }

    /** 问到一半变暗：叫醒那一下不算确认，面板从头开始。 */
    @Test
    public void dimmingStartsOver() {
        open("甲", "乙");
        press(DOWN);
        press(OK);
        idle(TvTokens.Dim.DIM_AFTER_MS + 2000);
        press(OK);
        assertFalse(shows("忘掉这台手机？"));
        assertFalse(helpShown());
        assertEquals(2, left().size());
        press(OK);
        press(DOWN);
        assertEquals("甲", selected());
    }

    private static TrustStore.Item item(String name, long wall) {
        return new TrustStore.Item("x", name, wall);
    }

    /** 同名的靠时间分；时间也一样（或都没记下时间）的，写第几台。 */
    @Test
    public void whensTellSameNamesApart() {
        openMany(1);
        TimeZone tz = TimeZone.getTimeZone("GMT+8");
        long now = 1797940800000L; // 2026-12-22 20:00 GMT+8
        long h = 3600000L;
        assertEquals(Arrays.asList("上次投屏：今天 19:00", "上次投屏：昨天 20:00", "上次投屏：昨天 19:00",
                "上次投屏：12 月 12 日 20:00", "上次投屏：2025 年 12 月 22 日 20:00"),
                PhonesPage.whens(Arrays.asList(item("甲", now - h), item("甲", now - 24 * h), item("甲", now - 25 * h),
                        item("乙", now - 240 * h), item("", now - 365 * 24 * h)), now, tz));
        assertEquals(Arrays.asList("上次投屏：不知道时间 · 同名第 1 台", "上次投屏：不知道时间", "上次投屏：不知道时间 · 同名第 2 台"),
                PhonesPage.whens(Arrays.asList(item("甲", 0), item("乙", 0), item("甲", 0)), now, tz));
        assertEquals("现在的时间不可信：写全日期", Arrays.asList("上次投屏：2026 年 12 月 22 日 19:00"),
                PhonesPage.whens(Arrays.asList(item("甲", now - h)), 0, tz));
        assertEquals("带年份的同名：省掉前面几个字才放得下", Arrays.asList("2026 年 12 月 22 日 19:00 · 同名第 1 台",
                "2026 年 12 月 22 日 19:00 · 同名第 2 台"),
                PhonesPage.whens(Arrays.asList(item("甲", now - h), item("甲", now - h)), 0, tz));
        assertEquals("比现在还晚（电视时间往回跳过）：写全日期，不当成今天",
                Arrays.asList("上次投屏：2026 年 12 月 22 日 22:00", "上次投屏：今天 20:01"),
                PhonesPage.whens(Arrays.asList(item("甲", now + 2 * h), item("乙", now + 60000)), now, tz));
    }
}
