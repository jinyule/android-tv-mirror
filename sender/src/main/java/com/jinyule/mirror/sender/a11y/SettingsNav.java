/*
 * 思路和护栏改写自 Mika（https://github.com/wangzan101/Mika）
 * app/src/main/java/com/wangzan101/mika/cap/phone/setup/WirelessPairingNavigator.kt、DeveloperOptionsNavigator.kt，
 * Kotlin→Java。删去/改动：拆成「看快照 → 给一个动作」的纯函数（真正去点由服务做）；开发者选项只走「关于手机里连点版本号」
 * （用户 12-20：这台 iQOO 当初就是这么打开的）；不点 USB 调试；机型档案只保留认页面、认开关的部分。
 *
 * Mika
 * Copyright 2026 wangzan101
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jinyule.mirror.sender.a11y;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 「让镜投帮你点」在系统设置里的每一步怎么点（纯函数 + 本次的计数，JVM 单测见 SettingsNavTest）。
 * 服务每看一次设置窗口就调一次 {@link #next}，按返回的动作去点、去翻、或者等。
 *
 * <p>护栏（照 Mika）：页面上有弹框、密码框、PIN 框就停手等用户（{@link Kind#CONFIRM}），<b>不点系统确认框</b>；
 * 开始连点以后找不到目标，当作可能是确认页，只等不翻；每一处最多点 {@link #MAX_CLICKS} 次；开关只开不关；
 * 翻到底还找不到就交回手动（{@link Kind#FAIL}）。
 */
public final class SettingsNav {
    /** 要做到哪一步为止。 */
    public enum Goal {
        /** 打开开发者选项。 */
        DEV,
        /** 打开开发者选项和无线调试。 */
        WD,
        /** 再点开「使用配对码配对设备」（之后由服务读码）。 */
        PAIR
    }

    public enum Kind {
        /** 对节点做 ACTION_CLICK（不行时服务退到在节点中心点一下）。 */
        CLICK,
        /** 在节点中心注入一次点击（OriginOS 的开关只认触摸）。 */
        TAP,
        /** 往下翻一屏。 */
        SCROLL,
        /** 这一轮什么都不做，等页面变。 */
        WAIT,
        /** 页面上有弹框 / 密码框：等用户自己点。 */
        CONFIRM,
        /**
         * 无线调试页上一个开关都看不到，请用户自己打开，打开后接着点。Android 14 起系统会对普通无障碍服务藏起敏感的控件，
         * 荣耀 MagicOS 8 的设置里带开关的行都是这样；这是系统的保护，不绕过。
         */
        USER_SWITCH,
        /** 开发者选项已开，但不在要去的页面：服务去打开开发者选项里的无线调试。 */
        OPEN_WIRELESS,
        /** 点开了配对码弹框：服务接着读码。 */
        PAIR_OPENED,
        /** 目标已经做到了。 */
        DONE,
        /** 找不到要点的地方，交回手动。 */
        FAIL
    }

    public static final class Action {
        public final Kind kind;
        public final UiNode node;
        /** 给日志看的一句话（不含屏幕上的文字）。 */
        public final String why;

        Action(Kind kind, UiNode node, String why) {
            this.kind = kind;
            this.node = node;
            this.why = why;
        }

        @Override public String toString() { return kind + "（" + why + "）"; }
    }

    static final int MAX_VERSION_TAPS = 9;
    static final int MAX_CLICKS = 2;
    static final int MAX_INTERMEDIATE = 3;
    static final int MAX_SCROLLS = 10;
    static final int MAX_IDLE = 5;
    static final int MAX_OPEN_WIRELESS = 2;
    /**
     * 要连续满这么久才动手的两件事：无线调试页上一个开关都看不到，才请用户自己打开（页面可能还没画完）；整页看不到、无线调试
     * 已经开着，才重新打开设置页（系统可能正要问「允许此网络」）。按时间不按次数：页面有事件时一轮最快 150 ms、最慢 1 秒，
     * 数次数时长短不定。1.5 秒 = 拨开关后等系统处理的 1.2 秒再留一点余量；平时一轮 0.4 秒，约看 4 次。中间看到别的就重新数。
     */
    static final long STEADY_MS = 1_500;
    static final int MAX_NODES = 400;
    static final int ROW_NODES = 24;

