package com.jinyule.mirror.sender;

import com.jinyule.mirror.sender.VdBuiltinUi.Helper;
import com.jinyule.mirror.sender.VdBuiltinUi.Notif;
import com.jinyule.mirror.sender.VdBuiltinUi.Pair;
import com.jinyule.mirror.sender.a11y.SettingsNav.Goal;
import com.jinyule.mirror.sender.vd.VdRoute.Route;
import com.jinyule.mirror.sender.vd.VdRoute.Wd;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Android 12+ 内置路径上「哪一页、哪一步、说哪句」的纯函数（IMPL-SPEC §12.10.2 路线 → 界面、§12.10.4、§12.10.7）。
 * 页面（{@link VdSetupPages}）只负责把这里的结论画出来。
 */
final class VdSetupFlow {
    private VdSetupFlow() {}

    /** 每页的固定标题和步骤。V50 / V51 / V53 的准备步骤到达后才显示。 */
    enum Flow {
        SETUP(Copy.VD_SETUP_TITLE, Step.DEV, Step.WD, Step.PAIR, Step.PREPARE), // V39–V49 → V10
        WIRELESS(CopyVdSetup.VD_HR_WD_TITLE, Step.WD, Step.PREPARE), // V50
        WIFI(CopyVdSetup.VD_HR_WIFI_TITLE, Step.WIFI, Step.PREPARE), // V51
        DEV(CopyVdSetup.VD_HR_DEV_TITLE, Step.DEV, Step.WD, Step.PREPARE), // V53
        REPAIR(CopyVdSetup.VD_HR_REPAIR_TITLE, Step.WD, Step.PAIR, Step.PREPARE), // V52
        FAILED(CopyVdSetup.VD_HR_FAILED_TITLE, Step.PREPARE); // 首页进入 V49

        final String title;
        final List<Step> steps;

        Flow(String title, Step... steps) {
            this.title = title;
            this.steps = Collections.unmodifiableList(Arrays.asList(steps));
        }

        /** 全做完后停在「设置好了」（V10）；其余恢复页做完就关页、轻提示（§12.10.7）。 */
        boolean endsWithDone() { return this == SETUP || this == REPAIR; }
    }

    /** 一步是做什么。 */
    enum Step {
        DEV(CopyVdSetup.VD_HS1_TITLE, CopyVdSetup.VD_HS1_TIME, CopyVdSetup.VD_HS1_BODY),
        WD(CopyVdSetup.VD_HS2_TITLE, CopyVdSetup.VD_HS2_TIME, CopyVdSetup.VD_HS2_BODY),
        WIFI(CopyVdSetup.VD_HR_WIFI_TITLE, null, null),
        PAIR(CopyVdSetup.VD_HS3_TITLE, CopyVdSetup.VD_HS3_TIME, null), // 正文用三行 ①②③
        PREPARE(CopyVdSetup.VD_HS4_TITLE, CopyVdSetup.VD_HS4_TIME, CopyVdSetup.VD_HS4_BODY);

        final String title, time, body;

        Step(String title, String time, String body) {
            this.title = title;
            this.time = time;
            this.body = body;
        }
    }

    /** 配对失效先于开发者选项判定。V52 开发者选项关着时补第一步，打开后序号前移。 */
    static List<Step> steps(Flow flow, boolean dev) {
        return flow == Flow.REPAIR && !dev ? Flow.SETUP.steps : flow.steps;
    }

    static boolean hiddenUntilReached(Flow flow, Step step) {
        return step == Step.PREPARE && (flow == Flow.WIRELESS || flow == Flow.WIFI || flow == Flow.DEV);
    }

    /** wdAck 仅在无线调试读不到、用户点过「已经打开了，下一步」时有效。 */
    record Ctx(VdBuiltinUi.State s, VdBuiltinUi.Sys sys, boolean wdAck) {}

