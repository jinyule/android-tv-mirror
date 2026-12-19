package com.local.mirror.sender;

import android.Manifest;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.os.Build;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.local.mirror.sender.VdBuiltinUi.Helper;
import com.local.mirror.sender.VdBuiltinUi.Notif;
import com.local.mirror.sender.VdBuiltinUi.Pair;
import com.local.mirror.sender.VdSetupFlow.Flow;
import com.local.mirror.sender.VdSetupFlow.Mark;
import com.local.mirror.sender.VdSetupFlow.Step;
import com.local.mirror.sender.vd.VdRoute;
import com.local.mirror.sender.vd.builtin.VdBuiltinActions;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * Android 12+ 内置路径的整页（IMPL-SPEC §12.10.4 首次设置 V39–V49 / V10，§12.10.7 恢复页 V50–V53、V49 一步页）
 * 和手动填码面板（V47）。页面外壳（顶栏、滚动、底部操作坞）用 {@link VdPages} 的，状态由 {@link VdPages} 每次读一份交进来。
 */
final class VdSetupPages {
    /** 配对码频道（ENG-B 的 n_pair_channel；P5b 时打开它的设置页）。 */
    static final int REQ_PAIR_NOTIF = 44;

    /** 指向 UI-B 页面（V54 同意面板、V55 设置页、V58、V61）的入口；UI-B 合并时在 {@link MainActivity} 里换成真实现。 */
    interface Links {
        void manage();
        void privacy();
        void shizuku();
        /** 拨开「不让配对过期」：打开 V54，结果 true = 确认后已设置好。 */
        void askExpire(Flow from, Consumer<Boolean> result);
    }

    static final Links NO_LINKS = new Links() {
        @Override public void manage() {}
        @Override public void privacy() {}
        @Override public void shizuku() {}
        @Override public void askExpire(Flow from, Consumer<Boolean> result) { result.accept(false); }
    };

    /** 一次渲染要的全部输入。 */
    static final class Model {
        final VdBuiltinUi.State s;
        final VdBuiltinUi.Sys sys;
        final VdRoute.Route route;
        final boolean shizukuWasReady, shizukuInstalled;

        Model(VdBuiltinUi.State s, VdBuiltinUi.Sys sys, VdRoute.Route route, boolean shizukuWasReady,
                boolean shizukuInstalled) {
            this.s = s;
            this.sys = sys;
            this.route = route;
            this.shizukuWasReady = shizukuWasReady;
            this.shizukuInstalled = shizukuInstalled;
        }
    }

    private final VdPages host;
    private final MainActivity activity;
    private final PhoneUi ui;
    Links links = NO_LINKS;

    Flow flow;
    /** 无线调试读不到时点过「已经打开了，下一步」。 */
    boolean wdAck;
    /** 「遇到问题？」用户手动展开 / 收起过；null = 按状态自动。 */
    Boolean helpChoice;
    /** 第 4 步失败后点了「重新配对」：回到第 3 步，直到新的一次配对成功（会话结束、助手不再是失败）。 */
    boolean repairAgain;
    /** 重新配对后见过新的配对会话（开着或出错）：之后会话结束、助手不再失败，就清掉 {@link #repairAgain}。随页面状态保存。 */
    boolean repairSessionSeen;
    /** 用户自己点的「重新配对」（配对没失效）：引导段和成功页不说「以前的配对失效了」（集成检视 m6）。 */
    boolean repairVoluntary;
    /**
     * V10「不让配对过期」卡显不显示：进成功页时按实际值定一次（集成检视 m2：打开以后快照变成「已不过期」，
     * 不能因此把整张卡收掉，用户要看到开关变成开）。null = 还没进成功页。
     */
    Boolean expireCardShown;
    /** 「不让配对过期」开关的显示值（V54 确认后为开）。 */
    boolean expireOn;
    /** 点「开始配对」时先弹了通知授权框，授权后接着开始。 */
    private boolean startAfterPermission;
    private Object drawn;

    VdSetupPages(VdPages host, MainActivity activity, PhoneUi ui) {
        this.host = host;
        this.activity = activity;
        this.ui = ui;
    }

    void open(Flow f) {
        flow = f;
        wdAck = false;
        helpChoice = null;
        repairAgain = false;
        repairVoluntary = false;
        expireCardShown = null;
        repairSessionSeen = false;
        expireOn = false;
        startAfterPermission = false;
        drawn = null;
    }

    void forget() {
        flow = null;
        drawn = null;
    }

    void invalidate() { drawn = null; }

    VdSetupFlow.Ctx ctx(Model m) {
        VdBuiltinUi.State s = m.s;
        if (repairAgain) {
            if (s.pair.live() || s.pair.error()) repairSessionSeen = true;
            else if (repairSessionSeen && !s.helper.failed()) repairAgain = false;
        }
        // 「重新配对」= 第 3 步当作没做完（钥匙还在，但要再配一次）；助手还在跑也不算第 4 步做完
        if (repairAgain) s = s.toBuilder().revoked(true)
                .helper(s.helper == VdBuiltinUi.Helper.READY ? VdBuiltinUi.Helper.IDLE : s.helper).build();
        return new VdSetupFlow.Ctx(s, m.sys, wdAck);
    }