    private static final Set<String> SWITCH_IDS = set("switch_widget", "checkbox", "switch_btn");
    private static final Set<String> MODAL_IDS = set("alertTitle", "button1", "button2", "password_entry", "pinEntry",
            "lockPattern", "lockPatternView", "lock_password");

    /** 各页、各行的叫法：内置常见译名，服务再加上从系统设置里按资源名读出的当前语言原文。 */
    public static final class Labels {
        final Set<String> about, build, developer, wireless, wirelessSwitch, pair, intermediate;

        Labels(Set<String> about, Set<String> build, Set<String> developer, Set<String> wireless,
                Set<String> wirelessSwitch, Set<String> pair, Set<String> intermediate) {
            this.about = about;
            this.build = build;
            this.developer = developer;
            this.wireless = wireless;
            this.wirelessSwitch = wirelessSwitch;
            this.pair = pair;
            this.intermediate = intermediate;
        }

        public static Labels defaults() {
            return new Labels(
                    set("关于手机", "关于本机", "关于设备", "About phone", "About device", "關於手機", "關於裝置"),
                    set("软件版本号", "版本号", "内部版本号", "Build number", "版本號碼", "版本號", "版本編號"),
                    set("开发者选项", "开发人员选项", "Developer options", "開發人員選項", "開發者選項"),
                    set("无线调试", "Wireless debugging", "無線偵錯", "無線除錯", "無線調試"),
                    set("使用无线调试", "启用无线调试", "Use wireless debugging", "Enable wireless debugging",
                            "啟用無線偵錯", "使用無線偵錯"),
                    set("使用配对码配对设备", "输入配对码配对设备", "Pair device with pairing code", "使用配對碼配對裝置"),
                    // OriginOS：设置首页 › 系统管理 › 关于手机
                    set("系统管理", "System management"));
        }

        /** 加上系统设置里读到的原文（按资源名：development_settings_title 等）。 */
        public Labels plus(Collection<String> about, Collection<String> build, Collection<String> developer,
                Collection<String> wireless, Collection<String> wirelessSwitch, Collection<String> pair) {
            return new Labels(join(this.about, about), join(this.build, build), join(this.developer, developer),
                    join(this.wireless, wireless), join(this.wirelessSwitch, wirelessSwitch), join(this.pair, pair),
                    intermediate);
        }

        private static Set<String> join(Set<String> a, Collection<String> b) {
            Set<String> out = new LinkedHashSet<>(a);
            if (b != null) for (String s : b) if (s != null && !s.trim().isEmpty()) out.add(s.trim());
            return out;
        }
    }

    /** 一次看到的设置窗口：标题和窗口里属于系统设置、看得见的节点（宽度优先，最多 400 个）。 */
    public static final class Page {
        final String title;
        final List<UiNode> nodes;

        public Page(String title, UiNode root, String settingsPkg) {
            this.title = title == null ? null : title.trim();
            List<UiNode> out = new ArrayList<>();
            if (root != null) {
                for (UiNode n : root.breadthFirst(MAX_NODES)) {
                    if (n.visible && settingsPkg.equals(n.pkg)) out.add(n);
                }
            }
            this.nodes = Collections.unmodifiableList(out);
        }

        public boolean empty() { return nodes.isEmpty(); }

        public int size() { return nodes.size(); }

        /**
         * 标题正好是 {@code label} 的那个开关还关着（无障碍详情页上镜投自己的开关）。有的系统在用户点「允许」之前
         * 服务就连上了、确认框又对服务不可见，这时开关还显示关着，用它判断「框还在」。
         */
        public boolean labelledSwitchOff(String label) {
            Set<String> t = Collections.singleton(label);
            List<UiNode> sws = new ArrayList<>();
            for (UiNode n : nodes) if (isSwitch(n) && ownLabel(n, t)) sws.add(n);
            for (UiNode n : sws) {
                boolean nested = false;
                UiNode p = n.parent;
                for (int i = 0; i < 4 && p != null; i++, p = p.parent) if (sws.contains(p)) nested = true;
                if (!nested && !checkedDeep(n)) return true;
            }
            return false;
        }

        /** 页面上有没有看得到的开关。 */
        boolean hasSwitch() {
            for (UiNode n : nodes) if (isSwitch(n)) return true;
            return false;
        }

