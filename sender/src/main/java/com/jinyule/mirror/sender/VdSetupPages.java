package com.jinyule.mirror.sender;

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
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.jinyule.mirror.sender.VdBuiltinUi.Helper;
import com.jinyule.mirror.sender.VdBuiltinUi.Notif;
import com.jinyule.mirror.sender.VdBuiltinUi.Pair;
import com.jinyule.mirror.sender.VdSetupFlow.Flow;
import com.jinyule.mirror.sender.VdSetupFlow.Mark;
import com.jinyule.mirror.sender.VdSetupFlow.Step;
import com.jinyule.mirror.sender.a11y.A11yAssist;
import com.jinyule.mirror.sender.a11y.SettingsNav;
import com.jinyule.mirror.sender.vd.VdRoute;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;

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
        /**
         * 新鲜的、能显示二维码的电视（30 秒内应答带 pairQr；按「正在投屏的 → 首页选中的 → 最近连过的」排好；
         * DESIGN-qr-pairing §2.1）。空 = 没有，第 3 步是配对码版。
         */
        final List<VdBuiltinUi.QrTv> qrTvs;
        /** 本机名字（和投屏时报给电视的同源；V64 foreign 的提醒里用）。 */
        final String phone;

        Model(VdBuiltinUi.State s, VdBuiltinUi.Sys sys, VdRoute.Route route, boolean shizukuWasReady,
                boolean shizukuInstalled) {
            this(s, sys, route, shizukuWasReady, shizukuInstalled, java.util.Collections.emptyList(), "");
        }

        Model(VdBuiltinUi.State s, VdBuiltinUi.Sys sys, VdRoute.Route route, boolean shizukuWasReady,
                boolean shizukuInstalled, List<VdBuiltinUi.QrTv> qrTvs, String phone) {
            this.s = s;
            this.sys = sys;
            this.route = route;
            this.shizukuWasReady = shizukuWasReady;
            this.shizukuInstalled = shizukuInstalled;
            this.qrTvs = qrTvs == null ? java.util.Collections.emptyList() : qrTvs;
            this.phone = phone == null ? "" : phone;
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
    /** 弹授权框前点的是「在电视上显示二维码」：授权后开的是二维码会话（null = 配对码会话）。 */
    private VdBuiltinUi.QrTv startQrAfterPermission;
    /** 用户选了配对码版，可以手动换回二维码版（§2.1）。 */
    boolean codeChosen;
    /** 这次打开设置页后点过开始配对、填过配对码或已开二维码会话。 */
    boolean pairingInteracted;
    /** V68 里选的电视（键）；null = 按默认顺序。 */
    String qrPickKey;
    /** V41 qr_none 点了「找电视」，正在找（≤ 1.5 秒）。 */
    boolean qrFinding;
    /** 点了显示二维码、还在等电视回话：电视显示后进画中画并打开无线调试（§3.1 第 3 条）。 */
    private boolean qrAwaitShown;
    /** 这一页上次开二维码会话用的电视：「再显示一次」时它不在名单里了也接着用它。 */
    private VdBuiltinUi.QrTv lastQrTv;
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
        startQrAfterPermission = null;
        codeChosen = false;
        pairingInteracted = false;
        qrPickKey = null;
        qrFinding = false;
        qrAwaitShown = false;
        lastQrTv = null;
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

    /** 第 3 步用哪一版（§2.1）。 */
    VdSetupFlow.PairVariant variant(Model m, VdBuiltinUi.State s) {
        return VdSetupFlow.pairVariant(s.pair, codeChosen, !m.qrTvs.isEmpty());
    }

    /** 自动发现完成后，只更新还没开始操作的第 3 步。「找电视」由自己的回调更新。 */
    void qrDiscoveryFinished(Model m) {
        if (!pairingInteracted && !codeChosen && !startAfterPermission && !qrFinding && m.s.pair == Pair.NONE
                && !m.qrTvs.isEmpty() && currentStep(m) == Step.PAIR) {
            render(m);
        }
    }

    void render(Model m) {
        if (flow == null) return;
        VdSetupFlow.Ctx c = ctx(m);
        qrShownCheck(c.s);
        List<Step> steps = VdSetupFlow.steps(flow, c.sys.dev);
        int current = VdSetupFlow.current(flow, c);
        Step at = current < steps.size() ? steps.get(current) : null;
        SettingsNav.Goal assistGoal = at == null || host.testing() ? null : VdSetupFlow.assistGoal(flow, at, c);
        A11yAssist assist = assistGoal == null ? null : A11yAssist.get(activity);
        Object state = Arrays.asList(flow, current, c.s, c.sys, wdAck, helpChoice, expireOn, host.hasNext(),
                m.shizukuWasReady, m.shizukuInstalled, host.selected() == null, m.qrTvs, m.phone, codeChosen,
                qrPickKey, qrFinding, assistGoal, assist == null ? null : assist.phase(),
                assist == null ? null : assist.mode(), host.names());
        if (state.equals(drawn)) return;
        drawn = state;
        if (current >= steps.size() && flow.endsWithDone()) {
            renderDone(c.s);
            return;
        }
        // 同一流程、同一步按新状态重画（展开「遇到问题？」、引擎状态变化）时保留滚动位置
        LinearLayout content = host.page(VdSetupFlow.title(flow), Arrays.asList("setup", flow, current));
        String lead = VdSetupFlow.lead(flow, c.s, m.shizukuWasReady, repairVoluntary);
        if (lead != null) content.addView(host.lead(lead), PhoneUi.fillW());
        if (assist != null) content.addView(assistCard(assist, assistGoal), ui.topMargin(PhoneUi.fillW(), lead == null ? 8 : 14));
        LinearLayout group = host.steps();
        for (int i = 0; i < steps.size(); i++) {
            Step st = steps.get(i);
            if (VdSetupFlow.hiddenUntilReached(flow, st) && current < i) continue;
            group.addView(step(i + 1, i == current ? 0 : i < current ? 1 : -1, st, c, m));
        }
        content.addView(group, ui.topMargin(PhoneUi.fillW(), lead == null ? 8 : 16));
        Step now = current < steps.size() ? steps.get(current) : null;
        if (now == Step.PAIR) content.addView(variant(m, c.s).qr() ? qrHelp(c.s, m) : help(c.s, m),
                ui.topMargin(PhoneUi.fillW(), 8));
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

    // ---------------- 让镜投帮你点（DAY-a11y-pairing） ----------------

    /**
     * 「让镜投帮你点」卡：无障碍能用（已连上或镜投能临时打开）时一键「帮我点」；首次设置只能请用户在系统里打开时，
     * 先一句话说清只做什么，再一键直达镜投的无障碍详情页，打开后由服务自己接着点（{@link A11yAssist#armAfterEnable}）。
     * 不开无障碍时下面的步骤照旧。
     */
    /**
     * 卡片标题。卡底是 {@code surface1}，标题用正文色 {@code text1}：原来用的 {@code ink} 是琥珀底上的字色，
     * 深色模式下和卡底几乎同色（约 1.0 : 1，DAY2-selftest O41）。
     */
    static TextView assistTitle(PhoneUi ui) {
        return ui.text(CopyA11y.A11Y_TITLE, PhoneType.ROW_ADDR, ui.c.text1);
    }

    private View assistCard(A11yAssist a, SettingsNav.Goal goal) {
        LinearLayout card = ui.hbox();
        card.setGravity(Gravity.TOP);
        card.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        card.setBackground(ui.rect(ui.c.surface1, 14, ui.c.amberLine, 1));
        FrameLayout ic = new FrameLayout(activity);
        ic.setBackground(ui.rect(ui.c.amberSoft, 14));
        ic.addView(ui.icon("bolt", 16, ui.c.amberText), new FrameLayout.LayoutParams(ui.dp(16), ui.dp(16), Gravity.CENTER));
        card.addView(ic, PhoneUi.lp(ui.dp(28), ui.dp(28)));
        LinearLayout words = ui.vbox();
        words.addView(assistTitle(ui), PhoneUi.fillW());
        A11yAssist.Phase p = a.phase();
        if (p.active()) {
            String body = p == A11yAssist.Phase.CONFIRM ? CopyA11y.A11Y_CONFIRM
                    : p == A11yAssist.Phase.USER_SWITCH ? CopyA11y.A11Y_USER_SWITCH
                    : p == A11yAssist.Phase.READING || p == A11yAssist.Phase.PAIRING ? CopyA11y.A11Y_READING
                    : CopyA11y.A11Y_RUNNING;
            words.addView(assistText(body), ui.topMargin(PhoneUi.fillW(), 4));
            words.addView(ui.link(CopyA11y.A11Y_STOP, null, true, false, v -> a.stop()), ui.topMargin(PhoneUi.wrap(), 6));
        } else {
            A11yAssist.Mode mode = a.mode();
            if (p == A11yAssist.Phase.FAILED) {
                words.addView(assistText(CopyA11y.A11Y_FAILED), ui.topMargin(PhoneUi.fillW(), 4));
            }
            if (mode == A11yAssist.Mode.MANUAL) {
                words.addView(assistText(CopyA11y.A11Y_BODY_NEED), ui.topMargin(PhoneUi.fillW(), 4));
                words.addView(ui.text(CopyA11y.A11Y_ENABLE_HINT, PhoneType.VD_STEP_NOTE, ui.c.text3),
                        ui.topMargin(PhoneUi.fillW(), 4));
                words.addView(primary(CopyA11y.A11Y_BTN_ENABLE, () -> enableAssist(a, goal)), ui.topMargin(PhoneUi.wrap(), 10));
                if (Build.VERSION.SDK_INT >= 33) {
                    words.addView(ui.text(CopyA11y.A11Y_RESTRICTED, PhoneType.VD_STEP_NOTE, ui.c.text3),
                            ui.topMargin(PhoneUi.fillW(), 8));
                    words.addView(ui.link(CopyA11y.A11Y_RESTRICTED_BTN, null, true, false, v -> appInfo()), PhoneUi.wrap());
                }
            } else {
                if (p != A11yAssist.Phase.FAILED) {
                    words.addView(assistText(CopyA11y.A11Y_BODY_ON), ui.topMargin(PhoneUi.fillW(), 4));
                }
                words.addView(primary(p == A11yAssist.Phase.FAILED ? CopyA11y.A11Y_RETRY : CopyA11y.A11Y_BTN_GO,
                        () -> startAssist(a, goal)), ui.topMargin(PhoneUi.wrap(), 10));
            }
        }
        LinearLayout.LayoutParams wp = PhoneUi.weight1();
        wp.leftMargin = ui.dp(10);
        card.addView(words, wp);
        return card;
    }

    private TextView assistText(String body) {
        return ui.text(host.marked(body, ui.c.text1), PhoneType.NOTICE_BODY, ui.c.text1);
    }

    private void startAssist(A11yAssist a, SettingsNav.Goal goal) {
        if (host.testing()) return;
        a.acknowledge();
        if (goal == SettingsNav.Goal.PAIR) {
            chooseCodeForPairing();
            repairSessionSeen = repairAgain;
        }
        a.start(goal);
    }

    /** 首次设置：记下要帮到哪一步，直达镜投的无障碍详情页（不认就退到无障碍列表）。 */
    private void enableAssist(A11yAssist a, SettingsNav.Goal goal) {
        if (host.testing()) return;
        a.acknowledge();
        if (goal == SettingsNav.Goal.PAIR) {
            chooseCodeForPairing();
            repairSessionSeen = repairAgain;
        }
        a.armAfterEnable(goal);
        String component = com.jinyule.mirror.sender.a11y.A11ySwitch.component(activity);
        Intent details = new Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                .putExtra(Intent.EXTRA_COMPONENT_NAME, component);
        Intent list = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        for (Intent i : new Intent[]{details, list}) {
            try {
                activity.startActivity(new Intent(i).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return;
            } catch (android.content.ActivityNotFoundException | SecurityException e) {
                // 试下一个
            }
        }
        activity.showSnack(CopyA11y.A11Y_SNACK_NO_PAGE, "alert", 5000);
    }

    /** Android 13+ 侧载：「允许受限制的设置」在应用信息右上角菜单里。 */
    private void appInfo() {
        if (host.testing()) return;
        host.settings(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.fromParts("package", activity.getPackageName(), null)));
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
        String title = VdSetupFlow.stepTitle(flow, st);
        String time = complete ? null : VdSetupFlow.stepTime(flow, st);
        if (st == Step.PAIR) {
            VdSetupFlow.PairVariant v = variant(m, s);
            title = VdSetupFlow.pairTitle(v);
            if (time != null) time = VdSetupFlow.pairTime(v);
        }
        if (st == Step.DEV) title = host.names().text(title);
        words.addView(titleLine(title, time, active), PhoneUi.fillW());
        if (active && st == Step.PAIR && variant(m, s).qr()) {
            qrBody(words, c, m);
        } else if (active && st == Step.PAIR) {
            pairBody(words, c, m);
        } else {
            String body = host.names().text(VdSetupFlow.stepBody(flow, st));
            if (active && body != null) words.addView(stepBody(body), ui.topMargin(PhoneUi.fillW(), 3));
            String path = path(st);
            if (path != null) words.addView(host.breadcrumb(path), ui.topMargin(PhoneUi.fillW(), 6));
            if (active) {
                if (st == Step.DEV && host.buildNote() != null) words.addView(ui.text(host.buildNote(), PhoneType.VD_STEP_NOTE, ui.c.text3),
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
        if (VdSetupFlow.notifText(s.notif) != null) words.addView(notifCard(s.notif, false), ui.topMargin(PhoneUi.fillW(), 8));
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
        View toQr = codeQrLine(variant(m, s));
        if (toQr != null) words.addView(toQr, ui.topMargin(PhoneUi.fillW(), 4));
    }

    /**
     * 配对码版主按钮下面的那一行（V41 两个变体）：有能显示二维码的电视时是文字链接「电视在旁边？扫二维码更快」；
     * 没找到时是「没找到能显示二维码的电视 · 找电视」（用户 12-19 拍板 Q4-A）。其余（会话开着、有结果）没有。
     */
    private View codeQrLine(VdSetupFlow.PairVariant v) {
        if (v == VdSetupFlow.PairVariant.CODE_QR_BACK) {
            return ui.link(CopyVdSetup.VD_HP_TOQR, null, true, false, x -> {
                codeChosen = false;
                drawn = null;
                host.refreshBuiltin();
            });
        }
        if (v != VdSetupFlow.PairVariant.CODE_QR_NONE) return null;
        // 放不下一行时「找电视」整个换到下一行，不挤扁
        PhoneUi.Flow line = new PhoneUi.Flow(activity, 0, 0);
        TextView none = ui.text(CopyVdSetup.VD_HP_QR_NONE + " ·", PhoneType.VD_QR_NOTE, ui.c.text3);
        none.setMinHeight(ui.dp(48));
        none.setGravity(Gravity.CENTER_VERTICAL);
        line.addView(none, PhoneUi.wrap());
        TextView find = ui.link(qrFinding ? CopyVdSetup.VD_HP_QR_FINDING : CopyVdSetup.VD_HP_QR_FIND,
                qrFinding ? "refresh" : null, !qrFinding, qrFinding, x -> findQrTv());
        line.addView(find, PhoneUi.wrap());
        return line;
    }

    /** 「找电视」：立即发一轮发现，找到就换成二维码版，找不到原样不动、轻提示（§3.2 V41 qr_none）。 */
    private void findQrTv() {
        if (qrFinding) return;
        qrFinding = true;
        drawn = null;
        host.refreshBuiltin();
        host.findQrTv(found -> {
            qrFinding = false;
            drawn = null;
            if (!found) activity.showSnack(CopyVdSetup.VD_HP_QR_FIND_NONE, "info", 3000);
            host.refreshBuiltin();
        });
    }

    private String path(Step st) {
        switch (st) {
            case DEV: return host.names().buildPath();
            case WD: return host.names().wirelessPath();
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
        chooseCodeForPairing();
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

    private void chooseCodeForPairing() {
        codeChosen = true;
        pairingInteracted = true;
    }

    void permissionResult(boolean granted) {
        if (!startAfterPermission) return;
        startAfterPermission = false;
        VdBuiltinUi.QrTv qr = startQrAfterPermission;
        startQrAfterPermission = null;
        drawn = null;
        if (granted && qr != null) {
            beginQr(qr);
        } else if (granted) {
            repairSessionSeen = repairAgain;
            host.engine().startPairing();
            host.wirelessDebugging();
        }
        host.refreshBuiltin();
    }

    /** V46 提醒卡（§3.1.6 notice 的 warn 样式，没有标题）：正文 + 去处按钮。 */
    private View notifCard(Notif n, boolean qr) {
        LinearLayout card = ui.hbox();
        card.setGravity(Gravity.TOP);
        card.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        card.setBackground(ui.rect(ui.c.surface1, 14, ui.c.amberLine, 1));
        FrameLayout ic = new FrameLayout(activity);
        ic.setBackground(ui.rect(ui.c.amberSoft, 14));
        ic.addView(ui.icon("bell", 16, ui.c.amberText), new FrameLayout.LayoutParams(ui.dp(16), ui.dp(16), Gravity.CENTER));
        card.addView(ic, PhoneUi.lp(ui.dp(28), ui.dp(28)));
        LinearLayout words = ui.vbox();
        words.addView(ui.text(VdSetupFlow.notifText(n, qr), PhoneType.NOTICE_BODY, ui.c.text1));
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
                        com.jinyule.mirror.sender.adb.AdbPairingNotifier.channelId(activity));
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
        LinearLayout box = helpHead(open);
        if (!open) return box;
        LinearLayout items = ui.vbox();
        items.setPadding(ui.dp(32), 0, ui.dp(4), ui.dp(4));
        items.addView(helpItem(CopyVdSetup.VD_HP_HELP_NONOTIF), PhoneUi.fillW());
        items.addView(helpItem(CopyVdSetup.VD_HP_HELP_NOBTN), ui.topMargin(PhoneUi.fillW(), 10));
        items.addView(helpItem(CopyVdSetup.VD_HP_HELP_LOCKED), ui.topMargin(PhoneUi.fillW(), 10));
        items.addView(helpItem(CopyVdSetup.VD_HP_HELP_MANUAL), ui.topMargin(PhoneUi.fillW(), 10));
        items.addView(ui.link(CopyVdSetup.VD_HP_MANUAL_LINK, null, true, false, v -> host.openManual()), PhoneUi.wrap());
        if (variant(m, s) == VdSetupFlow.PairVariant.CODE_QR_NONE) {
            items.addView(helpItem(CopyVdSetup.VD_HP_HELP_QR_NONE), ui.topMargin(PhoneUi.fillW(), 6));
        }
        if (m.shizukuInstalled) {
            items.addView(helpItem(CopyVdSetup.VD_HP_HELP_SHIZUKU), ui.topMargin(PhoneUi.fillW(), 6));
            items.addView(ui.link(CopyVdHelper.VD_HZ_LINK, null, true, false, v -> links.shizuku()), PhoneUi.wrap());
        }
        box.addView(items, PhoneUi.fillW());
        return box;
    }

    /** 「遇到问题？」的标题行（可点展开 / 收起）。 */
    private LinearLayout helpHead(boolean open) {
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
        return box;
    }

    private TextView helpItem(String value) {
        return ui.text(host.marked(value, ui.c.text1), PhoneType.NOTICE_BODY, ui.c.text2);
    }

    // ---------------- 第 3 步 · 二维码版（DESIGN-qr-pairing §3.1–§3.7）----------------

    /** 二维码版第 3 步的整块内容（V62–V66）：通知提示卡、①②③、电视示意图、目标行、状态行、按钮、文字链接。 */
    private void qrBody(LinearLayout words, VdSetupFlow.Ctx c, Model m) {
        VdBuiltinUi.State s = c.s;
        if (VdSetupFlow.notifText(s.notif, true) != null) words.addView(notifCard(s.notif, true),
                ui.topMargin(PhoneUi.fillW(), 8));
        int gap = 3;
        for (String line : new String[] {CopyVdSetup.VD_HQ3_A, CopyVdSetup.VD_HQ3_B, CopyVdSetup.VD_HQ3_C}) {
            words.addView(numbered(line), ui.topMargin(PhoneUi.fillW(), gap));
            gap = 6;
        }
        words.addView(ui.text(CopyVdSetup.VD_HQ3_NOLOCK, PhoneType.VD_STEP_NOTE, ui.c.text3),
                ui.topMargin(PhoneUi.fillW(), 6));
        words.addView(tvSketch(), ui.topMargin(PhoneUi.fillW(), 10));
        VdBuiltinUi.QrTv tv = VdSetupFlow.pickQrTv(m.qrTvs, qrPickKey);
        if (s.pair == Pair.NONE && tv != null) {
            words.addView(qrTarget(tv, m.qrTvs.size() > 1), ui.topMargin(PhoneUi.fillW(), 10));
        } else if (s.pair == Pair.NONE && m.qrTvs.size() > 1) {
            words.addView(qrTargetRequired(), ui.topMargin(PhoneUi.fillW(), 10));
        }
        String tvName = s.qrTv != null ? s.qrTv : tv != null ? tv.name : null;
        View status = qrStatusRow(s, tvName);
        if (status != null) words.addView(status, ui.topMargin(PhoneUi.fillW(), 10));
        String warn = VdSetupFlow.qrWarn(s, m.phone);
        if (warn != null) words.addView(statusLine(warn, Mark.ERROR, s.qrForeign ? ui.c.red : ui.c.amberText),
                ui.topMargin(PhoneUi.fillW(), 8));
        String label = VdSetupFlow.qrButtonLabel(s.pair);
        VdSetupFlow.QrAct act = VdSetupFlow.qrButton(s.pair);
        if (label != null) {
            boolean enabled = c.sys.wifi || !VdSetupFlow.qrNeedsWifi(act);
            TextView b = primary(label, () -> { if (enabled) qrDo(act, s, tv); });
            if (!enabled) b.setAlpha(.4f);
            words.addView(b, ui.topMargin(PhoneUi.wrap(), 10));
        }
        String link = VdSetupFlow.qrLinkLabel(s.pair);
        if (link != null) {
            VdSetupFlow.QrAct la = VdSetupFlow.qrLink(s.pair);
            boolean enabled = c.sys.wifi || !VdSetupFlow.qrNeedsWifi(la) || la == VdSetupFlow.QrAct.CODE_PAGE;
            TextView l = ui.link(link, null, enabled, false, v -> qrDo(la, s, tv));
            // V62 的后备链接在主按钮正下方 10 dp、居中（§3.1）；其余跟着按钮左对齐
            LinearLayout.LayoutParams lp = s.pair == Pair.NONE ? ui.topMargin(PhoneUi.fillW(), 10)
                    : ui.topMargin(PhoneUi.wrap(), label != null ? 4 : 10);
            if (s.pair == Pair.NONE) l.setGravity(Gravity.CENTER);
            words.addView(l, lp);
        }
    }

    /** 目标行：「二维码会显示在「示例电视」上」+ 右侧「换一台」（不止一台时；§3.1、§3.7）。 */
    private View qrTarget(VdBuiltinUi.QrTv tv, boolean many) {
        LinearLayout line = ui.hbox();
        line.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = ui.text(Copy.f(CopyVdSetup.VD_HQ_TV, tv.name), PhoneType.VD_QR_TV, ui.c.text2);
        // 不截断：电视名是动态内容，断行规则保证整名不拆开；放不下整段换行
        line.addView(t, PhoneUi.weight1());
        if (many) {
            LinearLayout.LayoutParams lp = PhoneUi.wrap();
            lp.leftMargin = ui.dp(12);
            line.addView(ui.link(CopyVdSetup.VD_HQ_TV_CHANGE, null, true, false, v -> host.pickQrTv()), lp);
        }
        return line;
    }

    private View qrTargetRequired() {
        LinearLayout line = ui.hbox();
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.addView(ui.text(CopyVdSetup.VD_HQ_PICK_REQUIRED, PhoneType.VD_QR_TV, ui.c.text2), PhoneUi.weight1());
        LinearLayout.LayoutParams lp = PhoneUi.wrap();
        lp.leftMargin = ui.dp(12);
        line.addView(ui.link(CopyVdSetup.VD_HQ_TV_CHANGE, null, true, false, v -> host.pickQrTv()), lp);
        return line;
    }

    /** 状态行；等扫码时带 m:ss 倒计时，每秒只改字（§3.7）。 */
    private View qrStatusRow(VdBuiltinUi.State s, String tv) {
        long left = s.qrDeadline - host.clock();
        String text = VdSetupFlow.qrStatus(s.pair, tv, VdSetupFlow.countdown(left));
        if (text == null) return null;
        Mark mark = VdSetupFlow.qrMark(s.pair);
        LinearLayout line = statusLine(text, mark, mark == Mark.ERROR ? ui.c.red : ui.c.amberText);
        if (s.pair == Pair.QR_WAITING && !host.testing()) {
            TextView label = (TextView) line.getChildAt(line.getChildCount() - 1);
            Runnable[] tick = new Runnable[1];
            tick[0] = () -> {
                if (!label.isAttachedToWindow()) return;
                label.setText(VdSetupFlow.qrStatus(s.pair, tv, VdSetupFlow.countdown(s.qrDeadline - host.clock())));
                label.postDelayed(tick[0], 1000);
            };
            label.postDelayed(tick[0], 1000 - Math.floorMod(left, 1000L));
            // 倒计时每秒变：读屏不跟着每秒播报
            line.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_NONE);
        }
        return line;
    }

    /** 一行状态（§12.10.3）：14 dp 图标（转圈 / 铃铛 / info）+ 12.5 sp 600 文字。 */
    private LinearLayout statusLine(String text, Mark mark, int color) {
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

    private void qrDo(VdSetupFlow.QrAct act, VdBuiltinUi.State s, VdBuiltinUi.QrTv tv) {
        switch (act) {
            case START:
                // 「再显示一次」「再试一次」：出错后用上次那台（V68 换过就用换的那台）
                startQr(s.notif, s.pair == Pair.NONE || lastQrTv == null || qrPickKey != null && tv != null ? tv : lastQrTv);
                break;
            case REOPEN:
                if (!host.testing()) host.openQrPip(true);
                break;
            case TO_CODE:
                if (host.testing()) return;
                chooseCodeForPairing();
                host.engine().switchToCode();
                host.wirelessDebugging();
                break;
            case CODE_PAGE:
                codeChosen = true;
                drawn = null;
                host.refreshBuiltin();
                break;
            default:
                break;
        }
    }

    /**
     * 「在电视上显示二维码」（§3.1，同一次点击里按顺序）：通知权限检查同配对码版 → 开二维码会话（V63）→
     * 电视显示后由 {@link #qrShownCheck} 进画中画、打开无线调试。
     */
    private void startQr(Notif notif, VdBuiltinUi.QrTv tv) {
        if (host.testing() || tv == null) return;
        if (notif == Notif.PERM && Build.VERSION.SDK_INT >= 33) {
            startAfterPermission = true;
            startQrAfterPermission = tv;
            activity.requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_PAIR_NOTIF);
            return;
        }
        if (!VdSetupFlow.canStartPairing(notif)) {
            helpChoice = null;
            drawn = null;
            host.refreshBuiltin();
            return;
        }
        beginQr(tv);
    }

    private void beginQr(VdBuiltinUi.QrTv tv) {
        pairingInteracted = true;
        repairSessionSeen = repairAgain;
        qrAwaitShown = true;
        lastQrTv = tv;
        host.engine().startQrPairing(tv);
    }

    /** 等到电视显示了二维码（V63 → V64）：进画中画、0.5 秒后打开无线调试；别的结果（出错、取消）就不跳了。 */
    private void qrShownCheck(VdBuiltinUi.State s) {
        if (!qrAwaitShown || s.pair == Pair.TV_PENDING) return;
        qrAwaitShown = false;
        if (s.pair == Pair.QR_WAITING && !host.testing()) host.openQrPip(false);
    }

    /** 二维码版「遇到问题？」（§3.6）。 */
    private View qrHelp(VdBuiltinUi.State s, Model m) {
        boolean open = VdSetupFlow.qrHelpExpanded(s, helpChoice);
        LinearLayout box = helpHead(open);
        if (!open) return box;
        LinearLayout items = ui.vbox();
        items.setPadding(ui.dp(32), 0, ui.dp(4), ui.dp(4));
        items.addView(helpItem(CopyVdSetup.VD_HQ_HELP_NOENTRY), PhoneUi.fillW());
        items.addView(helpItem(CopyVdSetup.VD_HQ_HELP_NOTV), ui.topMargin(PhoneUi.fillW(), 10));
        View stuck = helpItem(CopyVdSetup.VD_HQ_HELP_STUCK);
        if (VdSetupFlow.qrStuck(s)) {
            // 点了 3 次通知还没配好：突出这一条（协调者 12-19 裁定 4）
            stuck.setBackground(ui.rect(ui.c.amberSoft, 10, ui.c.amberLine, 1));
            stuck.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
            ((TextView) stuck).setTextColor(ui.c.text1);
        }
        items.addView(stuck, ui.topMargin(PhoneUi.fillW(), 10));
        items.addView(helpItem(CopyVdSetup.VD_HQ_HELP_PIP), ui.topMargin(PhoneUi.fillW(), 10));
        items.addView(helpItem(CopyVdSetup.VD_HQ_HELP_CODE), ui.topMargin(PhoneUi.fillW(), 10));
        VdSetupFlow.QrAct toCode = s.pair == Pair.NONE ? VdSetupFlow.QrAct.CODE_PAGE : VdSetupFlow.QrAct.TO_CODE;
        items.addView(ui.link(CopyVdSetup.VD_HQ_TOCODE_LINK, null, true, false, v -> qrDo(toCode, s, null)),
                PhoneUi.wrap());
        if (m.shizukuInstalled) {
            items.addView(helpItem(CopyVdSetup.VD_HP_HELP_SHIZUKU), ui.topMargin(PhoneUi.fillW(), 6));
            items.addView(ui.link(CopyVdHelper.VD_HZ_LINK, null, true, false, v -> links.shizuku()), PhoneUi.wrap());
        }
        box.addView(items, PhoneUi.fillW());
        return box;
    }

    /**
     * 电视示意图（§3.7）：和配对码版通知示意图同宽，画面高 120 dp；下面一行说明，读屏整块只读这一句。
     * 不是真二维码，扫不出东西。
     */
    private View tvSketch() {
        LinearLayout box = ui.vbox();
        box.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        box.setBackground(ui.rect(ui.c.bg, 14, ui.c.line2, 1));
        box.addView(new TvSketchView(activity, ui), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                ui.dp(120)));
        box.addView(ui.text(CopyVdSetup.VD_HQ_SKETCH_CAP, PhoneType.VD_STEP_NOTE, ui.c.text2),
                ui.topMargin(PhoneUi.fillW(), 8));
        box.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        for (int i = 0; i < box.getChildCount(); i++) {
            box.getChildAt(i).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
        box.setScreenReaderFocusable(true);
        box.setContentDescription(CopyVdSetup.VD_HQ_SKETCH_CAP);
        return box;
    }

    /** 画一台电视：16 : 9 外框、底座、屏幕左侧两条短横（示意文字）、右侧白色方块里三个定位角，方块下面「电视」。 */
    @android.annotation.SuppressLint("ViewConstructor") // 只在代码里建，不从 XML 填充
    static final class TvSketchView extends View {
        private final PhoneUi ui;
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.text.TextPaint label = new android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF r = new android.graphics.RectF();

        TvSketchView(android.content.Context ctx, PhoneUi ui) {
            super(ctx);
            this.ui = ui;
            label.setColor(ui.c.text3);
            label.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 10,
                    ctx.getResources().getDisplayMetrics()));
            label.setTextAlign(android.graphics.Paint.Align.CENTER);
        }

        @Override protected void onDraw(android.graphics.Canvas c) {
            float d = ui.dp(1);
            float w = getWidth();
            float h = getHeight();
            float baseH = 3 * d;
            float gap = 4 * d;
            float screenH = h - baseH - gap;
            float screenW = Math.min(w - 32 * d, screenH * 16f / 9f);
            float left = (w - screenW) / 2f;
            // 外框
            r.set(left, 0, left + screenW, screenH);
            paint.setStyle(android.graphics.Paint.Style.FILL);
            paint.setColor(ui.c.surface2);
            c.drawRoundRect(r, 10 * d, 10 * d, paint);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f * d);
            paint.setColor(ui.c.line);
            r.inset(.75f * d, .75f * d);
            c.drawRoundRect(r, 10 * d, 10 * d, paint);
            // 底座
            paint.setStyle(android.graphics.Paint.Style.FILL);
            paint.setColor(ui.c.line);
            r.set(w / 2f - 20 * d, screenH + gap, w / 2f + 20 * d, h);
            c.drawRoundRect(r, 1.5f * d, 1.5f * d, paint);
            // 左侧两条短横（text3 40%）
            paint.setColor(ui.c.text3);
            paint.setAlpha(102);
            float lx = left + 16 * d;
            float cy = screenH / 2f;
            r.set(lx, cy - 10 * d, lx + Math.min(72 * d, screenW * .35f), cy - 5 * d);
            c.drawRoundRect(r, 2.5f * d, 2.5f * d, paint);
            r.set(lx, cy + 2 * d, lx + Math.min(48 * d, screenW * .24f), cy + 7 * d);
            c.drawRoundRect(r, 2.5f * d, 2.5f * d, paint);
            paint.setAlpha(255);
            // 右侧白色方块 + 三个定位角
            float sq = 44 * d;
            float labelH = label.getTextSize() + 4 * d;
            float sx = left + screenW - 16 * d - sq;
            float sy = (screenH - sq - labelH) / 2f;
            paint.setColor(0xFFFFFFFF);
            r.set(sx, sy, sx + sq, sy + sq);
            c.drawRoundRect(r, 4 * d, 4 * d, paint);
            float f = 12 * d;
            float pad = 5 * d;
            finder(c, sx + pad, sy + pad, f, d);
            finder(c, sx + sq - pad - f, sy + pad, f, d);
            finder(c, sx + pad, sy + sq - pad - f, f, d);
            c.drawText(CopyVdSetup.VD_HQ_SKETCH_TV, sx + sq / 2f, sy + sq + labelH - label.descent(), label);
        }

        private void finder(android.graphics.Canvas c, float x, float y, float size, float d) {
            paint.setColor(0xFF1A1A1A);
            c.drawRect(x, y, x + size, y + size, paint);
            paint.setColor(0xFFFFFFFF);
            c.drawRect(x + 2 * d, y + 2 * d, x + size - 2 * d, y + size - 2 * d, paint);
            paint.setColor(0xFF1A1A1A);
            c.drawRect(x + 4 * d, y + 4 * d, x + size - 4 * d, y + size - 4 * d, paint);
        }
    }

    /** V68 选电视面板的内容（§3.4）：每台一行（名字 +「在线」点），当前的打勾；点一台 = 选中并关面板。 */
    View qrPickPanel(List<VdBuiltinUi.QrTv> tvs, Runnable onDone) {
        LinearLayout view = ui.vbox();
        LinearLayout group = ui.group();
        VdBuiltinUi.QrTv cur = VdSetupFlow.pickQrTv(tvs, qrPickKey);
        for (VdBuiltinUi.QrTv tv : tvs) {
            boolean checked = cur != null && cur.key().equals(tv.key());
            CharSequence sub = PhoneUi.numSpan(null, tv.host, " · " + CopyVdSetup.VD_HQ_PICK_ONLINE, ui.c.amberText,
                    PhoneType.ROW_SUB, PhoneType.ROW_ADDR);
            LinearLayout row = ui.row(ui.iconBox("tv", checked, false), Copy.verbatim(tv.name), sub, ui.radio(checked),
                    false, v -> {
                        qrPickKey = tv.key();
                        drawn = null;
                        onDone.run();
                        host.refreshBuiltin();
                    });
            row.setSelected(checked);
            group.addView(row);
        }
        view.addView(group, PhoneUi.fillW());
        TextView note = ui.text(CopyVdSetup.VD_HQ_PICK_NOTE, PhoneType.SECTION_NOTE, ui.c.text3);
        note.setPadding(ui.dp(4), 0, ui.dp(4), 0);
        view.addView(note, ui.topMargin(PhoneUi.fillW(), 10));
        return view;
    }

    // ---------------- 设置好了（V10 改）----------------

    private void renderDone(VdBuiltinUi.State s) {
        LinearLayout content = host.page(flow == Flow.REPAIR ? CopyVdSetup.VD_HR_REPAIR_TITLE : Copy.VD_SETUP_TITLE);
        content.addView(host.okCard(VdSetupFlow.doneTitle(flow), CopyVdSetup.VD_HS_OK_BODY), ui.topMargin(PhoneUi.fillW(), 8));
        TextView auto = ui.text(VdSetupFlow.doneAuto(s), PhoneType.NOTICE_BODY, ui.c.text2);
        auto.setPadding(ui.dp(4), 0, ui.dp(4), 0);
        content.addView(auto, ui.topMargin(PhoneUi.fillW(), 12));
        if (expireCardShown == null) expireCardShown = VdSetupFlow.showExpireCard(s);
        if (expireCardShown) content.addView(expireCard(expireOn || s.expireOff, s), ui.topMargin(PhoneUi.fillW(), 12));
        content.addView(ui.link(CopyVdHelper.VD_HM_ENTRY, "gear", true, false, v -> links.manage()),
                ui.topMargin(PhoneUi.wrap(), 8));
        content.addView(ui.tip("shield", CopyVdSetup.VD_HS_SCOPE), ui.topMargin(PhoneUi.fillW(), 12));
        host.dockButton(VdSetupFlow.doneCta(host.hasNext(), host.selected()), host::builtinDone);
    }

    /** 开关卡「不让配对过期」（§3.1.11 开关行 + 副文）：默认关，拨开 = 打开 V54；重新配对过来的描边强调。 */
    /** @param on 开关显示的值：这一页里打开过，或者实际已经不过期（比如在镜投助手设置里打开的） */
    private View expireCard(boolean on, VdBuiltinUi.State s) {
        LinearLayout card = ui.hbox();
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        card.setBackground(ui.rect(ui.c.surface1, 14, flow == Flow.REPAIR ? ui.c.amberLine : ui.c.line, 1));
        LinearLayout words = ui.vbox();
        words.addView(ui.text(CopyVdSetup.VD_HC_CARD_TITLE, PhoneType.ROW_TITLE_SMALL, ui.c.text1));
        words.addView(ui.text(VdSetupFlow.expireBody(flow, repairVoluntary, s, expireOn), PhoneType.ROW_SUB, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 3));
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

    /**
     * 面板内容：6 位输入框；找不到弹框后多一个端口框；下面是自带数字键盘（产品决定 12-21：分屏时系统输入法会把另一半屏的
     * 配对码弹框压扁或盖住，所以输入框不弹系统输入法，长按粘贴和实体键盘照常）。满 6 位不自动提交。
     * 窗口矮（分屏半屏、小窗）时换紧凑排法，见 {@link ManualBox}。提交后由调用方关面板，第 3 步进入 V44。
     */
    View manualPanel(boolean askPort, Runnable onDone, Runnable onCancel) {
        ManualBox view = new ManualBox();
        view.desc = ui.text(CopyVdSetup.VD_HP_MANUAL_DESC, PhoneType.SHEET_DESC, ui.c.text2);
        // 面板外壳给 body 留了 10 dp 上边距；说明原来离标题 4 dp、离输入框 14 dp（Overlays.sheet 带说明时的排法）
        LinearLayout.LayoutParams descLp = ui.topMargin(PhoneUi.fillW(), -6);
        descLp.bottomMargin = ui.dp(14);
        view.addView(view.desc, descLp);
        view.fields = new LinearLayout(activity);
        view.addView(view.fields, PhoneUi.fillW());
        view.codeCol = ui.vbox();
        view.fields.addView(view.codeCol);
        EditText code = field(CopyVdSetup.VD_HP_MANUAL_CODE, 6);
        view.code = code;
        view.codeCol.addView(code, PhoneUi.fillW());
        TextView codeErr = ui.text(CopyVdSetup.VD_HP_MANUAL_BAD, PhoneType.HELP, ui.c.red);
        codeErr.setVisibility(View.GONE);
        codeErr.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        view.codeCol.addView(codeErr, ui.topMargin(PhoneUi.fillW(), 6));
        EditText port = null;
        TextView portErr = null;
        if (askPort) {
            view.portCol = ui.vbox();
            view.fields.addView(view.portCol);
            view.portLabel = ui.text(CopyVdSetup.VD_HP_MANUAL_PORT, PhoneType.HELP, ui.c.text1);
            view.portCol.addView(view.portLabel, ui.topMargin(PhoneUi.fillW(), 14));
            // 标签在上面，框里不再放提示字（放不下）；读屏读标签
            port = field(null, 5);
            port.setContentDescription(CopyVdSetup.VD_HP_MANUAL_PORT);
            view.port = port;
            view.portCol.addView(port, ui.topMargin(PhoneUi.fillW(), 6));
            view.portHint = ui.text(CopyVdSetup.VD_HP_MANUAL_PORT_HINT, PhoneType.HELP, ui.c.text2);
            view.portCol.addView(view.portHint, ui.topMargin(PhoneUi.fillW(), 6));
            portErr = ui.text(CopyVdSetup.VD_HP_MANUAL_BADPORT, PhoneType.HELP, ui.c.red);
            portErr.setVisibility(View.GONE);
            view.portCol.addView(portErr, ui.topMargin(PhoneUi.fillW(), 4));
            // 紧凑排法：两个框并排，标签收成框下面一行
            view.sideLabel = ui.text(CopyVdSetup.VD_HP_MANUAL_PORT_SIDE, PhoneType.HELP, ui.c.text1);
            view.addView(view.sideLabel, ui.topMargin(PhoneUi.fillW(), 6));
        }
        // 键盘输进最后一个拿到焦点的框（默认 6 位码那个）
        EditText[] typing = {code};
        EditText portField = port;
        for (EditText f : port == null ? new EditText[] {code} : new EditText[] {code, port}) {
            View.OnFocusChangeListener border = f.getOnFocusChangeListener();
            f.setOnFocusChangeListener((v, focused) -> {
                border.onFocusChange(v, focused);
                if (!focused) return;
                typing[0] = f;
                // 放不下整块时，滚到「输入框 … 配对按钮」都看得见（输入框优先）
                v.post(view::reveal);
            });
        }
        view.pad = PhoneNumPad.build(ui, () -> typing[0]);
        view.addView(view.pad, ui.topMargin(PhoneUi.fillW(), 14));
        // 面板一出来就把光标放进 6 位码框（不弹系统输入法），用户直接点键盘就行
        code.post(code::requestFocus);
        TextView submit = ui.btn2(CopyVdSetup.VD_HP_MANUAL_SUBMIT, true, null);
        TextView portError = portErr;
        Runnable refreshButton = () -> submit.setAlpha(code.length() == 6 ? 1f : .4f);
        refreshButton.run();
        code.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (s.length() > 0) chooseCodeForPairing();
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
        // 实体键盘的回车 / 输入法的「完成」= 点「配对」
        TextView.OnEditorActionListener done = (v, action, event) -> {
            if (action == EditorInfo.IME_ACTION_DONE || (event != null
                    && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
                submit.performClick();
                return true;
            }
            return false;
        };
        code.setOnEditorActionListener(done);
        if (port != null) port.setOnEditorActionListener(done);
        view.submit = submit;
        view.cancel = ui.btn2(Copy.P_MANUAL_CANCEL, false, v -> onCancel.run());
        view.actions = ui.vbox();
        view.actions.addView(submit);
        view.actions.addView(view.cancel);
        view.addView(view.actions, PhoneUi.fillW());
        return view;
    }

    /**
     * V47 面板 body。窗口矮时（{@link Overlays#shortWindow}，分屏半屏约 380 dp）换紧凑排法，让输入框、数字键盘和「配对」
     * 一屏放下：收起说明（已经在分屏里了，说明讲的就是怎么分屏）；有端口框时两个框并排（6 位码 3 : 端口 2），标签和
     * 端口说明收成框下面一行 {@code VD_HP_MANUAL_PORT_SIDE}；键高 48 → 44 dp；「取消」「配对」并排一行（配对在右）。
     * 每次量尺寸时按当前配置判断，进出分屏不用重建面板；只改布局参数和显隐，不挪 View（挪了会丢焦点）。
     */
    private final class ManualBox extends LinearLayout {
        TextView desc;
        LinearLayout fields;
        LinearLayout codeCol;
        EditText code;
        LinearLayout portCol;
        TextView portLabel;
        EditText port;
        TextView portHint;
        TextView sideLabel;
        LinearLayout pad;
        LinearLayout actions;
        TextView submit;
        TextView cancel;
        private Boolean compact;

        ManualBox() {
            super(activity);
            setOrientation(VERTICAL);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            boolean now = Overlays.shortWindow(getResources().getConfiguration().screenHeightDp);
            if (compact == null || compact != now) apply(now);
            super.onMeasure(widthSpec, heightSpec);
        }

        private void apply(boolean small) {
            compact = small;
            desc.setVisibility(small ? GONE : VISIBLE);
            boolean side = small && port != null;
            fields.setOrientation(side ? HORIZONTAL : VERTICAL);
            codeCol.setLayoutParams(side ? new LinearLayout.LayoutParams(0, -2, 3) : PhoneUi.fillW());
            if (port != null) {
                LinearLayout.LayoutParams pc = side ? new LinearLayout.LayoutParams(0, -2, 2) : PhoneUi.fillW();
                if (side) pc.leftMargin = ui.dp(8);
                portCol.setLayoutParams(pc);
                portLabel.setVisibility(side ? GONE : VISIBLE);
                portHint.setVisibility(side ? GONE : VISIBLE);
                LinearLayout.LayoutParams pf = (LinearLayout.LayoutParams) port.getLayoutParams();
                pf.topMargin = side ? 0 : ui.dp(6);
                port.setLayoutParams(pf);
                sideLabel.setVisibility(side ? VISIBLE : GONE);
            }
            PhoneNumPad.keyHeight(pad, ui.dp(small ? 44 : PhoneNumPad.KEY_DP));
            actions.setOrientation(small ? HORIZONTAL : VERTICAL);
            LinearLayout.LayoutParams s = small ? new LinearLayout.LayoutParams(0, -2, 1) : PhoneUi.fillW();
            LinearLayout.LayoutParams c = small ? new LinearLayout.LayoutParams(0, -2, 1) : PhoneUi.fillW();
            s.topMargin = c.topMargin = ui.dp(10);
            if (small) s.leftMargin = ui.dp(10);
            // 竖排「配对」在上；并排时「配对」在右（同确认框）
            actions.removeAllViews();
            if (small) {
                actions.addView(cancel, c);
                actions.addView(submit, s);
            } else {
                actions.addView(submit, s);
                actions.addView(cancel, c);
            }
        }

        private final View.OnLayoutChangeListener viewport = (v, l, t, r, b, ol, ot, or, ob) -> {
            if (b - t != ob - ot) post(this::reveal);
        };
        private View scroller;

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            // 滚动区变高变矮（进出分屏、面板刚弹出）时重新对一下位置
            for (android.view.ViewParent p = getParent(); p instanceof View; p = p.getParent()) {
                if (p instanceof android.widget.ScrollView) {
                    scroller = (View) p;
                    scroller.addOnLayoutChangeListener(viewport);
                    break;
                }
            }
        }

        @Override protected void onDetachedFromWindow() {
            if (scroller != null) scroller.removeOnLayoutChangeListener(viewport);
            scroller = null;
            super.onDetachedFromWindow();
        }

        /** 让「输入框 … 配对按钮」这一段在滚动区里看得见；放不下时先保证输入框。 */
        void reveal() {
            if (fields.getHeight() == 0 || actions.getHeight() == 0) return;
            View focused = findFocus();
            if (focused != code && (port == null || focused != port)) return;
            View from = focused == port && port != null && fields.getOrientation() == VERTICAL ? port : code;
            int top = fieldsTop(from);
            int bottom = actions.getTop() + submit.getBottom();
            android.graphics.Rect r = new android.graphics.Rect(0, top, getWidth(), bottom);
            requestRectangleOnScreen(r, false);
        }

        private int fieldsTop(View f) {
            int y = 0;
            for (View v = f; v != this && v != null; v = (View) v.getParent()) y += v.getTop();
            return y;
        }
    }

    private android.graphics.drawable.Drawable fieldBg(boolean focused) {
        return focused ? ui.rect(ui.c.amberSoft, 14, ui.c.amber, 2.5f) : ui.rect(ui.c.bg, 14, ui.c.text3, 1.5f);
    }

    private EditText field(String hint, int max) {
        EditText f = new EditText(activity);
        f.setInputType(InputType.TYPE_CLASS_NUMBER);
        f.setFilters(new InputFilter[] {new InputFilter.LengthFilter(max)});
        f.setSingleLine(true);
        f.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        // 用面板自带的数字键盘，不弹系统输入法（见 manualPanel）
        f.setShowSoftInputOnFocus(false);
        PhoneType.apply(f, PhoneType.FIELD);
        f.setTextColor(ui.c.text1);
        f.setHintTextColor(ui.c.text3);
        f.setHint(hint);
        f.setContentDescription(hint);
        f.setTypeface(PhoneType.NUM, Typeface.NORMAL);
        f.setMinHeight(ui.dp(56));
        f.setPadding(ui.dp(14), ui.dp(6), ui.dp(14), ui.dp(6));
        f.setHighlightColor(ui.c.amberSoft);
        // 正在填的框：琥珀色粗边 + 浅琥珀底（端口框也在时两个框共用一个键盘，要一眼看出在填哪个）
        f.setBackground(fieldBg(false));
        f.setOnFocusChangeListener((v, focused) -> f.setBackground(fieldBg(focused)));
        return f;
    }
}
