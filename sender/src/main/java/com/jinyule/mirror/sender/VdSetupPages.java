package com.jinyule.mirror.sender;

import android.Manifest;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.style.ForegroundColorSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.jinyule.mirror.sender.VdBuiltinUi.Notif;
import com.jinyule.mirror.sender.VdBuiltinUi.Pair;
import com.jinyule.mirror.sender.VdPages.Stage;
import com.jinyule.mirror.sender.VdSetupFlow.Flow;
import com.jinyule.mirror.sender.VdSetupFlow.Mark;
import com.jinyule.mirror.sender.VdSetupFlow.Step;
import com.jinyule.mirror.sender.a11y.A11yAssist;
import com.jinyule.mirror.sender.a11y.SettingsNav;
import com.jinyule.mirror.sender.vd.VdRoute;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.NoExpiry;

import java.util.Arrays;
import java.util.List;

/**
 * Android 12+ 内置路径的整页（IMPL-SPEC §12.10.4 首次设置 V39–V49 / V10，§12.10.7 恢复页 V50–V53、V49 一步页）
 * 和手动填码面板（V47）。页面外壳（顶栏、滚动、底部操作坞）用 {@link VdPages} 的，状态由 {@link VdPages} 每次读一份交进来。
 */
final class VdSetupPages {
    /** 配对码频道（ENG-B 的 n_pair_channel；P5b 时打开它的设置页）。 */
    static final int REQ_PAIR_NOTIF = 44;

    /**
     * 一次渲染的输入。qrTvs 只含 30 秒内应答带 pairQr 的电视，依次优先在投、选中和最近连接的目标。
     * 无目标时显示配对码；phone 与投屏报告的本机名同源（V64 foreign）。
     */
    record Model(VdBuiltinUi.State s, VdBuiltinUi.Sys sys, VdRoute.Route route, boolean shizukuWasReady,
                 boolean shizukuInstalled, List<VdBuiltinUi.QrTv> qrTvs, String phone) {
        Model {
            if (qrTvs == null) qrTvs = java.util.Collections.emptyList();
            if (phone == null) phone = "";
        }
    }

