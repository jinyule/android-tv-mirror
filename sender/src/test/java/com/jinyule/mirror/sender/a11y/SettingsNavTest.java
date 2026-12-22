package com.jinyule.mirror.sender.a11y;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.a11y.SettingsNav.Action;
import com.jinyule.mirror.sender.a11y.SettingsNav.Goal;
import com.jinyule.mirror.sender.a11y.SettingsNav.Kind;
import com.jinyule.mirror.sender.a11y.SettingsNav.Page;

import org.junit.Test;

/** 「让镜投帮你点」在系统设置里每一步怎么点（OriginOS 的样子照 Mika 的处理和真机截图的结构造）。 */
public class SettingsNavTest {
    private static final String S = "com.android.settings";

    private static UiNode.Builder text(String t) {
        return UiNode.node().text(t).cls("android.widget.TextView");
    }

    /** 设置里常见的一行：可点的容器，里面标题 + 摘要。 */
    private static UiNode.Builder row(String title, String id) {
        return UiNode.node().clickable(true).cls("android.widget.LinearLayout").id(id == null ? null : S + ":id/" + id)
                .add(text(title).id(S + ":id/title")).add(text("说明").id(S + ":id/summary"));
    }

    private static Page page(String title, UiNode.Builder... kids) {
        UiNode.Builder list = UiNode.node().cls("androidx.recyclerview.widget.RecyclerView");
        for (UiNode.Builder k : kids) list.add(k);
        UiNode.Builder root = UiNode.node().pkg(S).cls("android.widget.FrameLayout").add(list);
        return new Page(title, root.build(), S);
    }

    /** 假时钟：连续多久看到同一个样子由用例自己拨。 */
    private long now = 1_000;

    private SettingsNav nav(Goal g) {
        return new SettingsNav(g, SettingsNav.Labels.defaults(), () -> now);
    }

    /** OriginOS 的无线调试开关行：可勾选、可点的容器，里面文字 + switch_btn。 */
    private static UiNode.Builder originSwitch(boolean on) {
        return UiNode.node().clickable(true).checkable(true).checked(on).cls("android.widget.LinearLayout")
                .add(text("无线调试"))
                .add(UiNode.node().id(S + ":id/switch_btn").cls("android.view.View").bounds(600, 10, 680, 40));
    }

    @Test
    public void tapsBuildNumberUntilDeveloperOptionsOn() {
        SettingsNav n = nav(Goal.PAIR);
        Page about = page("关于手机", row("型号", null), row("软件版本号", "build_number"));
        for (int i = 1; i <= 7; i++) {
            Action a = n.next(about, false, false);
            assertEquals(Kind.CLICK, a.kind);
            assertEquals("软件版本号", a.node.children.get(0).text);
        }
        assertEquals(7, n.versionTaps());
        // 打开了：去无线调试
        assertEquals(Kind.OPEN_WIRELESS, n.next(about, true, false).kind);
    }

    @Test
    public void stopsTappingAtCapAndWaitsForPassword() {
        SettingsNav n = nav(Goal.DEV);
        Page about = page("关于手机", row("软件版本号", null));
        for (int i = 0; i < SettingsNav.MAX_VERSION_TAPS; i++) assertEquals(Kind.CLICK, n.next(about, false, null).kind);
        for (int i = 0; i < 20; i++) assertEquals(Kind.WAIT, n.next(about, false, null).kind);
        // 锁屏密码页：停手等用户
        Page pin = page(null, UiNode.node().password(true).cls("android.widget.EditText"));
        assertEquals(Kind.CONFIRM, n.next(pin, false, null).kind);
        assertEquals(Kind.DONE, n.next(about, true, null).kind);
    }

    @Test
    public void goesThroughSystemManagementToAboutPhone() {
        SettingsNav n = nav(Goal.DEV);
        Page home = page("设置", row("WLAN", null), row("系统管理", null));
        Action a = n.next(home, false, null);
        assertEquals(Kind.CLICK, a.kind);
        assertEquals("系统管理", a.node.children.get(0).text);
        Page sys = page("系统管理", row("日期与时间", null), row("关于手机", null));
        assertEquals("关于手机", n.next(sys, false, null).node.children.get(0).text);
    }

    @Test
    public void givesUpWhenNothingToTap() {
        SettingsNav n = nav(Goal.DEV);
        Page empty = page("关于手机", row("型号", null));
        Action a = null;
        for (int i = 0; i < SettingsNav.MAX_IDLE; i++) a = n.next(empty, false, null);
        assertEquals(Kind.FAIL, a.kind);
    }