    static boolean done(Step step, Ctx c) {
        switch (step) {
            case DEV: return c.sys.dev();
            // 读得到就只看现在开没开：配对会话开着不等于无线调试开着（帮你点等用户打开开关时会话已经开了）。
            // 读不到时，用户说已经打开、或配对会话开着才算；已经结束的旧结果不算（检视 m1）
            case WD: return c.sys.dev() && (c.sys.wd() == Wd.ON
                    || c.sys.wd() == Wd.UNKNOWN && (c.wdAck || c.s.pair.live()));
            case WIFI: return c.sys.wifi();
            case PAIR: return c.s.pairOk();
            case PREPARE: return c.s.helper == Helper.READY;
            default: return false;
        }
    }

    /** 返回当前下标，完成时等于步数。配对或准备完成就跳过全部前置步骤，否则按顺序检查。 */
    static int current(Flow flow, Ctx c) {
        List<Step> steps = steps(flow, c.sys.dev());
        int last = -1;
        for (int i = 0; i < steps.size(); i++) {
            Step st = steps.get(i);
            if ((st == Step.PAIR || st == Step.PREPARE) && done(st, c)) last = i;
        }
        for (int i = last + 1; i < steps.size(); i++) if (!done(steps.get(i), c)) return i;
        return steps.size();
    }

    /** 路线 → 点「开始投屏」/ 面板里选单独投时进哪一页；null = 不进整页（就绪、准备中、不支持）。 */
    static Flow flowFor(Route r) {
        switch (r) {
            case SETUP: return Flow.SETUP;
            case NEED_WIRELESS: return Flow.WIRELESS;
            case NEED_WIFI: return Flow.WIFI;
            case NEED_DEV: return Flow.DEV;
            case REPAIR: return Flow.REPAIR;
            case LAUNCH_FAILED: return Flow.FAILED;
            default: return null;
        }
    }

    /** 恢复页跟随环境变化（含 TLS 拒绝转 V52）。首次设置、重新配对和正在准备的页面保持原流程。 */
    static Flow follow(Flow open, Route r) {
        if (open.endsWithDone()) return open;
        if (r == Route.REPAIR || r == Route.NEED_WIRELESS || r == Route.NEED_WIFI || r == Route.NEED_DEV) {
            return flowFor(r);
        }
        return open;
    }

    /**
     * 「让镜投帮你点」卡（DAY-a11y-pairing，用户 12-20 选定）要帮到哪一步；null = 这时不显示卡。
     * 当前步是开发者选项、无线调试或配对时显示：这一页有配对那一步、还没配好 → 一路帮到配好；否则帮到无线调试打开。
     * 二维码会话或配对正在进行时不显示（不和它抢）；无线调试那一步没连 Wi‑Fi 时先连 Wi‑Fi。
     */
    static Goal assistGoal(Flow flow, Step now, Ctx c) {
        if (now != Step.DEV && now != Step.WD && now != Step.PAIR) return null;
        if (now == Step.WD && !c.sys.wifi()) return null;
        Pair p = c.s.pair;
        if (p == Pair.TV_PENDING || p == Pair.QR_WAITING || p == Pair.QR_WORKING || p == Pair.WORKING) return null;
        List<Step> steps = steps(flow, c.sys.dev());
        if (steps.contains(Step.PAIR) && !done(Step.PAIR, c)) return Goal.PAIR;
        if (steps.contains(Step.WD)) return Goal.WD;
        return Goal.DEV;
    }

    // ---------------- 文案选择 ----------------

    static String title(Flow flow) { return flow.title; }

    /** 引导段；V49 一步页没有（正文就在那一步里）。 */
    static String lead(Flow flow, VdBuiltinUi.State s, boolean shizukuWasReady) {
        return lead(flow, s, shizukuWasReady, false);
    }

