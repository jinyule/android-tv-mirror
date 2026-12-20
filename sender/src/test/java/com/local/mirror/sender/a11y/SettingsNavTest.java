package com.local.mirror.sender.a11y;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.local.mirror.sender.a11y.SettingsNav.Action;
import com.local.mirror.sender.a11y.SettingsNav.Goal;
import com.local.mirror.sender.a11y.SettingsNav.Kind;
import com.local.mirror.sender.a11y.SettingsNav.Page;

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

    private static SettingsNav nav(Goal g) {
        return new SettingsNav(g, SettingsNav.Labels.defaults());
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
}