    @Test
    public void scrollsBeforeGivingUp() {
        SettingsNav n = nav(Goal.DEV);
        UiNode.Builder list = UiNode.node().scrollable(true).add(row("型号", null));
        Page p = new Page("关于手机", UiNode.node().pkg(S).add(list).build(), S);
        assertEquals(Kind.SCROLL, n.next(p, false, null).kind);
    }

    @Test
    public void dialogMeansConfirmNotClick() {
        SettingsNav n = nav(Goal.WD);
        Page dialog = page("无线调试", text("允许？").id("android:id/alertTitle"), row("允许", "button1"));
        assertEquals(Kind.CONFIRM, n.next(dialog, true, false).kind);
    }

    @Test
    public void developerOptionsOpensWirelessRow() {
        SettingsNav n = nav(Goal.WD);
        Page dev = page("开发者选项", row("USB 调试", null), row("无线调试", "toggle_adb_wireless"));
        Action a = n.next(dev, true, false);
        assertEquals(Kind.CLICK, a.kind);
        assertEquals("无线调试", a.node.children.get(0).text);
    }

    @Test
    public void originSwitchIsTouchedThroughSwitchBtnOnce() {
        SettingsNav n = nav(Goal.PAIR);
        Page wd = page("无线调试", originSwitch(false), row("使用二维码配对设备", null), row("使用配对码配对设备", null));
        assertEquals(Kind.WAIT, n.next(wd, true, false).kind);
        Action tap = n.next(wd, true, false);
        assertEquals(Kind.TAP, tap.kind);
        assertEquals("switch_btn", tap.node.shortId());
        assertTrue(n.switchTapped());
        // 拨过一次就不再拨（系统可能在问「允许此网络」）
        assertEquals(Kind.WAIT, n.next(wd, true, false).kind);
    }

    @Test
    public void pairRowClickedAfterTwoStableLooks() {
        SettingsNav n = nav(Goal.PAIR);
        Page wd = page("无线调试", originSwitch(true), row("使用二维码配对设备", null), row("使用配对码配对设备", null));
        assertEquals(Kind.WAIT, n.next(wd, true, true).kind);
        Action a = n.next(wd, true, true);
        assertEquals(Kind.CLICK, a.kind);
        assertEquals("使用配对码配对设备", a.node.children.get(0).text);
        assertEquals(Kind.CLICK, n.next(wd, true, true).kind);
        assertEquals(Kind.FAIL, n.next(wd, true, true).kind);
    }

    @Test
    public void wirelessGoalDoneWhenOn() {
        SettingsNav n = nav(Goal.WD);
        Page wd = page("无线调试", originSwitch(true));
        assertEquals(Kind.DONE, n.next(wd, true, true).kind);
        // 没开、只有一个没标文字的开关（AOSP 主开关）也认
        SettingsNav m = nav(Goal.WD);
        Page aosp = page("无线调试", UiNode.node().cls("android.widget.Switch").checkable(true).clickable(true)
                .id(S + ":id/switch_widget"));
        assertEquals(Kind.WAIT, m.next(aosp, true, false).kind);
        assertEquals(Kind.CLICK, m.next(aosp, true, false).kind);
    }

    @Test
    public void twoMatchingRowsAreAmbiguous() {
        Page p = page("关于手机", row("版本号", null), row("软件版本号", null));
        assertNull(SettingsNav.findRow(p, SettingsNav.Labels.defaults().build, null));
    }

    @Test
    public void headingIgnoresRowText() {
        Page dev = page("开发者选项", row("无线调试", null));
        assertTrue(SettingsNav.heading(dev, SettingsNav.Labels.defaults().developer));
        assertTrue(!SettingsNav.heading(dev, SettingsNav.Labels.defaults().wireless));
    }

    @Test
    public void nestedSwitchCountsOnce() {
        Page wd = page("无线调试", originSwitch(false));
        UiNode sw = SettingsNav.findOffSwitch(wd, SettingsNav.Labels.defaults().wireless);
        assertSame(Boolean.TRUE, sw.checkable);
        assertEquals("switch_btn", SettingsNav.touchTarget(sw).shortId());
    }

    @Test
    public void onlyVisibleSettingsNodesCount() {
        UiNode.Builder other = UiNode.node().pkg("com.example.chat").text("软件版本号").clickable(true);
        Page p = new Page("关于手机", UiNode.node().pkg(S).add(other).add(row("型号", null)).build(), S);
        assertNull(SettingsNav.findRow(p, SettingsNav.Labels.defaults().build, null));
    }