    /** @param voluntary 用户自己点的「重新配对」，配对其实没失效（集成检视 m6：不说「以前的配对失效了」） */
    static String lead(Flow flow, VdBuiltinUi.State s, boolean shizukuWasReady, boolean voluntary) {
        if (flow == Flow.REPAIR && voluntary) return CopyVdSetup.VD_HR_REPAIR_LEAD_AGAIN;
        switch (flow) {
            case WIRELESS: return s.notAllowed ? CopyVdSetup.VD_HR_WD_LEAD_NA : CopyVdSetup.VD_HR_WD_LEAD;
            case WIFI: return CopyVdSetup.VD_HR_WIFI_LEAD;
            case DEV: return CopyVdSetup.VD_HR_DEV_LEAD;
            case REPAIR: return s.keyBad ? CopyVdSetup.VD_HR_REPAIR_LEAD_KEY : CopyVdSetup.VD_HR_REPAIR_LEAD;
            case FAILED: return null;
            default: return shizukuWasReady ? CopyVdSetup.VD_HS_LEAD_FROM_SHIZUKU : CopyVdSetup.VD_HS_LEAD;
        }
    }

    /** 步骤标题。V50 的那一步用自己的「打开『无线调试』开关」；V51 的那一步用页面标题。 */
    static String stepTitle(Flow flow, Step step) {
        return step == Step.WD && flow == Flow.WIRELESS ? CopyVdSetup.VD_HR_WD_STEP_TITLE : step.title;
    }

    /** 步骤耗时；一步页里那一步不写（§12.10.7 没给），已完成的步骤由页面隐藏。 */
    static String stepTime(Flow flow, Step step) {
        if (flow == Flow.WIRELESS || flow == Flow.WIFI || flow == Flow.FAILED) return null;
        return step.time;
    }

    static String stepBody(Flow flow, Step step) {
        return step == Step.WD && flow == Flow.WIRELESS ? CopyVdSetup.VD_HR_WD_STEP_BODY : step.body;
    }

    // ---------------- 第 3 步：配对 ----------------

    /** 状态行；没有会话时没有。 */
    static String pairStatus(Pair p) {
        switch (p) {
            case WAITING: return CopyVdSetup.VD_HP_WAITING;
            case FOUND: return CopyVdSetup.VD_HP_FOUND;
            case WORKING: return CopyVdSetup.VD_HP_WORKING;
            case ERR_CODE: return CopyVdSetup.VD_HP_ERR_CODE;
            case ERR_WINDOW: return CopyVdSetup.VD_HP_ERR_WINDOW;
            case ERR_LOCKED: return CopyVdSetup.VD_HP_ERR_LOCKED;
            case ERR_TIMEOUT: return CopyVdSetup.VD_HP_ERR_TIMEOUT;
            case ERR_NOWIFI: return CopyVdSetup.VD_HP_ERR_NOWIFI;
            case ERR_UNKNOWN: return CopyVdSetup.VD_HP_ERR_UNKNOWN;
            default: return null;
        }
    }

    /** 状态行前的图标：转圈（等弹框、正在配对）/ 铃铛（已找到）/ info（出错）。 */
    enum Mark { NONE, SPIN, BELL, ERROR }

    static Mark pairMark(Pair p) {
        if (p.error()) return Mark.ERROR;
        if (p == Pair.FOUND) return Mark.BELL;
        return p == Pair.WAITING || p == Pair.WORKING ? Mark.SPIN : Mark.NONE;
    }

    /** 未开始或会话结束才给主按钮。仍能在通知中填码时按 V45 规则提供重开无线调试的链接。 */
    static String pairButton(Pair p) {
        switch (p) {
            case NONE: return CopyVdSetup.VD_HS3_BTN;
            case ERR_TIMEOUT, ERR_NOWIFI, ERR_UNKNOWN: return CopyVdSetup.VD_HS3_BTN_AGAIN;
            default: return null;
        }
    }

    static boolean pairReopen(Pair p) {
        return p == Pair.WAITING || p == Pair.FOUND || p == Pair.ERR_CODE || p == Pair.ERR_WINDOW
                || p == Pair.ERR_LOCKED;
    }

    /** V46 提醒卡正文；通知能用时 null。 */
    static String notifText(Notif n) {
        return notifText(n, false);
    }