    private final VdPages host;
    private final MainActivity activity;
    private final PhoneUi ui;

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
    /** V10 首次进成功页才判断是否隐藏。打开后留卡展示新值；null 表示尚未进入。 */
    Boolean expireCardShown;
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
        wdAck = startAfterPermission = false;
        helpChoice = expireCardShown = null;
        repairAgain = repairVoluntary = repairSessionSeen = false;
        codeChosen = pairingInteracted = false;
        qrPickKey = null;
        qrFinding = qrAwaitShown = false;
        startQrAfterPermission = lastQrTv = null;
        drawn = null;
    }

    void forget() {
        flow = null;
        drawn = null;
    }

    void invalidate() { drawn = null; }

    private void refresh() {
        invalidate();
        host.refreshBuiltin();
    }

    VdSetupFlow.Ctx ctx(Model m) {
        VdBuiltinUi.State s = m.s;
        if (repairAgain) {
            if (s.pair.live() || s.pair.error()) repairSessionSeen = true;
            else if (repairSessionSeen && !s.helper.failed()) repairAgain = false;
        }
        // 再配一次只覆盖第 3、4 步的完成判定，保留已发布的原始快照。
        return new VdSetupFlow.Ctx(s, m.sys, wdAck, repairAgain);
    }

    /** 当前流程全部做完、并且这一页不停在「设置好了」：调用方关页、轻提示、接着开始。 */
    boolean finished(Model m) {
        return flow != null && !flow.endsWithDone() && currentStep(m) == null;
    }

    /** 当前在做的那一步；全做完返回 null。 */
    Step currentStep(Model m) {
        VdSetupFlow.Ctx c = ctx(m);
        List<Step> steps = VdSetupFlow.steps(flow, c.sys().dev());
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
        qrShownCheck(c.s());
        List<Step> steps = VdSetupFlow.steps(flow, c.sys().dev());
        int current = VdSetupFlow.current(flow, c);
        Step at = current < steps.size() ? steps.get(current) : null;
        SettingsNav.Goal assistGoal = at == null || host.testing() ? null : VdSetupFlow.assistGoal(flow, at, c);
        A11yAssist assist = assistGoal == null ? null : A11yAssist.get(activity);
        Object state = Arrays.asList(flow, current, c, helpChoice, host.hasNext(),
                m.shizukuWasReady, m.shizukuInstalled, host.selected() == null, m.qrTvs, m.phone, codeChosen,
                qrPickKey, qrFinding, assistGoal, assist == null ? null : assist.phase(),
                assist == null ? null : assist.mode(), host.names());
        if (state.equals(drawn)) return;
        drawn = state;
        if (current >= steps.size() && flow.endsWithDone()) {
            renderDone(c.s());
            return;
        }
        // 同一流程、同一步按新状态重画（展开「遇到问题？」、引擎状态变化）时保留滚动位置
        LinearLayout content = host.page(VdSetupFlow.title(flow), Arrays.asList("setup", flow, current));
        String lead = VdSetupFlow.lead(flow, c.s(), m.shizukuWasReady, repairVoluntary);
        if (lead != null) content.addView(host.lead(lead), PhoneUi.fillW());
        if (assist != null) content.addView(assistCard(assist, assistGoal), ui.fillW(lead == null ? 8 : 14));
        LinearLayout group = host.steps();
        for (int i = 0; i < steps.size(); i++) {
            Step st = steps.get(i);
            if (VdSetupFlow.hiddenUntilReached(flow, st) && current < i) continue;
            step(group, i + 1, Stage.at(i, current), st, c, m);
        }
        content.addView(group, ui.fillW(lead == null ? 8 : 16));
        if (at == Step.PAIR) content.addView(help(c.s(), m), ui.fillW(8));
        if (flow == Flow.WIFI) {
            content.addView(ui.tip("wifi", CopyVdSetup.VD_HR_WIFI_HOTSPOT), ui.fillW(12));
            link(content, CopyVdSetup.VD_HR_WIFI_TOSCREEN, 0, host::toScreen);
        }
        if (flow == Flow.SETUP) {
            content.addView(whyTip(), ui.fillW(12));
            content.addView(ui.tip("shield", CopyVdSetup.VD_HS_SCOPE), ui.fillW(10));
        }
        if (flow == Flow.REPAIR || flow == Flow.FAILED) manageLink(content, 12);
    }

    /** 卡底 surface1 上用 text1，深色模式下 ink 与卡底几乎同色（O41）。 */
    static TextView assistTitle(PhoneUi ui) {
        return ui.text(CopyA11y.A11Y_TITLE, PhoneType.ROW_ADDR, ui.c.text1);
    }

    /** 无障碍能用时直接执行，否则引导用户开启后由服务接续。手动步骤始终保留。 */
    private View assistCard(A11yAssist a, SettingsNav.Goal goal) {
        LinearLayout words = ui.vbox();
        words.addView(assistTitle(ui), PhoneUi.fillW());
        A11yAssist.Phase phase = a.phase();
        if (phase.active()) {
            String body = switch (phase) {
                case CONFIRM -> CopyA11y.A11Y_CONFIRM;
                case USER_SWITCH -> CopyA11y.A11Y_USER_SWITCH;
                case READING, PAIRING -> CopyA11y.A11Y_READING;
                default -> CopyA11y.A11Y_RUNNING;
            };
            words.addView(assistText(body), ui.fillW(4));
            link(words, CopyA11y.A11Y_STOP, 6, a::stop);
        } else {
            boolean manual = a.mode() == A11yAssist.Mode.MANUAL;
            boolean failed = phase == A11yAssist.Phase.FAILED;
            if (failed) words.addView(assistText(CopyA11y.A11Y_FAILED), ui.fillW(4));
            if (manual) {
                words.addView(assistText(CopyA11y.A11Y_BODY_NEED), ui.fillW(4));
                words.addView(ui.text(CopyA11y.A11Y_ENABLE_HINT, PhoneType.VD_STEP_NOTE, ui.c.text3), ui.fillW(4));
            } else if (!failed) words.addView(assistText(CopyA11y.A11Y_BODY_ON), ui.fillW(4));
            String label = manual ? CopyA11y.A11Y_BTN_ENABLE : failed ? CopyA11y.A11Y_RETRY : CopyA11y.A11Y_BTN_GO;
            host.button(words, label, true, () -> startAssist(a, goal, manual));
            if (manual && Build.VERSION.SDK_INT >= 33) {
                words.addView(ui.text(CopyA11y.A11Y_RESTRICTED, PhoneType.VD_STEP_NOTE, ui.c.text3), ui.fillW(8));
                link(words, CopyA11y.A11Y_RESTRICTED_BTN, 0, this::appInfo);
            }
        }
        return host.noticeCard("bolt", words);
    }

    private TextView assistText(String body) {
        return ui.text(host.marked(body, ui.c.text1), PhoneType.NOTICE_BODY, ui.c.text1);
    }

    private void startAssist(A11yAssist a, SettingsNav.Goal goal, boolean enable) {
        if (host.testing()) return;
        a.acknowledge();
        if (goal == SettingsNav.Goal.PAIR) {
            chooseCodeForPairing();
            repairSessionSeen = repairAgain;
        }
        if (!enable) {
            a.start(goal);
            return;
        }
        // 首次设置：记下目标，直达无障碍详情页，不认就退回列表。
        a.armAfterEnable(goal);
        String component = com.jinyule.mirror.sender.a11y.A11ySwitch.component(activity);
        Intent details = new Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                .putExtra(Intent.EXTRA_COMPONENT_NAME, component);
        Intent list = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        if (host.launch(details, 0) || host.launch(list, 0)) return;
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
        box.addView(ui.link(CopyVdHelper.VD_HX_LINK, null, true, false, v -> activity.vdHelper().openPrivacy()), lp);
        return box;
    }

    // ---------------- 一步 ----------------

    private void step(LinearLayout group, int index, Stage stage, Step st, VdSetupFlow.Ctx c, Model m) {
        boolean active = stage == Stage.ACTIVE;
        boolean error = active && switch (st) {
            case WD -> !c.sys().wifi();
            case PAIR -> c.s().pair.error();
            case PREPARE -> c.s().helper.failed();
            default -> false;
        };
        LinearLayout words = host.stepWords(group, index, stage, error, null);
        boolean pair = st == Step.PAIR;
        VdSetupFlow.PairVariant variant = pair ? variant(m, c.s()) : null;
        String title = pair ? VdSetupFlow.pairTitle(variant) : VdSetupFlow.stepTitle(flow, st);
        String time = stage == Stage.DONE ? null : VdSetupFlow.stepTime(flow, st);
        if (pair && time != null) time = VdSetupFlow.pairTime(variant);
        words.addView(titleLine(st == Step.DEV ? host.names().text(title) : title, time, active), PhoneUi.fillW());
        if (active && pair) {
            pairBody(words, c, m, variant);
            return;
        }
        String path = switch (st) {
            case DEV -> host.names().buildPath();
            case WD -> host.names().wirelessPath();
            default -> null;
        };
        host.instructions(words, active ? host.names().text(VdSetupFlow.stepBody(flow, st)) : null, path,
                active && st == Step.DEV ? host.buildNote() : null, false);
        if (active) actions(words, st, c);
    }

    private static final String[] CODE_STEPS = {CopyVdSetup.VD_HS3_A, CopyVdSetup.VD_HS3_B, CopyVdSetup.VD_HS3_C};
    private static final String[] QR_STEPS = {CopyVdSetup.VD_HQ3_A, CopyVdSetup.VD_HQ3_B, CopyVdSetup.VD_HQ3_C};

    /** 第 3 步两种方式都有通知提示、三行操作、锁屏提醒和示意图；后面的状态、按钮各自处理。 */
    private void pairBody(LinearLayout words, VdSetupFlow.Ctx c, Model m, VdSetupFlow.PairVariant variant) {
        VdBuiltinUi.State s = c.s();
        boolean qr = variant.qr();
        String notice = VdSetupFlow.notifText(s.notif, qr);
        if (notice != null) words.addView(notifCard(s.notif, notice), ui.fillW(8));
        String[] lines = qr ? QR_STEPS : CODE_STEPS;
        for (int i = 0; i < lines.length; i++) words.addView(numbered(lines[i]), ui.fillW(i == 0 ? 3 : 6));
        String note = qr ? CopyVdSetup.VD_HQ3_NOLOCK : CopyVdSetup.VD_HS3_NOLOCK;
        words.addView(ui.text(note, PhoneType.VD_STEP_NOTE, ui.c.text3), ui.fillW(6));
        words.addView(qr ? tvSketch() : sketch(), ui.fillW(10));
        if (qr) {
            qrControls(words, c, m);
            return;
        }
        actions(words, Step.PAIR, c);
        View toQr = codeQrLine(variant);
        if (toQr != null) words.addView(toQr, ui.fillW(4));
    }

    /** V41 空闲时才显示二维码链接：有电视可切换，无电视可查找。会话中和有结果时都隐藏。 */
    private View codeQrLine(VdSetupFlow.PairVariant v) {
        if (v == VdSetupFlow.PairVariant.CODE_QR_BACK) {
            return ui.link(CopyVdSetup.VD_HP_TOQR, null, true, false, x -> {
                codeChosen = false;
                refresh();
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
        refresh();
        host.findQrTv(found -> {
            qrFinding = false;
            drawn = null;
            if (!found) activity.showSnack(CopyVdSetup.VD_HP_QR_FIND_NONE, "info", 3000);
            host.refreshBuiltin();
        });
    }

    /** 标题行：标题（可换行）+ 右侧耗时（12 sp text3，单行，放不下时标题让位）。 */
    private View titleLine(String title, String time, boolean active) {
        LinearLayout line = ui.topRow();
        TextView t = host.stepTitle(title, active);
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
        SpannableString text = SpannableString.valueOf(host.marked(value, ui.c.text1));
        if (text.length() > 0) {
            text.setSpan(new TypefaceSpan(PhoneType.SEMIBOLD), 0, 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new ForegroundColorSpan(ui.c.text1), 0, 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return ui.text(text, PhoneType.VD_STEP_LINE, ui.c.text2);
    }

    private void link(LinearLayout out, String label, int top, Runnable action) {
        out.addView(ui.link(label, null, true, false, v -> action.run()), ui.wrap(top));
    }

    private void status(LinearLayout out, String text, Mark mark) {
        if (text != null) out.addView(statusLine(text, mark, mark == Mark.ERROR ? ui.c.red : ui.c.amberText), ui.fillW(10));
    }

    /** 状态先于按钮；环境失败时先给 Wi‑Fi / 无线调试入口，单纯重试无效（M5）。 */
    private void actions(LinearLayout out, Step st, VdSetupFlow.Ctx c) {
        VdBuiltinUi.State s = c.s();
        switch (st) {
            case DEV -> host.button(out, Copy.VD_STEP2_BTN, true, host::deviceInfo);
            case WIFI -> host.button(out, CopyVdSetup.VD_HR_WIFI_BTN, true, this::wifiSettings);
            case WD -> {
                if (!c.sys().wifi()) {
                    status(out, CopyVdSetup.VD_HS2_NOWIFI, Mark.ERROR);
                    host.button(out, CopyVdSetup.VD_HS2_WIFI_BTN, true, this::wifiSettings);
                } else {
                    host.button(out, Copy.VD_REACT1_BTN, true, host::wirelessDebugging);
                    if (c.sys().wd() == VdRoute.Wd.UNKNOWN) link(out, CopyVdSetup.VD_HS2_NEXT, 0, this::wirelessAcknowledged);
                }
            }
            case PAIR -> {
                status(out, VdSetupFlow.pairStatus(s.pair), VdSetupFlow.pairMark(s.pair));
                host.button(out, VdSetupFlow.pairButton(s.pair), true, () -> startPairing(s.notif, null));
                if (VdSetupFlow.pairReopen(s.pair)) link(out, CopyVdSetup.VD_HS3_REOPEN, 4, host::wirelessDebugging);
            }
            case PREPARE -> {
                status(out, VdSetupFlow.prepareStatus(s, c.sys(), VdSetupFlow.noPairStepBefore(flow)),
                        s.helper.failed() ? Mark.ERROR : s.helper.launching() ? Mark.SPIN : Mark.NONE);
                if (!s.helper.failed()) return;
                switch (VdSetupFlow.prepareFix(s, c.sys())) {
                    case WIFI -> host.button(out, CopyVdSetup.VD_HS2_WIFI_BTN, true, this::wifiSettings);
                    case WIRELESS -> {
                        host.button(out, Copy.VD_REACT1_BTN, true, host::wirelessDebugging);
                        // 开关读不到时看不出开没开，打开后给一个「再试一次」
                        link(out, CopyVdSetup.VD_HS4_RETRY, 0, this::retry);
                    }
                    case NONE -> {
                        host.button(out, CopyVdSetup.VD_HS4_RETRY, true, this::retry);
                        link(out, CopyVdSetup.VD_HS4_REPAIR, 0, this::repair);
                    }
                }
            }
        }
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

    /** 重新配对回到 V41；V49、V50、V51、V53 没有配对步骤，先换到 V52（M5）。 */
    private void repair() {
        if (VdSetupFlow.noPairStepBefore(flow)) {
            open(Flow.REPAIR);
        }
        repairByUser();
        refresh();
    }

    /** 钥匙还在也再配一次（V49、V50 / V51 / V53 的「重新配对」，镜投助手设置页的「重新配对」）。 */
    void repairByUser() {
        repairAgain = true;
        repairVoluntary = true;
        repairSessionSeen = false;
    }

    // ---------------- 第 3 步：配对 ----------------

    /** 两种配对先查通知，Android 13+ 授权后续接原动作。永久拒绝或关闭频道只给提醒卡。 */
    private void startPairing(Notif notif, VdBuiltinUi.QrTv tv) {
        if (host.testing()) return;
        if (tv == null) chooseCodeForPairing();
        if (notif == Notif.PERM && Build.VERSION.SDK_INT >= 33) {
            startAfterPermission = true;
            startQrAfterPermission = tv;
            requestNotifications();
            return;
        }
        if (!VdSetupFlow.canStartPairing(notif)) {
            helpChoice = null;
            refresh();
            return;
        }
        beginPairing(tv);
    }

    /** 配对码立即打开无线调试。二维码先等电视显示（V63 → V64），再由 qrShownCheck 进画中画和设置。 */
    private void beginPairing(VdBuiltinUi.QrTv tv) {
        repairSessionSeen = repairAgain;
        if (tv == null) {
            host.engine().startPairing();
            host.wirelessDebugging();
        } else {
            pairingInteracted = true;
            qrAwaitShown = true;
            lastQrTv = tv;
            host.engine().startQrPairing(tv);
        }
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
        if (granted) beginPairing(qr);
        host.refreshBuiltin();
    }

    /** V46 提醒卡（§3.1.6 notice 的 warn 样式，没有标题）：正文 + 去处按钮。 */
    private View notifCard(Notif n, String notice) {
        LinearLayout words = ui.vbox();
        words.addView(ui.text(notice, PhoneType.NOTICE_BODY, ui.c.text1));
        words.addView(ui.nbtn(VdSetupFlow.notifButton(n), v -> fixNotifications(n)), ui.wrap(8));
        return host.noticeCard("bell", words);
    }

    private void requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            activity.requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_PAIR_NOTIF);
        }
    }

    private void fixNotifications(Notif n) {
        if (host.testing()) return;
        String pkg = activity.getPackageName();
        Intent app = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg);
        switch (n) {
            case PERM -> requestNotifications();
            case PERM_DENIED -> host.settings(app);
            default -> {
                boolean appOn = activity.getSystemService(android.app.NotificationManager.class).areNotificationsEnabled();
                Intent channel = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, pkg).putExtra(Settings.EXTRA_CHANNEL_ID,
                        com.jinyule.mirror.sender.adb.AdbPairingNotifier.channelId(activity));
                if (appOn) host.settings(channel, app);
                else host.settings(app);
            }
        }
    }

    /** 镜投通知示意图（§12.10.3：沿用 V34 的示意图，只换字和小图标）。 */
    private View sketch() {
        return host.notificationSketch(host.notificationIcon(), CopyVdSetup.VD_HP_SKETCH_APP, CopyVdSetup.VD_HP_SKETCH_TITLE,
                CopyVdSetup.VD_HP_SKETCH_BTN, CopyVdSetup.VD_HP_SKETCH_FIELD, CopyVdSetup.VD_HP_SKETCH_CAP);
    }

    /** 「遇到问题？」折叠（§12.10.3）：一行 48 dp；展开后每条前加粗短标题，条间 10 dp。 */
    private View help(VdBuiltinUi.State s, Model m) {
        VdSetupFlow.PairVariant variant = variant(m, s);
        boolean open = variant.qr() ? VdSetupFlow.qrHelpExpanded(s, helpChoice)
                : VdSetupFlow.helpExpanded(s.pair, s.notif, helpChoice);
        LinearLayout box = helpHead(open);
        if (!open) return box;
        LinearLayout items = ui.vbox();
        items.setPadding(ui.dp(32), 0, ui.dp(4), ui.dp(4));
        for (String text : variant.qr() ? QR_HELP : CODE_HELP) {
            TextView item = helpItem(text);
            if (text.equals(CopyVdSetup.VD_HQ_HELP_STUCK) && VdSetupFlow.qrStuck(s)) {
                // 点过 3 次通知仍在等待时，突出卡住后的处理办法。
                item.setBackground(ui.rect(ui.c.amberSoft, 10, ui.c.amberLine, 1));
                item.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
                item.setTextColor(ui.c.text1);
            }
            items.addView(item, ui.fillW(items.getChildCount() == 0 ? 0 : 10));
        }
        if (variant.qr()) {
            VdSetupFlow.QrAct act = s.pair == Pair.NONE ? VdSetupFlow.QrAct.CODE_PAGE : VdSetupFlow.QrAct.TO_CODE;
            link(items, CopyVdSetup.VD_HQ_TOCODE_LINK, 0, () -> qrDo(act, s, null));
        } else {
            link(items, CopyVdSetup.VD_HP_MANUAL_LINK, 0, host::openManual);
            if (variant == VdSetupFlow.PairVariant.CODE_QR_NONE) items.addView(helpItem(CopyVdSetup.VD_HP_HELP_QR_NONE), ui.fillW(6));
        }
        if (m.shizukuInstalled) {
            items.addView(helpItem(CopyVdSetup.VD_HP_HELP_SHIZUKU), ui.fillW(6));
            link(items, CopyVdHelper.VD_HZ_LINK, 0, () -> activity.vdHelper().openShizuku());
        }
        box.addView(items, PhoneUi.fillW());
        return box;
    }

    private static final String[] CODE_HELP = {CopyVdSetup.VD_HP_HELP_NONOTIF, CopyVdSetup.VD_HP_HELP_NOBTN,
            CopyVdSetup.VD_HP_HELP_LOCKED, CopyVdSetup.VD_HP_HELP_MANUAL};
    private static final String[] QR_HELP = {CopyVdSetup.VD_HQ_HELP_NOENTRY, CopyVdSetup.VD_HQ_HELP_NOTV,
            CopyVdSetup.VD_HQ_HELP_STUCK, CopyVdSetup.VD_HQ_HELP_PIP, CopyVdSetup.VD_HQ_HELP_CODE};

    /** 「遇到问题？」的标题行（可点展开 / 收起）。 */
    private LinearLayout helpHead(boolean open) {
        LinearLayout box = ui.vbox();
        LinearLayout row = ui.hbox();
        row.setMinimumHeight(ui.dp(48));
        row.setPadding(ui.dp(4), 0, ui.dp(4), 0);
        row.addView(ui.icon("help", 18, ui.c.text2), host.square(18));
        row.addView(ui.text(CopyVdSetup.VD_HP_HELP_TITLE, PhoneType.AROW, ui.c.text1), ui.weight1(10, 0));
        row.addView(ui.icon(open ? "chevd" : "chev", 16, ui.c.text3), host.square(16));
        ui.clickable(row, ui.rect(0, 12), 12, v -> {
            helpChoice = !open;
            refresh();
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

    /** 二维码版的目标行、状态行、按钮和文字链接（V62–V66）。 */
    private void qrControls(LinearLayout words, VdSetupFlow.Ctx c, Model m) {
        VdBuiltinUi.State s = c.s();
        VdBuiltinUi.QrTv tv = VdSetupFlow.pickQrTv(m.qrTvs, qrPickKey);
        boolean many = m.qrTvs.size() > 1;
        if (s.pair == Pair.NONE && (tv != null || many)) {
            words.addView(qrTarget(tv, many), ui.fillW(10));
        }
        String tvName = s.qrTv != null ? s.qrTv : tv != null ? tv.name : null;
        View status = qrStatusRow(s, tvName);
        if (status != null) words.addView(status, ui.fillW(10));
        String warn = VdSetupFlow.qrWarn(s, m.phone);
        if (warn != null) words.addView(statusLine(warn, Mark.ERROR, s.qrForeign ? ui.c.red : ui.c.amberText),
                ui.fillW(8));
        VdSetupFlow.QrControls controls = VdSetupFlow.controls(s.pair);
        if (controls.label != null) {
            boolean enabled = c.sys().wifi() || !VdSetupFlow.qrNeedsWifi(controls.primary);
            TextView b = ui.nbtn(controls.label, true, v -> { if (enabled) qrDo(controls.primary, s, tv); });
            if (!enabled) b.setAlpha(.4f);
            words.addView(b, ui.wrap(10));
        }
        if (controls.linkLabel != null) {
            boolean enabled = c.sys().wifi() || !VdSetupFlow.qrNeedsWifi(controls.link);
            TextView link = ui.link(controls.linkLabel, null, enabled, false, v -> qrDo(controls.link, s, tv));
            // V62 的后备链接居中，其余跟着按钮左对齐。
            if (s.pair == Pair.NONE) link.setGravity(Gravity.CENTER);
            words.addView(link, s.pair == Pair.NONE ? ui.fillW(10) : ui.wrap(controls.label == null ? 10 : 4));
        }
    }

    /** 目标行：「二维码会显示在「示例电视」上」+ 右侧「换一台」（不止一台时；§3.1、§3.7）。 */
    private View qrTarget(VdBuiltinUi.QrTv tv, boolean many) {
        LinearLayout line = ui.hbox();
        String text = tv == null ? CopyVdSetup.VD_HQ_PICK_REQUIRED : Copy.f(CopyVdSetup.VD_HQ_TV, tv.name);
        // 不截断：电视名是动态内容，断行规则保证整名不拆开；放不下整段换行
        line.addView(ui.text(text, PhoneType.VD_QR_TV, ui.c.text2), PhoneUi.weight1());
        if (many) {
            LinearLayout.LayoutParams lp = PhoneUi.wrap();
            lp.leftMargin = ui.dp(12);
            line.addView(ui.link(CopyVdSetup.VD_HQ_TV_CHANGE, null, true, false, v -> host.pickQrTv()), lp);
        }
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
            label.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!label.isAttachedToWindow()) return;
                    String leftText = VdSetupFlow.countdown(s.qrDeadline - host.clock());
                    label.setText(VdSetupFlow.qrStatus(s.pair, tv, leftText));
                    label.postDelayed(this, 1000);
                }
            }, 1000 - Math.floorMod(left, 1000L));
            // 倒计时每秒变：读屏不跟着每秒播报
            line.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_NONE);
        }
        return line;
    }

    /** 一行状态（§12.10.3）：14 dp 图标（转圈 / 铃铛 / info）+ 12.5 sp 600 文字。 */
    private LinearLayout statusLine(String text, Mark mark, int color) {
        View icon = null;
        if (mark == Mark.SPIN) {
            ProgressBar spin = host.spinner(ui.c.amber);
            if (!PhoneUi.animationsOn() || host.testing()) spin.setIndeterminateDrawable(
                    ui.iconDrawable("refresh", 14, ui.c.amber));
            icon = spin;
        } else if (mark != Mark.NONE) {
            icon = ui.icon(mark == Mark.BELL ? "bell" : "info", 14, color);
        }
        LinearLayout line = host.statusLine(ui.text(text, PhoneType.VD_STATE, color), icon, 6);
        line.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        return line;
    }

    private void qrDo(VdSetupFlow.QrAct act, VdBuiltinUi.State s, VdBuiltinUi.QrTv tv) {
        switch (act) {
            case START -> {
                // 「再显示一次」用上次那台，除非在 V68 重新选过；缺目标时不能误开配对码会话。
                boolean useLast = s.pair != Pair.NONE && lastQrTv != null && (qrPickKey == null || tv == null);
                VdBuiltinUi.QrTv target = useLast ? lastQrTv : tv;
                if (target != null) startPairing(s.notif, target);
            }
            case REOPEN -> {
                if (!host.testing()) host.openQrPip(true);
            }
            case TO_CODE -> {
                if (host.testing()) return;
                chooseCodeForPairing();
                host.engine().switchToCode();
                host.wirelessDebugging();
            }
            case CODE_PAGE -> {
                codeChosen = true;
                refresh();
            }
            case NONE -> {}
        }
    }

    /** 等到电视显示了二维码（V63 → V64）：进画中画、0.5 秒后打开无线调试；别的结果（出错、取消）就不跳了。 */
    private void qrShownCheck(VdBuiltinUi.State s) {
        if (!qrAwaitShown || s.pair == Pair.TV_PENDING) return;
        qrAwaitShown = false;
        if (s.pair == Pair.QR_WAITING && !host.testing()) host.openQrPip(false);
    }

    private View tvSketch() {
        LinearLayout box = ui.vbox();
        box.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        box.setBackground(ui.rect(ui.c.bg, 14, ui.c.line2, 1));
        box.addView(new TvSketchView(activity, ui), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                ui.dp(120)));
        return host.caption(box, CopyVdSetup.VD_HQ_SKETCH_CAP);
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
        view.addView(note, ui.fillW(10));
        return view;
    }

    // ---------------- 设置好了（V10 改）----------------

    private void manageLink(LinearLayout out, int top) {
        out.addView(ui.link(CopyVdHelper.VD_HM_ENTRY, "gear", true, false, v -> activity.vdHelper().openManage()), ui.wrap(top));
    }

    private void renderDone(VdBuiltinUi.State s) {
        LinearLayout content = host.page(VdSetupFlow.title(flow));
        content.addView(host.okCard(VdSetupFlow.doneTitle(flow), CopyVdSetup.VD_HS_OK_BODY), ui.fillW(8));
        TextView auto = ui.text(VdSetupFlow.doneAuto(s), PhoneType.NOTICE_BODY, ui.c.text2);
        auto.setPadding(ui.dp(4), 0, ui.dp(4), 0);
        content.addView(auto, ui.fillW(12));
        if (expireCardShown == null) {
            expireCardShown = VdSetupFlow.showExpireCard(s);
            if (!host.testing()) activity.vdHelper().actions().refreshNoExpiry();
        }
        // 进页时已开会藏卡。之后在 V55 关闭，也要能回到这里重新打开。
        if (!s.expireOff) expireCardShown = true;
        if (expireCardShown) content.addView(expireCard(s), ui.fillW(12));
        manageLink(content, 8);
        content.addView(ui.tip("shield", CopyVdSetup.VD_HS_SCOPE), ui.fillW(12));
        host.dockButton(VdSetupFlow.doneCta(host.hasNext(), host.selected()), host::builtinDone);
    }

    /** 开关卡「不让配对过期」（§3.1.11 开关行 + 副文）：默认关，拨开 = 打开 V54；重新配对过来的描边强调。 */
    private View expireCard(VdBuiltinUi.State s) {
        boolean on = s.expireOff;
        String body = VdSetupFlow.expireBody(flow, repairVoluntary, s);
        LinearLayout card = host.switchRow(CopyVdSetup.VD_HC_CARD_TITLE, body, null, true);
        card.addView(ui.toggle(on));
        android.graphics.drawable.Drawable bg = ui.rect(ui.c.surface1, 14, flow == Flow.REPAIR ? ui.c.amberLine : ui.c.line, 1);
        // V54 回调只触发刷新，开关、正文和点击都由最新快照决定。
        if (!on && !host.testing()) ui.clickable(card, bg, 14, v -> activity.vdHelper().openConsent((Runnable) host::refreshBuiltin));
        else card.setBackground(bg);
        String state = on ? "已开启" : "已关闭";
        if (s.expiry == NoExpiry.UNKNOWN) state = "状态未知";
        else if (s.expiryReadFailed) state = on ? "上次为开启" : "上次为关闭";
        else if (s.expiry == NoExpiry.ON_UNVERIFIED) state = "已开启，来源未确认";
        if (Build.VERSION.SDK_INT >= 30) card.setStateDescription(state);
        PhoneUi.checkable(card, android.widget.Switch.class, () -> on, !on);
        return card;
    }

    /** V47：自带键盘避免分屏时遮住配对弹框。保留粘贴、实体键盘和显式提交，满 6 位不自动提交。 */
    View manualPanel(boolean askPort, Runnable onDone, Runnable onCancel) {
        return new ManualBox(askPort, onDone, onCancel);
    }

    /** 窄窗中两框按 3:2 并排、缩短键高。进出分屏只变布局，不搬输入框，以免丢焦点。 */
    private final class ManualBox extends LinearLayout {
        private final LinearLayout fields = new LinearLayout(activity), codeCol = ui.vbox(), actions = ui.vbox();
        private final LinearLayout pad;
        private final TextView desc = ui.text(CopyVdSetup.VD_HP_MANUAL_DESC, PhoneType.SHEET_DESC, ui.c.text2);
        private final TextView submit = ui.btn2(CopyVdSetup.VD_HP_MANUAL_SUBMIT, true, null);
        private final TextView cancel, codeErr;
        private final EditText code;
        private LinearLayout portCol;
        private TextView portLabel, portHint, sideLabel, portErr;
        private EditText port, typing;
        private Boolean compact;

        ManualBox(boolean askPort, Runnable onDone, Runnable onCancel) {
            super(activity);
            setOrientation(VERTICAL);
            LinearLayout.LayoutParams lp = ui.fillW(-6); // 抵消面板上边距，说明距标题 4 dp
            lp.bottomMargin = ui.dp(14);
            addView(desc, lp);
            addView(fields, PhoneUi.fillW());
            fields.addView(codeCol);
            code = field(this, CopyVdSetup.VD_HP_MANUAL_CODE, 6);
            typing = code;
            codeCol.addView(code, PhoneUi.fillW());
            codeErr = help(codeCol, CopyVdSetup.VD_HP_MANUAL_BAD, ui.c.red, 6);
            codeErr.setVisibility(GONE);
            codeErr.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
            if (askPort) {
                portCol = ui.vbox();
                fields.addView(portCol);
                portLabel = help(portCol, CopyVdSetup.VD_HP_MANUAL_PORT, ui.c.text1, 14);
                port = field(this, null, 5);
                port.setContentDescription(CopyVdSetup.VD_HP_MANUAL_PORT);
                portCol.addView(port, ui.fillW(6));
                portHint = help(portCol, CopyVdSetup.VD_HP_MANUAL_PORT_HINT, ui.c.text2, 6);
                portErr = help(portCol, CopyVdSetup.VD_HP_MANUAL_BADPORT, ui.c.red, 4);
                portErr.setVisibility(GONE);
                sideLabel = help(this, CopyVdSetup.VD_HP_MANUAL_PORT_SIDE, ui.c.text1, 6);
            }
            pad = PhoneNumPad.build(ui, () -> typing);
            addView(pad, ui.fillW(14));
            code.post(code::requestFocus);
            submit.setAlpha(.4f);
            VdPages.watch(code, () -> {
                if (code.length() > 0) chooseCodeForPairing();
                codeErr.setVisibility(GONE);
                submit.setAlpha(code.length() == 6 ? 1f : .4f);
            });
            ui.clickable(submit, ui.rect(ui.c.amber, 24), 24, v -> submit(onDone));
            cancel = ui.btn2(Copy.P_MANUAL_CANCEL, false, v -> onCancel.run());
            actions.addView(submit);
            actions.addView(cancel);
            addView(actions, PhoneUi.fillW());
        }

        private TextView help(LinearLayout parent, String text, int color, int top) {
            TextView label = ui.text(text, PhoneType.HELP, color);
            parent.addView(label, ui.fillW(top));
            return label;
        }

        private void submit(Runnable onDone) {
            String value = code.getText().toString();
            boolean valid = VdSetupFlow.validCode(value);
            codeErr.setVisibility(valid ? GONE : VISIBLE);
            Integer number = null;
            if (port != null && port.length() > 0) {
                number = VdSetupFlow.parsePort(port.getText().toString());
                portErr.setVisibility(number == null ? VISIBLE : GONE);
                if (number == null) return;
            }
            if (!valid) return;
            if (!host.testing()) host.engine().submitCode(value, number);
            onDone.run();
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
            // 竖排「配对」在上；并排时「配对」在右（同确认框）
            actions.removeAllViews();
            actions.addView(small ? cancel : submit, small ? ui.topMargin(PhoneUi.weight1(), 10) : ui.fillW(10));
            actions.addView(small ? submit : cancel, small ? ui.topMargin(ui.weight1(10, 0), 10) : ui.fillW(10));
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

    private EditText field(ManualBox box, String hint, int max) {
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
        f.setOnFocusChangeListener((v, focused) -> {
            f.setBackground(fieldBg(focused));
            if (focused) {
                box.typing = f; // 自带键盘输入到最后获得焦点的框
                v.post(box::reveal);
            }
        });
        f.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE && (event == null || event.getKeyCode() != KeyEvent.KEYCODE_ENTER
                    || event.getAction() != KeyEvent.ACTION_DOWN)) return false;
            box.submit.performClick();
            return true;
        });
        return f;
    }
}