        /** 有弹框控件、密码框、PIN 框、图案锁。 */
        public boolean modal() {
            for (UiNode n : nodes) if (n.password || MODAL_IDS.contains(n.shortId())) return true;
            return false;
        }

        /** 窗口里全部文字（读码用）。 */
        public List<String> texts() {
            List<String> out = new ArrayList<>();
            for (UiNode n : nodes) if (n.text != null) out.add(n.text);
            return out;
        }
    }

    private final Goal goal;
    private final Labels labels;
    private final LongSupplier clock;
    private int versionTaps, intermediateClicks, wirelessClicks, pairClicks, scrolls, idle, wirelessOpens, hiddenOpens;
    private boolean switchSettled, switchTapped, pairRowSeen;

    /** 要连续看到一阵子才动手的两种样子。 */
    private enum Steady { SWITCH_OFF_UNSEEN, ON_BUT_HIDDEN }

    /** 正在数的是哪一种、从什么时候开始；这一轮还是不是它。 */
    private Steady steady;
    private long steadySince;
    private boolean steadyThisLook;

    /** @param clock 毫秒时钟（只增不减），App 里是 {@code SystemClock.elapsedRealtime()} */
    public SettingsNav(Goal goal, Labels labels, LongSupplier clock) {
        this.goal = goal;
        this.labels = labels;
        this.clock = clock;
    }

    public Goal goal() { return goal; }

    /** 连点了几次版本号（单测、日志用）。 */
    public int versionTaps() { return versionTaps; }

    /** 拨过无线调试开关（之后系统可能弹「允许在此网络上使用无线调试吗」）。 */
    public boolean switchTapped() { return switchTapped; }

    /**
     * @param devOn 开发者选项开着（Settings.Global development_settings_enabled）
     * @param wdOn 无线调试开着；读不到为 null
     */
    public Action next(Page page, boolean devOn, Boolean wdOn) {
        steadyThisLook = false;
        Action a = look(page, devOn, wdOn);
        if (!steadyThisLook) interrupted();
        return a;
    }

    private Action look(Page page, boolean devOn, Boolean wdOn) {
        if (page == null || page.empty()) return wait("没有设置窗口");
        if (page.modal()) return new Action(Kind.CONFIRM, null, "页面上有弹框或密码框");
        if (!devOn) return developer(page);
        if (goal == Goal.DEV) return done("开发者选项已开");
        boolean devPage = heading(page, labels.developer);
        boolean wirelessPage = !devPage && heading(page, labels.wireless);
        if (wirelessPage) return wireless(page, wdOn);
        if (devPage) return developerOptions(page);
        if (Boolean.TRUE.equals(wdOn) && goal == Goal.WD) return done("无线调试已开");
        if (++wirelessOpens > MAX_OPEN_WIRELESS) return fail("打开无线调试页后仍认不出页面");
        resetPageCounters();
        return new Action(Kind.OPEN_WIRELESS, null, "去开发者选项里的无线调试");
    }

    /**
     * 前台窗口在、内容系统不给看。荣耀 MagicOS 8 上用户亲手点过无线调试开关后，整页都变成这样，之后就看不到配对入口了；
     * 重新打开的设置页是看得到的。所以无线调试已经打开时：只要到这一步的就算做到了，还要配对的重新打开设置页接着点；
     * 还关着（点开又关掉、在「允许此网络」框里点了取消）就接着请用户打开。只认标题是「无线调试」的窗口，别的一律等。
     *
     * @param focused 这个窗口有没有输入焦点。没有 = 上面还有别的窗口，可能是服务看不到的「允许此网络」框：这时重新打开设置页
     *     会把框盖住，用户就点不到「允许」了，所以只等
     */
    public Action hidden(String title, boolean focused, Boolean wdOn) {
        steadyThisLook = false;
        Action a = lookHidden(title, focused, wdOn);
        if (!steadyThisLook) interrupted();
        return a;
    }