    /** V46 二维码版不提填码，LOW 不提醒：N11 无需横幅。 */
    static String notifText(Notif n, boolean qr) {
        return switch (n) {
            case PERM, PERM_DENIED -> qr ? CopyVdSetup.VD_HQ_NOTIF_PERM : CopyVdSetup.VD_HP_NOTIF_PERM;
            case OFF -> qr ? CopyVdSetup.VD_HQ_NOTIF_OFF : CopyVdSetup.VD_HP_NOTIF_OFF;
            case LOW -> qr ? null : CopyVdSetup.VD_HP_NOTIF_LOW;
            default -> null;
        };
    }

    static String notifButton(Notif n) {
        switch (n) {
            case PERM: return CopyVdSetup.VD_HP_NOTIF_PERM_BTN;
            // 永久拒绝时点了打开 App 通知设置（§12.10.6 P5a），文字也说去设置（走查 #5，第 25 轮）
            case PERM_DENIED: return CopyVdSetup.VD_HP_NOTIF_DENIED_BTN;
            case OFF: return CopyVdSetup.VD_HP_NOTIF_OFF_BTN;
            case LOW: return CopyVdSetup.VD_HP_NOTIF_LOW_BTN;
            default: return null;
        }
    }

    /** 点「开始配对」时能不能直接开始会话：永久拒绝和频道关掉时不开始（§12.10.4「开始配对」第 1 条）。 */
    static boolean canStartPairing(Notif n) {
        return n == Notif.OK || n == Notif.LOW;
    }

    /** 「遇到问题？」默认收起；出现 V45 / V46 时自动展开。 */
    static boolean helpExpanded(Pair p, Notif n, Boolean userChoice) {
        if (userChoice != null) return userChoice;
        return p.error() || n != Notif.OK;
    }

    // ---------------- 第 3 步 · 二维码版（DESIGN-qr-pairing §2.1、§3.2）----------------

    /** 配对码会话中或有结果用 CODE，不显示切换链接。空闲时按是否有合适电视区分返回和查找。 */
    enum PairVariant {
        QR, CODE, CODE_QR_BACK, CODE_QR_NONE;

        boolean qr() { return this == QR; }
    }

    /** 会话及结果锁定原模式。空闲时尊重手选配对码，未手选且有新鲜电视才优先二维码（§2.1）。 */
    static PairVariant pairVariant(Pair p, boolean codeChosen, boolean hasQrTv) {
        if (p.qr()) return PairVariant.QR;
        if (p != Pair.NONE) return PairVariant.CODE;
        if (codeChosen) return hasQrTv ? PairVariant.CODE_QR_BACK : PairVariant.CODE_QR_NONE;
        return hasQrTv ? PairVariant.QR : PairVariant.CODE_QR_NONE;
    }

    static String pairTitle(PairVariant v) { return v.qr() ? CopyVdSetup.VD_HQ3_TITLE : CopyVdSetup.VD_HS3_TITLE; }

    static String pairTime(PairVariant v) { return v.qr() ? CopyVdSetup.VD_HQ3_TIME : CopyVdSetup.VD_HS3_TIME; }

    /** V68 保留仍在线的选择。未选时按在投、首页选中、最近连接的顺序取首台。 */
    static VdBuiltinUi.QrTv pickQrTv(List<VdBuiltinUi.QrTv> tvs, String chosenKey) {
        if (tvs == null || tvs.isEmpty()) return null;
        if (chosenKey != null) for (VdBuiltinUi.QrTv t : tvs) if (t.key().equals(chosenKey)) return t;
        // 多台电视且用户之前的选择失效时不要把二维码静默发到名单第一台，先让用户明确选择目标。
        if (chosenKey != null && tvs.size() > 1) return null;
        return tvs.get(0);
    }

    /** 倒计时 m:ss（向上取整：还剩 0.4 秒也显示 0:01，到点才是 0:00）。 */
    static String countdown(long leftMs) {
        long sec = leftMs <= 0 ? 0 : (leftMs + 999) / 1000;
        long m = sec / 60;
        long r = sec % 60;
        return m + ":" + (r < 10 ? "0" : "") + r;
    }