    /** vivo 无障碍详情页：上面是镜投自己的开关，下面是「快捷方式」开关（一直关着）。 */
    @Test
    public void ownAccessibilitySwitchOffMeansConfirmPending() {
        Page off = page("镜投帮你点", originSwitchLabelled("镜投帮你点", false),
                originSwitchLabelled("镜投帮你点快捷方式", false), row("应用信息", null));
        assertTrue(off.labelledSwitchOff("镜投帮你点"));
        Page on = page("镜投帮你点", originSwitchLabelled("镜投帮你点", true),
                originSwitchLabelled("镜投帮你点快捷方式", false), row("应用信息", null));
        assertFalse(on.labelledSwitchOff("镜投帮你点"));
        // 别的页（只有一个不相干的开关）不算
        Page other = page("无线调试", originSwitch(false));
        assertFalse(other.labelledSwitchOff("镜投帮你点"));
    }

    private static UiNode.Builder originSwitchLabelled(String title, boolean on) {
        return UiNode.node().clickable(true).checkable(true).checked(on).cls("android.widget.LinearLayout")
                .add(text(title))
                .add(UiNode.node().id(S + ":id/switch_btn").cls("android.view.View").bounds(600, 10, 680, 40));
    }

    // ---- 荣耀 MagicOS 8（Android 14）：按真机节点树造，设备名、地址已去掉 ----

    /** 一行：可点的 LinearLayout › RelativeLayout › title_frame › 标题，右边箭头。带开关的行系统不给看，样本里就没有。 */
    private static UiNode.Builder magicRow(String title) {
        return UiNode.node().clickable(true).cls("android.widget.LinearLayout")
                .add(UiNode.node().cls("android.widget.RelativeLayout")
                        .add(UiNode.node().cls("android.widget.RelativeLayout").id(S + ":id/title_frame")
                                .add(text(title).id("android:id/title"))))
                .add(UiNode.node().cls("android.widget.LinearLayout").id("android:id/widget_frame")
                        .add(UiNode.node().cls("android.widget.ImageView").id(S + ":id/arrow")));
    }

    /** 无线调试页的配对入口：可点的 RelativeLayout 包一个自己不可点的 Button。 */
    private static UiNode.Builder magicPairRow(String title) {
        return UiNode.node().clickable(true).cls("android.widget.RelativeLayout")
                .add(UiNode.node().text(title).cls("android.widget.Button"));
    }

    /** 整页：列表 + 顶栏（顶栏外层可点，标题在第 6 层里）。 */
    private static Page magicPage(String title, boolean scrollable, UiNode.Builder... rows) {
        UiNode.Builder list = UiNode.node().cls("androidx.recyclerview.widget.RecyclerView").id(S + ":id/list")
                .scrollable(scrollable);
        for (UiNode.Builder r : rows) list.add(r);
        UiNode.Builder bar = UiNode.node().clickable(true).cls("android.widget.FrameLayout")
                .id(S + ":id/content_header_container")
                .add(UiNode.node().cls("android.widget.RelativeLayout").id(S + ":id/toolbar_container")
                        .add(UiNode.node().cls("android.view.ViewGroup").id(S + ":id/hwtoolbar")
                                .add(UiNode.node().clickable(true).desc("向上导航").cls("android.widget.ImageButton"))
                                .add(UiNode.node().cls("android.widget.LinearLayout")
                                        .add(UiNode.node().cls("android.widget.LinearLayout")
                                                .id("androidhnext:id/titleContainer")
                                                .add(text(title).id("android:id/action_bar_title"))))));
        UiNode.Builder root = UiNode.node().pkg(S).cls("android.widget.FrameLayout").add(list).add(bar);
        return new Page(title, root.build(), S);
    }

    @Test
    public void magicOsDeveloperOptionsScrollsThenOpensWireless() {
        SettingsNav n = nav(Goal.PAIR);
        assertEquals(Kind.SCROLL, n.next(magicPage("开发人员选项", true, magicRow("内存"), magicRow("桌面备份密码")),
                true, false).kind);
        Action a = n.next(magicPage("开发人员选项", true, magicRow("撤消 USB 调试授权"), magicRow("无线调试")), true, false);
        assertEquals(Kind.CLICK, a.kind);
        assertTrue(a.node.breadthFirst(20).stream().anyMatch(x -> "无线调试".equals(x.text)));
    }