    private Action lookHidden(String title, boolean focused, Boolean wdOn) {
        if (title == null || !contains(labels.wireless, title.trim())) return wait("前台窗口的内容系统不给看");
        if (!focused) return wait("无线调试页上面还有别的窗口，等用户处理");
        if (wdOn == null) return wait("页面内容系统不给看，也读不到无线调试开没开");
        if (!wdOn) {
            return steadyFor(Steady.SWITCH_OFF_UNSEEN) ? userSwitch("无线调试还关着，请用户自己打开")
                    : wait("无线调试还关着，等页面稳定");
        }
        if (!steadyFor(Steady.ON_BUT_HIDDEN)) return wait("无线调试已开，等页面稳定");
        interrupted();
        if (goal != Goal.PAIR) return done("无线调试已开");
        if (++hiddenOpens > MAX_OPEN_WIRELESS) return fail("重新打开无线调试页后还是看不到内容");
        resetPageCounters();
        wirelessClicks = 0;
        return new Action(Kind.OPEN_WIRELESS, null, "无线调试已开，重新打开设置页接着点");
    }

    /** 前台成了别的窗口（系统的框、别的 App、拿不到窗口）：正在数的时间作废，回来重新数。 */
    public void interrupted() { steady = null; }

    /** 这一轮看到的是 {@code s}；连续满 {@link #STEADY_MS} 才返回 true。 */
    private boolean steadyFor(Steady s) {
        steadyThisLook = true;
        long now = clock.getAsLong();
        if (steady != s) {
            steady = s;
            steadySince = now;
        }
        return now - steadySince >= STEADY_MS;
    }

    // ---- 开发者选项（关于手机里连点版本号） ----

    private Action developer(Page page) {
        UiNode build = findRow(page, labels.build, "build_number");
        if (build == null) build = findLabel(page, labels.build);
        if (build != null) {
            if (versionTaps >= MAX_VERSION_TAPS) return idle("版本号点满了还没打开（可能在等锁屏密码）", true);
            versionTaps++;
            idle = 0;
            return new Action(build.clickable ? Kind.CLICK : Kind.TAP, build, "点版本号第 " + versionTaps + " 次");
        }
        // 开始连点以后找不到：可能是确认页或密码页，只等不翻
        if (versionTaps > 0) return idle("连点后版本号不见了", true);
        boolean about = heading(page, labels.about);
        if (!about) {
            UiNode entry = findRow(page, labels.about, "about_settings");
            if (entry == null) entry = findRow(page, labels.intermediate, null);
            if (entry != null && intermediateClicks < MAX_INTERMEDIATE) {
                intermediateClicks++;
                resetPageCounters();
                return new Action(entry.clickable ? Kind.CLICK : Kind.TAP, entry, "进「关于手机」");
            }
        }
        return scrollOrIdle(page, "找不到版本号");
    }

    // ---- 开发者选项页：进无线调试 ----

    private Action developerOptions(Page page) {
        UiNode row = findRow(page, labels.wireless, "toggle_adb_wireless");
        UiNode label = row == null ? findLabel(page, labels.wireless) : null;
        UiNode target = row != null ? row : label;
        if (target != null) {
            if (wirelessClicks >= MAX_CLICKS) return idle("点了「无线调试」没进去", false);
            wirelessClicks++;
            idle = 0;
            return new Action(row != null ? Kind.CLICK : Kind.TAP, target, "进「无线调试」");
        }
        return scrollOrIdle(page, "开发者选项里找不到无线调试");
    }

    // ---- 无线调试页：拨开关、点配对码 ----