    /** 当前流程全部做完、并且这一页不停在「设置好了」：调用方关页、轻提示、接着开始。 */
    boolean finished(Model m) {
        if (flow == null || flow.endsWithDone()) return false;
        VdSetupFlow.Ctx c = ctx(m);
        return VdSetupFlow.current(flow, c) >= VdSetupFlow.steps(flow, c.sys.dev).size();
    }

    /** 当前在做的那一步；全做完返回 null。 */
    Step currentStep(Model m) {
        VdSetupFlow.Ctx c = ctx(m);
        List<Step> steps = VdSetupFlow.steps(flow, c.sys.dev);
        int at = VdSetupFlow.current(flow, c);
        return at < steps.size() ? steps.get(at) : null;
    }

    void render(Model m) {
        if (flow == null) return;
        VdSetupFlow.Ctx c = ctx(m);
        List<Step> steps = VdSetupFlow.steps(flow, c.sys.dev);
        int current = VdSetupFlow.current(flow, c);
        Object state = Arrays.asList(flow, current, c.s, c.sys, wdAck, helpChoice, expireOn, host.hasNext(),
                m.shizukuWasReady, m.shizukuInstalled, host.selected() == null);
        if (state.equals(drawn)) return;
        drawn = state;
        if (current >= steps.size() && flow.endsWithDone()) {
            renderDone(c.s);
            return;
        }
        LinearLayout content = host.page(VdSetupFlow.title(flow));
        String lead = VdSetupFlow.lead(flow, c.s, m.shizukuWasReady, repairVoluntary);
        if (lead != null) content.addView(host.lead(lead), PhoneUi.fillW());
        LinearLayout group = host.steps();
        for (int i = 0; i < steps.size(); i++) {
            Step st = steps.get(i);
            if (VdSetupFlow.hiddenUntilReached(flow, st) && current < i) continue;
            group.addView(step(i + 1, i == current ? 0 : i < current ? 1 : -1, st, c, m));
        }
        content.addView(group, ui.topMargin(PhoneUi.fillW(), lead == null ? 8 : 16));
        Step now = current < steps.size() ? steps.get(current) : null;
        if (now == Step.PAIR) content.addView(help(c.s, m), ui.topMargin(PhoneUi.fillW(), 8));
        if (flow == Flow.WIFI) {
            content.addView(ui.tip("wifi", CopyVdSetup.VD_HR_WIFI_HOTSPOT), ui.topMargin(PhoneUi.fillW(), 12));
            content.addView(ui.link(CopyVdSetup.VD_HR_WIFI_TOSCREEN, null, true, false, v -> host.toScreen()),
                    PhoneUi.wrap());
        }
        if (flow == Flow.SETUP) {
            content.addView(whyTip(), ui.topMargin(PhoneUi.fillW(), 12));
            content.addView(ui.tip("shield", CopyVdSetup.VD_HS_SCOPE), ui.topMargin(PhoneUi.fillW(), 10));
        }
        if (flow == Flow.REPAIR || flow == Flow.FAILED) {
            content.addView(ui.link(CopyVdHelper.VD_HM_ENTRY, "gear", true, false, v -> links.manage()),
                    ui.topMargin(PhoneUi.wrap(), 12));
        }
    }

    /** 「为什么要这么做」提示，末尾带文字链接「它是什么、安全吗」→ V61。 */
    private View whyTip() {
        LinearLayout box = ui.vbox();
        box.addView(ui.tip("info", CopyVdSetup.VD_HS_WHY), PhoneUi.fillW());
        LinearLayout.LayoutParams lp = PhoneUi.wrap();
        lp.leftMargin = ui.dp(22);
        box.addView(ui.link(CopyVdHelper.VD_HX_LINK, null, true, false, v -> links.privacy()), lp);
        return box;
    }

    // ---------------- 一步 ----------------