    /** 二维码版的状态行（V63–V66）；V62 没有。{@code left} 是倒计时（只有 V64 用）。 */
    static String qrStatus(Pair p, String tv, String left) {
        String name = tv == null || tv.isEmpty() ? CopyVdSetup.VD_HQ_SKETCH_TV : tv;
        switch (p) {
            case TV_PENDING: return Copy.f(CopyVdSetup.VD_HQ_ASKING, name);
            case QR_WAITING: return Copy.f(CopyVdSetup.VD_HQ_WAITING, name, left);
            case QR_WORKING: return CopyVdSetup.VD_HQ_WORKING;
            case ERR_QR_TIMEOUT: return CopyVdSetup.VD_HQ_ERR_TIMEOUT;
            case ERR_QR_FAILED: return CopyVdSetup.VD_HQ_ERR_FAILED;
            case ERR_QR_HIJACK: return CopyVdSetup.VD_HQ_ERR_HIJACK;
            case ERR_QR_TVCLOSED: return CopyVdSetup.VD_HQ_ERR_TVCLOSED;
            case ERR_QR_TVLOST: return Copy.f(CopyVdSetup.VD_HQ_ERR_TVLOST, name);
            case ERR_QR_NOWIFI: return CopyVdSetup.VD_HQ_ERR_NOWIFI;
            case ERR_QR_TVOFF: return Copy.f(CopyVdSetup.VD_HQ_ERR_TVOFF, name);
            case ERR_QR_TVOLD: return Copy.f(CopyVdSetup.VD_HQ_ERR_TVOLD, name);
            case ERR_QR_TVBUSY: return Copy.f(CopyVdSetup.VD_HQ_ERR_TVBUSY, name);
            default: return null;
        }
    }

    /** 状态行图标：等电视、正在配对转圈；等扫码铃铛；出错 info。 */
    static Mark qrMark(Pair p) {
        if (p.error()) return Mark.ERROR;
        if (p == Pair.QR_WAITING) return Mark.BELL;
        return p == Pair.TV_PENDING || p == Pair.QR_WORKING ? Mark.SPIN : Mark.NONE;
    }

    /** V64 的提醒行（锁过屏 / 见过陌生码）；没有返回 null。陌生码比锁屏要紧，两个都有时只说陌生码。 */
    static String qrWarn(VdBuiltinUi.State s, String phone) {
        if (s.pair != Pair.QR_WAITING) return null;
        if (s.qrForeign) return Copy.f(CopyVdSetup.VD_HQ_WARN_FOREIGN, phone);
        if (s.qrLocked) return CopyVdSetup.VD_HQ_WARN_LOCKED;
        return null;
    }

    /** REOPEN 回小窗不换码。TO_CODE 撤码并开配对码会话，CODE_PAGE 只换页面。 */
    enum QrAct { NONE, START, REOPEN, TO_CODE, CODE_PAGE }

    /** 实心按钮做什么（§3.2 表 + 主次规则：「电视用不了」时主按钮是「用配对码配对」）。 */
    static QrAct qrButton(Pair p) {
        if (p == Pair.NONE) return QrAct.START;
        if (p == Pair.QR_WAITING) return QrAct.REOPEN;
        if (p.tvUnusable()) return QrAct.TO_CODE;
        if (p.qr() && p.error()) return QrAct.START;
        return QrAct.NONE;
    }

    static String qrButtonLabel(Pair p) {
        switch (qrButton(p)) {
            case START: return p == Pair.NONE ? CopyVdSetup.VD_HQ_BTN : CopyVdSetup.VD_HQ_AGAIN;
            case REOPEN: return CopyVdSetup.VD_HQ_REOPEN;
            case TO_CODE: return CopyVdSetup.VD_HQ_TOCODE_BTN;
            default: return null;
        }
    }

    /** 链接文案和动作成对选择，V66 老电视没有重试入口。 */
    static QrAct qrLink(Pair p) {
        return switch (p) {
            case NONE -> QrAct.CODE_PAGE;
            case TV_PENDING, QR_WAITING -> QrAct.TO_CODE;
            case ERR_QR_TVOFF, ERR_QR_TVBUSY -> QrAct.START;
            case ERR_QR_TVOLD -> QrAct.NONE;
            default -> p.qr() && p.error() ? QrAct.TO_CODE : QrAct.NONE;
        };
    }