    private Action wireless(Page page, Boolean wdOn) {
        if (!Boolean.TRUE.equals(wdOn)) {
            Set<String> titles = new LinkedHashSet<>(labels.wirelessSwitch);
            titles.addAll(labels.wireless);
            UiNode sw = findOffSwitch(page, titles);
            if (sw != null) {
                if (switchTapped) return wait("已拨过开关，等系统处理");
                // 开关刚出现时页面可能还在刷新：下一轮还在再拨
                if (!switchSettled) {
                    switchSettled = true;
                    return wait("等开关稳定");
                }
                switchTapped = true;
                idle = 0;
                UiNode touch = touchTarget(sw);
                return new Action(touch != null ? Kind.TAP : Kind.CLICK, touch != null ? touch : sw, "拨开无线调试开关");
            }
            if (Boolean.FALSE.equals(wdOn) && !switchTapped && !page.hasSwitch()) {
                if (!steadyFor(Steady.SWITCH_OFF_UNSEEN)) return wait("还没看到无线调试开关");
                return userSwitch("看不到无线调试开关，请用户自己打开");
            }
            if (Boolean.FALSE.equals(wdOn)) {
                return switchTapped ? wait("等系统打开无线调试") : idle("找不到无线调试开关", false);
            }
            // 读不到开关值：看得到开关、又没有关着的，按已开往下走；开关也看不到，就不能算已经打开（要配对的看有没有配对入口）
            if (goal != Goal.PAIR && !page.hasSwitch()) return idle("读不到无线调试开没开，也看不到开关", false);
        }
        if (goal != Goal.PAIR) return done("无线调试已开");
        UiNode pair = findRow(page, labels.pair, "adb_pair_method_code_pref");
        if (pair == null) pair = findLabel(page, labels.pair);
        if (pair == null) {
            pairRowSeen = false;
            return scrollOrIdle(page, "找不到「使用配对码配对设备」");
        }
        // 开关刚变时页面会先刷新：连续两轮都看到它再点
        if (!pairRowSeen) {
            pairRowSeen = true;
            return wait("等配对入口稳定");
        }
        if (pairClicks >= MAX_CLICKS) return fail("点了「使用配对码配对设备」没打开弹框");
        pairClicks++;
        return new Action(pair.clickable ? Kind.CLICK : Kind.TAP, pair, "点「使用配对码配对设备」");
    }

    /** 服务点了配对入口、看到弹框后调：这一步算成。 */
    public static Action pairOpened() { return new Action(Kind.PAIR_OPENED, null, "配对码弹框已打开"); }

    // ---- 小工具 ----

    private void resetPageCounters() {
        scrolls = 0;
        idle = 0;
        pairRowSeen = false;
    }

    private Action scrollOrIdle(Page page, String why) {
        if (scrolls < MAX_SCROLLS) {
            for (UiNode n : page.nodes) {
                if (n.scrollable && n.enabled) {
                    scrolls++;
                    return new Action(Kind.SCROLL, n, why + "，往下翻");
                }
            }
        }
        return idle(why, false);
    }

    /** 这一轮没找到；连续 {@link #MAX_IDLE} 轮就交回手动。{@code patient} = 只等（可能在确认页），不算失败。 */
    private Action idle(String why, boolean patient) {
        if (patient) return wait(why);
        if (++idle >= MAX_IDLE) return fail(why);
        return wait(why);
    }

    private Action userSwitch(String why) {
        idle = 0;
        return new Action(Kind.USER_SWITCH, null, why);
    }

    private static Action wait(String why) { return new Action(Kind.WAIT, null, why); }

    private static Action done(String why) { return new Action(Kind.DONE, null, why); }

    private static Action fail(String why) { return new Action(Kind.FAIL, null, why); }

    static boolean matches(UiNode n, Set<String> labels) {
        for (String l : labels) {
            if (l.equalsIgnoreCase(n.text) || l.equalsIgnoreCase(n.desc)) return true;
        }
        return false;
    }

    static boolean isSwitch(UiNode n) {
        return n.checkable || (n.cls != null && n.cls.endsWith("Switch")) || SWITCH_IDS.contains(n.shortId());
    }

    /** 页面标题是它，或者有一段不在可点的行里的文字是它（照 Mika 的 matchesHeading）。 */
    static boolean heading(Page page, Set<String> labels) {
        if (page.title != null && contains(labels, page.title)) return true;
        for (UiNode n : page.nodes) {
            if (!matches(n, labels)) continue;
            boolean inRow = false;
            for (UiNode a : n.selfAndAncestors(3)) if (a.clickable || a.checkable) inRow = true;
            if (!inRow) return true;
        }
        return false;
    }

    private static boolean contains(Set<String> labels, String s) {
        for (String l : labels) if (l.equalsIgnoreCase(s)) return true;
        return false;
    }