    private static final Page OFF = magicPage("无线调试", false);

    /** 无线调试页一个开关都看不到、连续满 {@link SettingsNav#STEADY_MS}：到了请用户自己打开。 */
    private void askUser(SettingsNav n) {
        assertEquals(Kind.WAIT, n.next(OFF, true, false).kind);
        now += SettingsNav.STEADY_MS;
        assertEquals(Kind.USER_SWITCH, n.next(OFF, true, false).kind);
    }

    /** 开关行看不到：请用户自己打开，一直等（不判失败）；打开后接着点配对码。 */
    @Test
    public void magicOsHiddenSwitchAsksUserThenGoesOn() {
        SettingsNav n = nav(Goal.PAIR);
        askUser(n);
        for (int i = 0; i < 50; i++) assertEquals(Kind.USER_SWITCH, n.next(OFF, true, false).kind);
        assertFalse(n.switchTapped());
        Page on = magicPage("无线调试", false, magicRow("设备名称"), magicRow("IP 地址和端口"),
                magicPairRow("使用二维码配对设备"), magicPairRow("使用配对码配对设备"));
        assertEquals(Kind.WAIT, n.next(on, true, true).kind);
        Action a = n.next(on, true, true);
        assertEquals(Kind.CLICK, a.kind);
        assertEquals("使用配对码配对设备", a.node.children.get(0).text);
    }

    /** 开关看得到的手机：镜投自己拨过以后页面刷新、开关一时没画出来，继续等系统打开，不请用户去点（免得又关掉）。 */
    @Test
    public void doesNotAskUserAfterTappingTheSwitchItself() {
        SettingsNav n = nav(Goal.PAIR);
        Page off = page("无线调试", originSwitch(false));
        assertEquals(Kind.WAIT, n.next(off, true, false).kind);
        assertEquals(Kind.TAP, n.next(off, true, false).kind);
        assertTrue(n.switchTapped());
        Page redrawing = page("无线调试", row("设备名称", null));
        for (int i = 0; i < 10; i++) {
            now += SettingsNav.STEADY_MS;
            assertEquals("第 " + i + " 次", Kind.WAIT, n.next(redrawing, true, false).kind);
        }
    }

    /** 看得再勤也要等满时间：页面有事件时一轮只有 150 ms，按次数算会太早。 */
    @Test
    public void slowPageDoesNotAskUserBeforeSwitchIsDrawn() {
        SettingsNav n = nav(Goal.WD);
        for (int i = 0; i < 9; i++, now += 150) assertEquals(Kind.WAIT, n.next(OFF, true, false).kind);
        // 开关画出来了：照常自己拨
        Page drawn = page("无线调试", originSwitch(false));
        assertEquals(Kind.WAIT, n.next(drawn, true, false).kind);
        assertEquals(Kind.TAP, n.next(drawn, true, false).kind);
    }

    /** 中间隔着别的页面、系统的框：重新数。 */
    @Test
    public void askingUserRestartsAfterInterruption() {
        SettingsNav n = nav(Goal.PAIR);
        Page dialog = page("无线调试", UiNode.node().id("android:id/button1").text("允许"));
        Runnable[] breaks = {n::interrupted, () -> n.next(dialog, true, false), () -> n.next(null, true, false),
                () -> n.hidden("应用信息", true, false), () -> n.hidden("无线调试", false, false)};
        for (Runnable b : breaks) {
            assertEquals(Kind.WAIT, n.next(OFF, true, false).kind);
            now += SettingsNav.STEADY_MS - 1;
            b.run();
            now += 1;
            assertEquals(Kind.WAIT, n.next(OFF, true, false).kind);
            n.interrupted();
        }
        askUser(n);
    }

    @Test
    public void magicOsWirelessGoalDoneOnceUserTurnedItOn() {
        SettingsNav n = nav(Goal.WD);
        askUser(n);
        assertEquals(Kind.DONE, n.next(OFF, true, true).kind);
    }