    static String qrLinkLabel(Pair p) {
        return switch (qrLink(p)) {
            case CODE_PAGE -> CopyVdSetup.VD_HQ_TOCODE;
            case START -> CopyVdSetup.VD_HQ_RETRY;
            case TO_CODE -> switch (p) {
                case TV_PENDING -> CopyVdSetup.VD_HQ_TOCODE;
                case QR_WAITING -> CopyVdSetup.VD_HQ_STOP;
                default -> CopyVdSetup.VD_HQ_TOCODE_LINK;
            };
            default -> null;
        };
    }

    /** 这一个动作要不要连着 Wi‑Fi（开会话、改用配对码都要；没 Wi‑Fi 时按钮不可点，连上后自动可点）。 */
    static boolean qrNeedsWifi(QrAct a) { return a == QrAct.START || a == QrAct.TO_CODE; }

    /** V66、锁屏、陌生码、通知不可用或点过 3 次仍在等扫码时自动展开，用户选择优先。 */
    static boolean qrHelpExpanded(VdBuiltinUi.State s, Boolean userChoice) {
        if (userChoice != null) return userChoice;
        return s.pair.error() || notifText(s.notif, true) != null
                || s.pair == Pair.QR_WAITING && (s.qrLocked || s.qrForeign || qrStuck(s));
    }

    /** 点了 3 次「扫完二维码后点这里」还在等：「遇到问题？」自动展开并突出第 3 条（协调者 12-19 裁定 4）。 */
    static boolean qrStuck(VdBuiltinUi.State s) {
        return s.pair == Pair.QR_WAITING && s.qrKicks >= 3;
    }

    // ---------------- 第 4 步：准备镜投助手 ----------------

    static String prepareStatus(Helper h, int attempt) {
        return prepareStatus(h, attempt, false);
    }

    /** M5：断网或无线调试关闭时先让用户修复环境。开关未知且连接失败按关处理。 */
    enum PrepFix { NONE, WIFI, WIRELESS }

    static PrepFix prepareFix(VdBuiltinUi.State s, VdBuiltinUi.Sys sys) {
        if (!s.helper.failed()) return PrepFix.NONE;
        if (!sys.wifi()) return PrepFix.WIFI;
        if (s.cause == VdBuiltinUi.Cause.NO_WIFI) return PrepFix.NONE;
        Wd wd = sys.wd();
        if (wd == Wd.OFF || wd != Wd.ON && s.cause == VdBuiltinUi.Cause.WIRELESS_OFF
                || wd == Wd.UNKNOWN && s.connectFailed) return PrepFix.WIRELESS;
        return PrepFix.NONE;
    }

    /** 失败原因已经不在了（连上了 Wi‑Fi、打开了无线调试）：该自动再准备一次，不让用户点「再试一次」。 */
    static boolean prepareCauseGone(VdBuiltinUi.State s, VdBuiltinUi.Sys sys) {
        if (!s.helper.failed()) return false;
        return s.cause == VdBuiltinUi.Cause.NO_WIFI && sys.wifi()
                || s.cause == VdBuiltinUi.Cause.WIRELESS_OFF && sys.wifi() && sys.wd() == Wd.ON;
    }

    /** 第 4 步状态行（按失败原因分，M5）；{@code oneStep} 见下。 */
    static String prepareStatus(VdBuiltinUi.State s, VdBuiltinUi.Sys sys, boolean oneStep) {
        switch (prepareFix(s, sys)) {
            case WIFI: return CopyVdSetup.VD_HS2_NOWIFI;
            case WIRELESS: return CopyVdSetup.VD_HS4_WD_OFF;
            default: return prepareStatus(s.helper, s.attempt, oneStep);
        }
    }