    /** 文字或 id 对得上的那一行（往上 3 层里第一个可点、不是开关的）；有两行对得上就当没找到。 */
    static UiNode findRow(Page page, Set<String> labels, String shortId) {
        Set<UiNode> rows = new LinkedHashSet<>();
        for (UiNode n : page.nodes) {
            if (!n.enabled || isSwitch(n)) continue;
            if (!(matches(n, labels) || shortId != null && shortId.equals(n.shortId()))) continue;
            for (UiNode a : n.selfAndAncestors(3)) {
                if (a.clickable && a.enabled && a.visible && !isSwitch(a) && a.pkg != null && a.pkg.equals(n.pkg)) {
                    rows.add(a);
                    break;
                }
            }
            if (rows.size() > 1) return null;
        }
        return rows.size() == 1 ? rows.iterator().next() : null;
    }

    /** 唯一一段文字对得上的文字控件（行本身没报可点时退到点它）。 */
    static UiNode findLabel(Page page, Set<String> labels) {
        UiNode found = null;
        for (UiNode n : page.nodes) {
            if (n.enabled && n.text != null && matches(n, labels) && !isSwitch(n)) {
                if (found != null) return null;
                found = n;
            }
        }
        return found;
    }

    /**
     * 关着的那一个开关：带对得上的文字（自己或同一行里），或是常见的开关 id；都没有时，页面上只有一个开关也算
     * （OriginOS 的无线调试页，照 Mika 的 allowUnlabelled）。OriginOS 把开关报成「可勾选的容器 + 里面的 switch_btn」，
     * 两层都像开关：只留最外层。
     */
    static UiNode findOffSwitch(Page page, Set<String> titles) {
        List<UiNode> all = new ArrayList<>();
        for (UiNode n : page.nodes) {
            if (n.enabled && isSwitch(n) && (n.checkable || n.clickable)) all.add(n);
        }
        List<UiNode> outer = new ArrayList<>();
        for (UiNode n : all) {
            boolean nested = false;
            UiNode p = n.parent;
            for (int i = 0; i < 4 && p != null; i++, p = p.parent) if (all.contains(p)) nested = true;
            if (!nested) outer.add(n);
        }
        List<UiNode> off = new ArrayList<>();
        for (UiNode n : outer) if (!checkedDeep(n)) off.add(n);
        List<UiNode> labelled = new ArrayList<>();
        for (UiNode n : off) if (labelled(n, titles)) labelled.add(n);
        if (labelled.size() == 1) return labelled.get(0);
        if (labelled.isEmpty() && outer.size() == 1 && off.size() == 1) return off.get(0);
        return null;
    }

    /** 开关或它里面的开关控件是勾上的。 */
    private static boolean checkedDeep(UiNode sw) {
        for (UiNode n : sw.breadthFirst(ROW_NODES)) if (n.checkable && n.checked) return true;
        return false;
    }

    /** 开关自己（或它里面）写着这个标题；或它的上一层只有它一个开关、写着这个标题。 */
    private static boolean ownLabel(UiNode sw, Set<String> titles) {
        for (UiNode n : sw.breadthFirst(ROW_NODES)) if (matches(n, titles)) return true;
        UiNode row = sw.parent;
        if (row == null) return false;
        int switches = 0;
        boolean has = false;
        for (UiNode n : row.breadthFirst(ROW_NODES)) {
            if (isSwitch(n) && !isInside(n, sw)) switches++;
            if (!isSwitch(n) && matches(n, titles)) has = true;
        }
        return has && switches == 0;
    }

    private static boolean isInside(UiNode n, UiNode sw) {
        for (UiNode p = n; p != null; p = p.parent) if (p == sw) return true;
        return false;
    }

    private static boolean labelled(UiNode sw, Set<String> titles) {
        if (matches(sw, titles)) return true;
        UiNode row = sw.parent != null ? sw.parent : sw;
        for (UiNode n : row.breadthFirst(ROW_NODES)) {
            if (n != sw && !isSwitch(n) && matches(n, titles)) return true;
        }
        for (UiNode n : sw.breadthFirst(ROW_NODES)) if (n != sw && matches(n, titles)) return true;
        return false;
    }

    /** OriginOS：触摸走开关里看得见的 switch_btn（Mika WirelessPairingNavigator 第 215 行）。 */
    static UiNode touchTarget(UiNode sw) {
        for (UiNode n : sw.breadthFirst(ROW_NODES)) {
            if ("switch_btn".equals(n.shortId()) && n.visible && n.enabled && n.hasArea()) return n;
        }
        return null;
    }

    private static Set<String> set(String... v) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(v)));
    }
}