    /**
     * @param phase 0 = 当前步，1 = 已完成，-1 = 未到
     */
    private View step(int index, int phase, Step st, VdSetupFlow.Ctx c, Model m) {
        boolean active = phase == 0;
        boolean complete = phase > 0;
        VdBuiltinUi.State s = c.s;
        boolean error = active && stepError(st, c);
        LinearLayout row = ui.hbox();
        row.setGravity(Gravity.TOP);
        row.setPadding(0, ui.dp(14), 0, ui.dp(14));
        TextView number = ui.text(complete ? "✓" : Integer.toString(index), PhoneType.ROW_ADDR,
                complete ? ui.c.amberText : active ? error ? ui.c.red : ui.c.ink : ui.c.text2);
        number.setGravity(Gravity.CENTER);
        number.setBackground(ui.rect(complete ? ui.c.surface2 : active && !error ? ui.c.amber : 0, 13,
                active && error ? ui.c.red : ui.c.line2, active && !error || complete ? 0 : 1.5f));
        row.addView(number, PhoneUi.lp(ui.dp(26), ui.dp(26)));

        LinearLayout words = ui.vbox();
        words.addView(titleLine(VdSetupFlow.stepTitle(flow, st), complete ? null : VdSetupFlow.stepTime(flow, st),
                active), PhoneUi.fillW());
        if (active && st == Step.PAIR) {
            pairBody(words, c, m);
        } else {
            String body = VdSetupFlow.stepBody(flow, st);
            if (active && body != null) words.addView(stepBody(body), ui.topMargin(PhoneUi.fillW(), 3));
            String path = path(st);
            if (path != null) words.addView(host.breadcrumb(path), ui.topMargin(PhoneUi.fillW(), 6));
            if (active) {
                if (st == Step.DEV) words.addView(ui.text(Copy.VD_STEP2_NOTE, PhoneType.VD_STEP_NOTE, ui.c.text3),
                        ui.topMargin(PhoneUi.fillW(), 2));
                View status = statusRow(st, c);
                if (status != null) words.addView(status, ui.topMargin(PhoneUi.fillW(), 10));
                actions(words, st, c, m);
            }
        }
        LinearLayout.LayoutParams p = PhoneUi.weight1();
        p.leftMargin = ui.dp(12);
        row.addView(words, p);
        return row;
    }

    private TextView stepBody(String body) {
        return ui.text(host.marked(body, ui.c.text1), PhoneType.VD_STEP_BODY, ui.c.text2);
    }

    /**
     * 第 3 步「配对」的整块内容（当前步时）：通知提示卡、说明、①②③、通知示意图、状态行、按钮。
     * 配对方式（现在是在镜投通知里填配对码；以后可能换成扫电视上的二维码，填码作后备）只改这一处，
     * 步骤圈、标题行、耗时和前后步骤不动。
     */
    private void pairBody(LinearLayout words, VdSetupFlow.Ctx c, Model m) {
        VdBuiltinUi.State s = c.s;
        if (VdSetupFlow.notifText(s.notif) != null) words.addView(notifCard(s.notif), ui.topMargin(PhoneUi.fillW(), 8));
        String body = VdSetupFlow.stepBody(flow, Step.PAIR);
        if (body != null) words.addView(stepBody(body), ui.topMargin(PhoneUi.fillW(), 3));
        int gap = 3;
        for (String line : new String[] {CopyVdSetup.VD_HS3_A, CopyVdSetup.VD_HS3_B, CopyVdSetup.VD_HS3_C}) {
            words.addView(numbered(line), ui.topMargin(PhoneUi.fillW(), gap));
            gap = 6;
        }
        words.addView(ui.text(CopyVdSetup.VD_HS3_NOLOCK, PhoneType.VD_STEP_NOTE, ui.c.text3),
                ui.topMargin(PhoneUi.fillW(), 6));
        words.addView(sketch(), ui.topMargin(PhoneUi.fillW(), 10));
        View status = statusRow(Step.PAIR, c);
        if (status != null) words.addView(status, ui.topMargin(PhoneUi.fillW(), 10));
        actions(words, Step.PAIR, c, m);
    }

    private static String path(Step st) {
        switch (st) {
            case DEV: return Copy.VD_STEP2_PATH;
            case WD: return Copy.VD_REACT1_PATH;
            default: return null;
        }
    }

    private boolean stepError(Step st, VdSetupFlow.Ctx c) {
        switch (st) {
            case WD: return !c.sys.wifi;
            case PAIR: return c.s.pair.error();
            case PREPARE: return c.s.helper.failed();
            default: return false;
        }
    }

    /** 标题行：标题（可换行）+ 右侧耗时（12 sp text3，单行，放不下时标题让位）。 */
    private View titleLine(String title, String time, boolean active) {
        LinearLayout line = ui.hbox();
        line.setGravity(Gravity.TOP);
        TextView t = ui.text(title, active ? PhoneType.VD_STEP_TITLE : PhoneType.VD_STEP_TITLE_DIM,
                active ? ui.c.text1 : ui.c.text2);
        line.addView(t, PhoneUi.weight1());
        if (time != null) {
            TextView tm = ui.text(time, PhoneType.SECTION_NOTE, ui.c.text3);
            PhoneType.singleLine(tm);
            LinearLayout.LayoutParams tp = PhoneUi.wrap();
            tp.leftMargin = ui.dp(8);
            tp.topMargin = Math.max(0, Math.round((t.getLineHeight() - tm.getLineHeight()) / 2f));
            line.addView(tm, tp);
        }
        return line;
    }