    /** 页上第 4 步的前面没有配对那一步（一步页、V50 / V51 / V53）：失败红字不提「上一步」。 */
    static boolean noPairStepBefore(Flow flow) { return !flow.steps.contains(Step.PAIR); }

    /** {@code oneStep}：V49 一步页（{@link Flow#FAILED}），页上没有「上一步」，失败的红字换成不提上一步的说法。 */
    static String prepareStatus(Helper h, int attempt, boolean oneStep) {
        switch (h) {
            case PREPARING: return attempt >= 2 ? Copy.f(CopyVdSetup.VD_HS4_WORKING_N, attempt) : CopyVdSetup.VD_HS4_WORKING;
            case CONFIRMING: return CopyVdSetup.VD_HS4_CONFIRM;
            case FAILED: return oneStep ? CopyVdSetup.VD_HS4_FAILED_ONE : CopyVdSetup.VD_HS4_FAILED;
            case FAILED_STOPPED: return CopyVdSetup.VD_HS4_FAILED_STOPPED;
            default: return null;
        }
    }

    // ---------------- 设置好了（V10 改）----------------

    static String doneTitle(Flow flow) {
        return flow == Flow.REPAIR ? CopyVdSetup.VD_HR_REPAIR_OK_TITLE : Copy.VD_OK_TITLE;
    }

    static String doneAuto(VdBuiltinUi.State s) {
        return s.autoRefused ? CopyVdSetup.VD_HS_OK_AUTO_REFUSED : CopyVdSetup.VD_HS_OK_AUTO;
    }

    /** 「不让配对过期」卡：授权超时已经是 0 时整张卡不显示。 */
    static boolean showExpireCard(VdBuiltinUi.State s) { return !s.expireOff; }

    static String expireBody(Flow flow) { return expireBody(flow, false); }

    /** @param voluntary 用户自己点的「重新配对」：不是因为 7 天过期，卡片副文用首次设置那句 */
    static String expireBody(Flow flow, boolean voluntary) {
        return flow == Flow.REPAIR && !voluntary ? CopyVdSetup.VD_HC_CARD_BODY_REPAIR : CopyVdSetup.VD_HC_CARD_BODY;
    }

    /** V10 只提供打开入口。关闭在 V55，不能把 V55 的「关掉」指令直接贴在只读的卡片上。 */
    static String expireBody(Flow flow, boolean voluntary, VdBuiltinUi.State s) {
        String body;
        switch (s.expiry) {
            case ON_BY_SYSTEM: body = CopyVdSetup.VD_HC_CARD_SYSTEM; break;
            case ON_UNVERIFIED: body = CopyVdSetup.VD_HC_CARD_UNVERIFIED; break;
            case ON_BY_MIRROR: body = CopyVdHelper.VD_HM_EXPIRE_SUB_ON; break;
            case UNKNOWN: return s.expiryReadFailed ? CopyVdHelper.VD_HC_READ_FAILED : CopyVdHelper.VD_HM_EXPIRE_UNKNOWN;
            default: body = expireBody(flow, voluntary);
        }
        return s.expiryReadFailed ? CopyVdHelper.VD_HM_EXPIRE_STALE + "。" + body : body;
    }

    static String doneCta(boolean fromStart, VdUi.App app) {
        if (fromStart) return CopyVdSetup.VD_HS_OK_CTA_START;
        return app == null ? Copy.VD_OK_CTA_PICK : Copy.VD_OK_CTA_DONE;
    }

    // ---------------- 首页「投什么」行、操作坞说明、面板状态行（§12.10.2 路线 → 界面）----------------

    /** M2：只在引擎确实准备中时显示进度。能启动但空闲时提示点开始才准备。 */
    static String rowSub(Route r, int sdk, boolean busy) {
        if (r == Route.SETUP) return CopyVdSetup.VD_ROW_APP_SETUP_IN;
        String status = routeStatus(r, busy, false);
        if (status != null) return status;
        return VdUi.lockMayStop(sdk) ? Copy.VD_ROW_APP_SUB_A12 : Copy.VD_ROW_APP_SUB;
    }