    /** 开关值读不到、页面上也没有开关：不能当成已经打开。看得到开着的开关才算。 */
    @Test
    public void unreadableValueWithoutSwitchIsNotDone() {
        SettingsNav n = nav(Goal.WD);
        Action a = null;
        for (int i = 0; i < SettingsNav.MAX_IDLE; i++) {
            a = n.next(OFF, true, null);
            assertTrue(a.toString(), a.kind != Kind.DONE);
        }
        assertEquals(Kind.FAIL, a.kind);
        assertEquals(Kind.DONE, nav(Goal.WD).next(page("无线调试", originSwitch(true)), true, null).kind);
        // 要配对时，看得到配对入口就说明已经打开，照常点
        SettingsNav pair = nav(Goal.PAIR);
        Page on = magicPage("无线调试", false, magicPairRow("使用配对码配对设备"));
        assertEquals(Kind.WAIT, pair.next(on, true, null).kind);
        assertEquals(Kind.CLICK, pair.next(on, true, null).kind);
    }

    /** 看得到开关但认不准（两个都没标题）：和原来一样交回手动，不去请用户。 */
    @Test
    public void ambiguousVisibleSwitchesStillFail() {
        SettingsNav n = nav(Goal.WD);
        Page two = page("无线调试", UiNode.node().cls("android.widget.Switch").checkable(true),
                UiNode.node().cls("android.widget.Switch").checkable(true));
        Action a = null;
        for (int i = 0; i < SettingsNav.MAX_IDLE; i++) a = n.next(two, true, false);
        assertEquals(Kind.FAIL, a.kind);
    }

    /** 整页看不到、无线调试已开，连续满 {@link SettingsNav#STEADY_MS} 后的动作。 */
    private Action hiddenOn(SettingsNav n) {
        assertEquals(Kind.WAIT, n.hidden("无线调试", true, true).kind);
        now += SettingsNav.STEADY_MS;
        return n.hidden("无线调试", true, true);
    }

    /** 用户亲手点了开关后，整页内容系统不给看（真机 41/41 个节点）：无线调试开了就重新打开设置页接着点。 */
    @Test
    public void magicOsPageHiddenAfterUserTapReopensAndPairs() {
        SettingsNav n = nav(Goal.PAIR);
        askUser(n);
        // 别的窗口、读不到开关值：只等，等多久都一样
        for (int i = 0; i < 20; i++, now += 400) assertEquals(Kind.WAIT, n.hidden("应用信息", true, true).kind);
        for (int i = 0; i < 20; i++, now += 400) assertEquals(Kind.WAIT, n.hidden("无线调试", true, null).kind);
        assertEquals(Kind.OPEN_WIRELESS, hiddenOn(n).kind);
        assertEquals(Kind.CLICK, n.next(magicPage("开发人员选项", true, magicRow("无线调试")), true, true).kind);
        Page on = magicPage("无线调试", false, magicPairRow("使用二维码配对设备"), magicPairRow("使用配对码配对设备"));
        assertEquals(Kind.WAIT, n.next(on, true, true).kind);
        assertEquals(Kind.CLICK, n.next(on, true, true).kind);
    }

    /** 设置窗口没有输入焦点：上面有别的窗口（可能是看不到的「允许在此网络」框），等多久都不重开、不催用户。 */
    @Test
    public void hiddenPageWithoutFocusOnlyWaits() {
        SettingsNav n = nav(Goal.PAIR);
        for (int i = 0; i < 200; i++, now += 400) {
            assertEquals(Kind.WAIT, n.hidden("无线调试", false, i % 2 == 0).kind);
        }
        assertEquals(Kind.OPEN_WIRELESS, hiddenOn(n).kind);
    }

    /** 没打开（点了取消、点开又关）：满时间后接着请用户打开；从看得到的页面直接变成看不到的，不用重新等。 */
    @Test
    public void hiddenPageStillOffKeepsAskingUser() {
        SettingsNav n = nav(Goal.PAIR);
        askUser(n);
        assertEquals(Kind.USER_SWITCH, n.hidden("无线调试", true, false).kind);
        assertEquals(Kind.WAIT, n.hidden("无线调试", true, true).kind);
        assertEquals(Kind.WAIT, n.hidden("无线调试", true, false).kind);
        now += SettingsNav.STEADY_MS;
        for (int i = 0; i < 50; i++) assertEquals(Kind.USER_SWITCH, n.hidden("无线调试", true, false).kind);
    }

    @Test
    public void hiddenWirelessPageStopsReopeningOrFinishesForWirelessGoal() {
        assertEquals(Kind.DONE, hiddenOn(nav(Goal.WD)).kind);
        SettingsNav pair = nav(Goal.PAIR);
        for (int i = 0; i < SettingsNav.MAX_OPEN_WIRELESS; i++) assertEquals(Kind.OPEN_WIRELESS, hiddenOn(pair).kind);
        assertEquals(Kind.FAIL, hiddenOn(pair).kind);
    }
}