    /** 小序号行：14 sp text2 行高 1.6，行首「①」用 text1 600；**…** 加粗。 */
    private TextView numbered(String value) {
        VdUi.Marked marked = VdUi.marked(value);
        SpannableString text = new SpannableString(marked.text);
        for (int i = 0; i + 1 < marked.bold.length; i += 2) {
            text.setSpan(new TypefaceSpan(PhoneType.SEMIBOLD), marked.bold[i], marked.bold[i + 1],
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new ForegroundColorSpan(ui.c.text1), marked.bold[i], marked.bold[i + 1],
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (text.length() > 0) {
            text.setSpan(new TypefaceSpan(PhoneType.SEMIBOLD), 0, 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new ForegroundColorSpan(ui.c.text1), 0, 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return ui.text(text, PhoneType.VD_STEP_LINE, ui.c.text2);
    }

    /** 步骤状态行（§12.10.3）：12.5 sp 600 amberText + 14 图标；出错时 red + info。 */
    private View statusRow(Step st, VdSetupFlow.Ctx c) {
        String text;
        Mark mark;
        switch (st) {
            case WD:
                if (c.sys.wifi) return null;
                text = CopyVdSetup.VD_HS2_NOWIFI;
                mark = Mark.ERROR;
                break;
            case PAIR:
                text = VdSetupFlow.pairStatus(c.s.pair);
                mark = VdSetupFlow.pairMark(c.s.pair);
                break;
            case PREPARE:
                text = VdSetupFlow.prepareStatus(c.s, c.sys, VdSetupFlow.noPairStepBefore(flow));
                mark = c.s.helper.failed() ? Mark.ERROR : c.s.helper.launching() ? Mark.SPIN : Mark.NONE;
                break;
            default:
                return null;
        }
        if (text == null) return null;
        int color = mark == Mark.ERROR ? ui.c.red : ui.c.amberText;
        LinearLayout line = ui.hbox();
        line.setGravity(Gravity.TOP);
        TextView label = ui.text(text, PhoneType.VD_STATE, color);
        LinearLayout.LayoutParams ip = PhoneUi.lp(ui.dp(14), ui.dp(14));
        ip.topMargin = Math.max(0, Math.round((label.getLineHeight() - ui.dp(14)) / 2f));
        ip.rightMargin = ui.dp(6);
        if (mark == Mark.SPIN) {
            ProgressBar spin = new ProgressBar(activity);
            spin.setIndeterminate(true);
            spin.setIndeterminateTintList(ColorStateList.valueOf(ui.c.amber));
            if (!PhoneUi.animationsOn() || host.testing()) spin.setIndeterminateDrawable(
                    ui.iconDrawable("refresh", 14, ui.c.amber));
            line.addView(spin, ip);
        } else if (mark != Mark.NONE) {
            line.addView(ui.icon(mark == Mark.BELL ? "bell" : "info", 14, color), ip);
        }
        line.addView(label, PhoneUi.weight1());
        line.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        return line;
    }

    /** 这一步的按钮。 */
    private void actions(LinearLayout words, Step st, VdSetupFlow.Ctx c, Model m) {
        switch (st) {
            case DEV:
                words.addView(primary(Copy.VD_STEP2_BTN, () -> host.settings(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))),
                        ui.topMargin(PhoneUi.wrap(), 10));
                break;
            case WD:
                if (!c.sys.wifi) {
                    words.addView(primary(CopyVdSetup.VD_HS2_WIFI_BTN, this::wifiSettings), ui.topMargin(PhoneUi.wrap(), 10));
                    break;
                }
                words.addView(primary(Copy.VD_REACT1_BTN, host::wirelessDebugging), ui.topMargin(PhoneUi.wrap(), 10));
                if (c.sys.wd == VdRoute.Wd.UNKNOWN) words.addView(ui.link(CopyVdSetup.VD_HS2_NEXT, null, true, false,
                        v -> wirelessAcknowledged()), PhoneUi.wrap());
                break;
            case WIFI:
                words.addView(primary(CopyVdSetup.VD_HR_WIFI_BTN, this::wifiSettings), ui.topMargin(PhoneUi.wrap(), 10));
                break;
            case PAIR: {
                String label = VdSetupFlow.pairButton(c.s.pair);
                if (label != null) words.addView(primary(label, () -> startPairing(c.s.notif)),
                        ui.topMargin(PhoneUi.wrap(), 10));
                if (VdSetupFlow.pairReopen(c.s.pair)) words.addView(ui.link(CopyVdSetup.VD_HS3_REOPEN, null, true,
                        false, v -> host.wirelessDebugging()), ui.topMargin(PhoneUi.wrap(), 4));
                break;
            }
            case PREPARE:
                if (!c.s.helper.failed()) break;
                // 集成检视 M5：不在 Wi‑Fi / 无线调试关着时给对应的去处，「再试一次」「重新配对」都没用
                switch (VdSetupFlow.prepareFix(c.s, c.sys)) {
                    case WIFI:
                        words.addView(primary(CopyVdSetup.VD_HS2_WIFI_BTN, this::wifiSettings),
                                ui.topMargin(PhoneUi.wrap(), 10));
                        break;
                    case WIRELESS:
                        words.addView(primary(Copy.VD_REACT1_BTN, host::wirelessDebugging),
                                ui.topMargin(PhoneUi.wrap(), 10));
                        // 开关读不到时看不出开没开：打开后给一个「再试一次」
                        words.addView(ui.link(CopyVdSetup.VD_HS4_RETRY, null, true, false, v -> retry()), PhoneUi.wrap());
                        break;
                    default:
                        words.addView(primary(CopyVdSetup.VD_HS4_RETRY, this::retry), ui.topMargin(PhoneUi.wrap(), 10));
                        words.addView(ui.link(CopyVdSetup.VD_HS4_REPAIR, null, true, false, v -> repair()),
                                PhoneUi.wrap());
                        break;
                }
                break;
            default:
                break;
        }
    }

    private TextView primary(String label, Runnable action) {
        TextView button = ui.nbtn(label, v -> action.run());
        button.setTextColor(ui.c.ink);
        ui.clickable(button, ui.rect(ui.c.amber, 22), 22, v -> action.run());
        return button;
    }

    private void wirelessAcknowledged() {
        wdAck = true;
        drawn = null;
        if (!host.testing() && flow != Flow.SETUP) host.engine().prepare(VdBuiltinActions.Trigger.ENVIRONMENT_CHANGED);
        host.refreshBuiltin();
    }

    /** Wi‑Fi 设置：Android 10+ 的面板，打不开退到 Wi‑Fi 设置页。 */
    private void wifiSettings() {
        host.settings(new Intent(Settings.Panel.ACTION_WIFI), new Intent(Settings.ACTION_WIFI_SETTINGS));
    }

    /** 「再试一次」：清掉这一轮的失败记录，重来一轮。 */
    private void retry() {
        repairAgain = false;
        drawn = null;
        if (!host.testing()) host.engine().prepare(VdBuiltinActions.Trigger.USER_RETRY);
        host.refreshBuiltin();
    }

    /**
     * 「重新配对」：回到配对那一步（V41）。页上没有配对那一步的（V49 一步页、V50 / V51 / V53）先换成重新配对页
     * （集成检视 M5：原来只有 V49 换，别的页点了没反应）。
     */
    private void repair() {
        if (VdSetupFlow.noPairStepBefore(flow)) {
            open(Flow.REPAIR);
        }
        repairByUser();
        drawn = null;
        host.refreshBuiltin();
    }

    /** 钥匙还在也再配一次（V49、V50 / V51 / V53 的「重新配对」，镜投助手设置页的「重新配对」）。 */
    void repairByUser() {
        repairAgain = true;
        repairVoluntary = true;
        repairSessionSeen = false;
    }

    // ---------------- 第 3 步：配对 ----------------

    /**
     * 「开始配对」（§12.10.4，同一次点击里）：通知权限 → 开始配对会话 → 跳到无线调试页。Android 13+ 没授权先弹系统授权框，
     * 授权后接着做；永久拒绝、频道被关不开始（页面上的提醒卡给去处）。
     */
    private void startPairing(Notif notif) {
        if (host.testing()) return;
        if (notif == Notif.PERM && Build.VERSION.SDK_INT >= 33) {
            startAfterPermission = true;
            activity.requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_PAIR_NOTIF);
            return;
        }
        if (!VdSetupFlow.canStartPairing(notif)) {
            helpChoice = null;
            drawn = null;
            host.refreshBuiltin();
            return;
        }
        repairSessionSeen = repairAgain;
        host.engine().startPairing();
        host.wirelessDebugging();
    }

    void permissionResult(boolean granted) {
        if (!startAfterPermission) return;
        startAfterPermission = false;
        drawn = null;
        if (granted) {
            repairSessionSeen = repairAgain;
            host.engine().startPairing();
            host.wirelessDebugging();
        }
        host.refreshBuiltin();
    }

    /** V46 提醒卡（§3.1.6 notice 的 warn 样式，没有标题）：正文 + 去处按钮。 */
    private View notifCard(Notif n) {
        LinearLayout card = ui.hbox();
        card.setGravity(Gravity.TOP);
        card.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        card.setBackground(ui.rect(ui.c.surface1, 14, ui.c.amberLine, 1));
        FrameLayout ic = new FrameLayout(activity);
        ic.setBackground(ui.rect(ui.c.amberSoft, 14));
        ic.addView(ui.icon("bell", 16, ui.c.amberText), new FrameLayout.LayoutParams(ui.dp(16), ui.dp(16), Gravity.CENTER));
        card.addView(ic, PhoneUi.lp(ui.dp(28), ui.dp(28)));
        LinearLayout words = ui.vbox();
        words.addView(ui.text(VdSetupFlow.notifText(n), PhoneType.NOTICE_BODY, ui.c.text1));
        words.addView(ui.nbtn(VdSetupFlow.notifButton(n), v -> fixNotifications(n)), ui.topMargin(PhoneUi.wrap(), 8));
        LinearLayout.LayoutParams wp = PhoneUi.weight1();
        wp.leftMargin = ui.dp(10);
        card.addView(words, wp);
        return card;
    }

    private void fixNotifications(Notif n) {
        if (host.testing()) return;
        String pkg = activity.getPackageName();
        Intent app = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg);
        switch (n) {
            case PERM:
                if (Build.VERSION.SDK_INT >= 33) {
                    activity.requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_PAIR_NOTIF);
                }
                break;
            case PERM_DENIED:
                host.settings(app);
                break;
            default: {
                boolean appOn = activity.getSystemService(android.app.NotificationManager.class).areNotificationsEnabled();
                Intent channel = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, pkg).putExtra(Settings.EXTRA_CHANNEL_ID,
                        com.local.mirror.sender.adb.AdbPairingNotifier.channelId(activity));
                if (appOn) host.settings(channel, app);
                else host.settings(app);
                break;
            }
        }
    }

    /** 镜投通知示意图（§12.10.3：沿用 V34 的示意图，只换字和小图标）。 */
    private View sketch() {
        LinearLayout box = ui.vbox();
        box.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(12));
        box.setBackground(ui.rect(ui.c.bg, 14, ui.c.line2, 1));
        LinearLayout head = ui.hbox();
        View handle = new View(activity);
        handle.setBackground(ui.rect(ui.c.line2, 2));
        head.addView(ui.text(Copy.VD_SKETCH_HEAD, PhoneType.VD_STEP_NOTE, ui.c.text3), PhoneUi.weight1());
        head.addView(handle, PhoneUi.lp(ui.dp(28), ui.dp(4)));
        box.addView(head, PhoneUi.fillW());

        LinearLayout card = ui.vbox();
        card.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(12));
        card.setBackground(ui.rect(ui.c.surface2, 12));
        LinearLayout app = ui.hbox();
        FrameLayout dot = new FrameLayout(activity);
        dot.setBackground(ui.rect(ui.c.amberSoft, 9));
        android.widget.ImageView mark = new android.widget.ImageView(activity);
        mark.setImageResource(R.drawable.ic_notify);
        mark.setImageTintList(ColorStateList.valueOf(ui.c.amberText));
        dot.addView(mark, new FrameLayout.LayoutParams(ui.dp(12), ui.dp(12), Gravity.CENTER));
        app.addView(dot, PhoneUi.lp(ui.dp(18), ui.dp(18)));
        LinearLayout.LayoutParams an = PhoneUi.wrap();
        an.leftMargin = ui.dp(6);
        app.addView(ui.text(CopyVdSetup.VD_HP_SKETCH_APP, PhoneType.VD_STEP_NOTE, ui.c.text2), an);
        card.addView(app, PhoneUi.fillW());
        card.addView(ui.text(CopyVdSetup.VD_HP_SKETCH_TITLE, PhoneType.ROW_TITLE, ui.c.text1),
                ui.topMargin(PhoneUi.fillW(), 6));

        LinearLayout actions = ui.hbox();
        TextView input = ui.text(CopyVdSetup.VD_HP_SKETCH_BTN, PhoneType.VD_STEP_NOTE, ui.c.amberText);
        input.setGravity(Gravity.CENTER);
        input.setPadding(ui.dp(10), 0, ui.dp(10), 0);
        input.setMinHeight(ui.dp(28));
        input.setBackground(ui.rect(ui.c.amberSoft, 14, ui.c.amber, 1.5f));
        actions.addView(input, PhoneUi.wrap());
        actions.addView(host.marker(1), host.markerLp());
        card.addView(actions, ui.topMargin(PhoneUi.fillW(), 8));

        LinearLayout field = ui.hbox();
        field.setPadding(ui.dp(10), 0, ui.dp(6), 0);
        field.setMinimumHeight(ui.dp(32));
        field.setBackground(ui.rect(ui.c.bg, 10, ui.c.amberLine, 1.5f));
        field.addView(ui.text(CopyVdSetup.VD_HP_SKETCH_FIELD, PhoneType.VD_STEP_NOTE, ui.c.text3), PhoneUi.weight1());
        field.addView(ui.icon("chev", 16, ui.c.amberText), PhoneUi.lp(ui.dp(16), ui.dp(16)));
        LinearLayout fieldRow = ui.hbox();
        fieldRow.addView(field, PhoneUi.weight1());
        fieldRow.addView(host.marker(2), host.markerLp());
        card.addView(fieldRow, ui.topMargin(PhoneUi.fillW(), 8));
        box.addView(card, ui.topMargin(PhoneUi.fillW(), 8));

        box.addView(ui.text(CopyVdSetup.VD_HP_SKETCH_CAP, PhoneType.VD_STEP_NOTE, ui.c.text2),
                ui.topMargin(PhoneUi.fillW(), 8));
        box.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        for (int i = 0; i < box.getChildCount(); i++) {
            box.getChildAt(i).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
        box.setScreenReaderFocusable(true);
        box.setContentDescription(CopyVdSetup.VD_HP_SKETCH_CAP);
        return box;
    }

    /** 「遇到问题？」折叠（§12.10.3）：一行 48 dp；展开后每条前加粗短标题，条间 10 dp。 */
    private View help(VdBuiltinUi.State s, Model m) {
        boolean open = VdSetupFlow.helpExpanded(s.pair, s.notif, helpChoice);
        LinearLayout box = ui.vbox();
        LinearLayout row = ui.hbox();
        row.setMinimumHeight(ui.dp(48));
        row.setPadding(ui.dp(4), 0, ui.dp(4), 0);
        row.addView(ui.icon("help", 18, ui.c.text2), PhoneUi.lp(ui.dp(18), ui.dp(18)));
        LinearLayout.LayoutParams tp = PhoneUi.weight1();
        tp.leftMargin = ui.dp(10);
        row.addView(ui.text(CopyVdSetup.VD_HP_HELP_TITLE, PhoneType.AROW, ui.c.text1), tp);
        row.addView(ui.icon(open ? "chevd" : "chev", 16, ui.c.text3), PhoneUi.lp(ui.dp(16), ui.dp(16)));
        ui.clickable(row, ui.rect(0, 12), 12, v -> {
            helpChoice = !open;
            drawn = null;
            host.refreshBuiltin();
        });
        row.setContentDescription(CopyVdSetup.VD_HP_HELP_TITLE);
        if (Build.VERSION.SDK_INT >= 30) row.setStateDescription(open ? "已展开" : "已收起");
        box.addView(row, PhoneUi.fillW());
        if (!open) return box;
        LinearLayout items = ui.vbox();
        items.setPadding(ui.dp(32), 0, ui.dp(4), ui.dp(4));
        items.addView(helpItem(CopyVdSetup.VD_HP_HELP_NONOTIF), PhoneUi.fillW());
        items.addView(helpItem(CopyVdSetup.VD_HP_HELP_NOBTN), ui.topMargin(PhoneUi.fillW(), 10));
        items.addView(helpItem(CopyVdSetup.VD_HP_HELP_LOCKED), ui.topMargin(PhoneUi.fillW(), 10));
        items.addView(helpItem(CopyVdSetup.VD_HP_HELP_MANUAL), ui.topMargin(PhoneUi.fillW(), 10));
        items.addView(ui.link(CopyVdSetup.VD_HP_MANUAL_LINK, null, true, false, v -> host.openManual()), PhoneUi.wrap());
        if (m.shizukuInstalled) {
            items.addView(helpItem(CopyVdSetup.VD_HP_HELP_SHIZUKU), ui.topMargin(PhoneUi.fillW(), 6));
            items.addView(ui.link(CopyVdHelper.VD_HZ_LINK, null, true, false, v -> links.shizuku()), PhoneUi.wrap());
        }
        box.addView(items, PhoneUi.fillW());
        return box;
    }

    private TextView helpItem(String value) {
        return ui.text(host.marked(value, ui.c.text1), PhoneType.NOTICE_BODY, ui.c.text2);
    }

    // ---------------- 设置好了（V10 改）----------------

    private void renderDone(VdBuiltinUi.State s) {
        LinearLayout content = host.page(flow == Flow.REPAIR ? CopyVdSetup.VD_HR_REPAIR_TITLE : Copy.VD_SETUP_TITLE);
        content.addView(host.okCard(VdSetupFlow.doneTitle(flow), CopyVdSetup.VD_HS_OK_BODY), ui.topMargin(PhoneUi.fillW(), 8));
        TextView auto = ui.text(VdSetupFlow.doneAuto(s), PhoneType.NOTICE_BODY, ui.c.text2);
        auto.setPadding(ui.dp(4), 0, ui.dp(4), 0);
        content.addView(auto, ui.topMargin(PhoneUi.fillW(), 12));
        if (expireCardShown == null) expireCardShown = VdSetupFlow.showExpireCard(s);
        if (expireCardShown) content.addView(expireCard(expireOn || s.expireOff), ui.topMargin(PhoneUi.fillW(), 12));
        content.addView(ui.link(CopyVdHelper.VD_HM_ENTRY, "gear", true, false, v -> links.manage()),
                ui.topMargin(PhoneUi.wrap(), 8));
        content.addView(ui.tip("shield", CopyVdSetup.VD_HS_SCOPE), ui.topMargin(PhoneUi.fillW(), 12));
        host.dockButton(VdSetupFlow.doneCta(host.hasNext(), host.selected()), host::builtinDone);
    }

    /** 开关卡「不让配对过期」（§3.1.11 开关行 + 副文）：默认关，拨开 = 打开 V54；重新配对过来的描边强调。 */
    /** @param on 开关显示的值：这一页里打开过，或者实际已经不过期（比如在镜投助手设置里打开的） */
    private View expireCard(boolean on) {
        LinearLayout card = ui.hbox();
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        card.setBackground(ui.rect(ui.c.surface1, 14, flow == Flow.REPAIR ? ui.c.amberLine : ui.c.line, 1));
        LinearLayout words = ui.vbox();
        words.addView(ui.text(CopyVdSetup.VD_HC_CARD_TITLE, PhoneType.ROW_TITLE_SMALL, ui.c.text1));
        words.addView(ui.text(VdSetupFlow.expireBody(flow, repairVoluntary), PhoneType.ROW_SUB, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 3));
        LinearLayout.LayoutParams wp = PhoneUi.weight1();
        wp.rightMargin = ui.dp(12);
        card.addView(words, wp);
        View toggle = ui.toggle(on);
        card.addView(toggle);
        card.setContentDescription(CopyVdSetup.VD_HC_CARD_TITLE);
        if (Build.VERSION.SDK_INT >= 30) card.setStateDescription(on ? "已开启" : "已关闭");
        ui.clickable(card, ui.rect(ui.c.surface1, 14, flow == Flow.REPAIR ? ui.c.amberLine : ui.c.line, 1), 14, v -> {
            if (on || host.testing()) return; // 拨关在「镜投助手设置」里（V55）
            links.askExpire(flow, ok -> {
                expireOn = ok;
                drawn = null;
                host.refreshBuiltin();
            });
        });
        return card;
    }

    // ---------------- 手动填码面板（V47）----------------

    /** 面板内容：6 位输入框；找不到弹框后多一个端口框。提交后由调用方关面板，第 3 步进入 V44。 */
    View manualPanel(boolean askPort, Runnable onDone, Runnable onCancel) {
        LinearLayout view = ui.vbox();
        EditText code = field(CopyVdSetup.VD_HP_MANUAL_CODE, 6);
        view.addView(code, PhoneUi.fillW());
        TextView codeErr = ui.text(CopyVdSetup.VD_HP_MANUAL_BAD, PhoneType.HELP, ui.c.red);
        codeErr.setVisibility(View.GONE);
        codeErr.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        view.addView(codeErr, ui.topMargin(PhoneUi.fillW(), 6));
        EditText port = null;
        TextView portErr = null;
        if (askPort) {
            view.addView(ui.text(CopyVdSetup.VD_HP_MANUAL_PORT, PhoneType.HELP, ui.c.text1), ui.topMargin(PhoneUi.fillW(), 14));
            // 标签在上面，框里不再放提示字（放不下）；读屏读标签
            port = field(null, 5);
            port.setContentDescription(CopyVdSetup.VD_HP_MANUAL_PORT);
            view.addView(port, ui.topMargin(PhoneUi.fillW(), 6));
            view.addView(ui.text(CopyVdSetup.VD_HP_MANUAL_PORT_HINT, PhoneType.HELP, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 6));
            portErr = ui.text(CopyVdSetup.VD_HP_MANUAL_BADPORT, PhoneType.HELP, ui.c.red);
            portErr.setVisibility(View.GONE);
            view.addView(portErr, ui.topMargin(PhoneUi.fillW(), 4));
        }
        TextView submit = ui.btn2(CopyVdSetup.VD_HP_MANUAL_SUBMIT, true, null);
        EditText portField = port;
        TextView portError = portErr;
        Runnable refreshButton = () -> submit.setAlpha(code.length() == 6 ? 1f : .4f);
        refreshButton.run();
        code.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                codeErr.setVisibility(View.GONE);
                refreshButton.run();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        ui.clickable(submit, ui.rect(ui.c.amber, 24), 24, v -> {
            String c = code.getText().toString();
            Integer p = null;
            boolean ok = VdSetupFlow.validCode(c);
            codeErr.setVisibility(ok ? View.GONE : View.VISIBLE);
            if (portField != null && portField.length() > 0) {
                p = VdSetupFlow.parsePort(portField.getText().toString());
                portError.setVisibility(p == null ? View.VISIBLE : View.GONE);
                if (p == null) ok = false;
            }
            if (!ok) return;
            if (!host.testing()) host.engine().submitCode(c, p);
            onDone.run();
        });
        view.addView(submit);
        view.addView(ui.btn2(Copy.P_MANUAL_CANCEL, false, v -> onCancel.run()));
        return view;
    }

    private EditText field(String hint, int max) {
        EditText f = new EditText(activity);
        f.setInputType(InputType.TYPE_CLASS_NUMBER);
        f.setFilters(new InputFilter[] {new InputFilter.LengthFilter(max)});
        f.setSingleLine(true);
        PhoneType.apply(f, PhoneType.FIELD);
        f.setTextColor(ui.c.text1);
        f.setHintTextColor(ui.c.text3);
        f.setHint(hint);
        f.setContentDescription(hint);
        f.setTypeface(PhoneType.NUM, Typeface.NORMAL);
        f.setMinHeight(ui.dp(56));
        f.setPadding(ui.dp(14), ui.dp(6), ui.dp(14), ui.dp(6));
        f.setBackground(ui.rect(ui.c.bg, 14, ui.c.text3, 1.5f));
        f.setOnFocusChangeListener((v, focused) -> f.setBackground(ui.rect(ui.c.bg, 14,
                focused ? ui.c.amberLine : ui.c.text3, 1.5f)));
        return f;
    }
}