    /** 首页、面板、操作坞的恢复与准备状态同源；首次设置和就绪各用各的文案。 */
    private static String routeStatus(Route r, boolean busy, boolean dock) {
        if (r.preparing()) {
            boolean preparing = r == Route.PREPARING || busy;
            if (dock) return preparing ? CopyVdSetup.VD_HR_DOCK_PREPARING : CopyVdSetup.VD_HR_DOCK_IDLE;
            return preparing ? CopyVdSetup.VD_HR_ROW_PREPARING : CopyVdSetup.VD_HR_ROW_IDLE;
        }
        return switch (r) {
            case NEED_WIRELESS -> dock ? CopyVdSetup.VD_HR_DOCK_WIRELESS : CopyVdSetup.VD_HR_ROW_WIRELESS;
            case NEED_WIFI -> dock ? CopyVdSetup.VD_HR_DOCK_WIFI : CopyVdSetup.VD_HR_ROW_WIFI;
            case REPAIR -> dock ? CopyVdSetup.VD_HR_DOCK_REPAIR : CopyVdSetup.VD_HR_ROW_REPAIR;
            case NEED_DEV -> dock ? CopyVdSetup.VD_HR_DOCK_DEV : CopyVdSetup.VD_HR_ROW_DEV;
            case LAUNCH_FAILED -> dock ? CopyVdSetup.VD_HR_DOCK_FAILED : CopyVdSetup.VD_HR_ROW_FAILED;
            case NO_WIRELESS -> dock ? CopyVdSetup.VD_HR_DOCK_NOWD : CopyVdSetup.VD_HR_STATE_NOWD;
            default -> null;
        };
    }

    /** 行副文用琥珀色：要用户做事的（首次设置和 V38 各种）。准备中用 text2（§12.10.2：这不是要用户做的事）。 */
    static boolean rowAmber(Route r) {
        return r == Route.SETUP || r.needsStep();
    }

    static String dock(Route r, int sdk, boolean busy) {
        if (r == Route.SETUP) return CopyVdSetup.VD_DOCK_PRE_SETUP_IN;
        String status = routeStatus(r, busy, true);
        if (status != null) return status;
        return VdUi.lockMayStop(sdk) ? Copy.VD_DOCK_PRE_A12 : Copy.VD_DOCK_PRE;
    }

    /** 「投什么」面板里单独投选项的状态行。 */
    static String optionState(Route r, VdUi.App app, boolean busy) {
        if (r == Route.SETUP) return CopyVdSetup.VD_STATE_SETUP_IN;
        String status = routeStatus(r, busy, false);
        if (status != null) return status;
        return app == null ? Copy.VD_STATE_READY_SHORT : Copy.f(Copy.VD_STATE_READY, app.label);
    }

    /** 面板状态行前的图标。 */
    static String optionIcon(Route r, boolean busy) {
        if (r.ready()) return "check";
        if (r == Route.PREPARING || r.preparing() && busy || r == Route.LAUNCH_FAILED) return "refresh";
        if (r == Route.NEED_WIFI) return "wifi";
        return "info";
    }

    /** 选项说明（12+ 内置路径不再写「需要借助 Shizuku」）。 */
    static String optionDesc(int sdk) {
        return VdUi.lockMayStop(sdk) ? CopyVdSetup.VD_OPT_APP_DESC_IN_A12 : CopyVdSetup.VD_OPT_APP_DESC_IN;
    }

    // ---------------- 手动填码（V47）----------------

    /** 6 位数字（P1）。 */
    static boolean validCode(String s) {
        return s != null && s.length() == 6 && s.chars().allMatch(ch -> ch >= '0' && ch <= '9');
    }

    /** 弹框里冒号后面的数字：1–65535；不对返回 null。 */
    static Integer parsePort(String s) {
        if (s == null || s.isEmpty() || s.length() > 5 || !s.chars().allMatch(ch -> ch >= '0' && ch <= '9')) return null;
        int p = Integer.parseInt(s);
        return p >= 1 && p <= 65535 ? p : null;
    }
}
