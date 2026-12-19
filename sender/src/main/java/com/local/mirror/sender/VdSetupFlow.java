package com.local.mirror.sender;

import com.local.mirror.sender.VdBuiltinUi.Helper;
import com.local.mirror.sender.VdBuiltinUi.Notif;
import com.local.mirror.sender.VdBuiltinUi.Pair;
import com.local.mirror.sender.vd.VdRoute.Route;
import com.local.mirror.sender.vd.VdRoute.Wd;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Android 12+ 内置路径上「哪一页、哪一步、说哪句」的纯函数（IMPL-SPEC §12.10.2 路线 → 界面、§12.10.4、§12.10.7）。
 * 页面（{@link VdSetupPages}）只负责把这里的结论画出来。
 */
final class VdSetupFlow {
    private VdSetupFlow() {}

    /** 内置路径上的整页。 */
    enum Flow {
        /** 首次设置（V39–V49 → V10）。 */
        SETUP,
        /** V50 打开无线调试（一步页）。 */
        WIRELESS,
        /** V51 连上 Wi‑Fi（一步页）。 */
        WIFI,
        /** V53 重新打开开发者选项（两步页）。 */
        DEV,
        /** V52 重新配对（三步页）。 */
        REPAIR,
        /** V49 从首页进的一步页（镜投助手没准备好）。 */
        FAILED;

        /** 全做完后停在「设置好了」（V10）；其余恢复页做完就关页、轻提示（§12.10.7）。 */
        boolean endsWithDone() { return this == SETUP || this == REPAIR; }
    }

    /** 一步是做什么。 */
    enum Step { DEV, WD, WIFI, PAIR, PREPARE }

    private static final List<Step> SETUP_STEPS = Arrays.asList(Step.DEV, Step.WD, Step.PAIR, Step.PREPARE);

    /**
     * 这一页有哪几步。重新配对页在开发者选项关着时先多一步「打开开发者选项」（配对失效比开发者选项先判，
     * 无线调试的开关又在开发者选项里）；打开后这一步不再显示，后面的序号前移（同第 9 轮重新激活页的做法）。
     */
    static List<Step> steps(Flow flow, boolean dev) {
        if (flow == Flow.REPAIR && !dev) return Arrays.asList(Step.DEV, Step.WD, Step.PAIR, Step.PREPARE);
        switch (flow) {
            case WIRELESS: return Arrays.asList(Step.WD, Step.PREPARE);
            case WIFI: return Arrays.asList(Step.WIFI, Step.PREPARE);
            case DEV: return Arrays.asList(Step.DEV, Step.WD, Step.PREPARE);
            case REPAIR: return Arrays.asList(Step.WD, Step.PAIR, Step.PREPARE);
            case FAILED: return Collections.singletonList(Step.PREPARE);
            default: return SETUP_STEPS;
        }
    }

    /**
     * 恢复页（V50 / V51 / V53）最后的「准备镜投助手」在前面几步做完之前不显示（§12.10.7：「无线调试一打开……
     * 下面出现第 2 步」）。首次设置、重新配对、V49 一直显示。
     */
    static boolean hiddenUntilReached(Flow flow, Step step) {
        return step == Step.PREPARE && (flow == Flow.WIRELESS || flow == Flow.WIFI || flow == Flow.DEV);
    }

    /** 判定一步做完了没有要看的东西。 */
    static final class Ctx {
        final VdBuiltinUi.State s;
        final VdBuiltinUi.Sys sys;
        /** 无线调试读不到时，用户点过「已经打开了，下一步」。 */
        final boolean wdAck;

        Ctx(VdBuiltinUi.State s, VdBuiltinUi.Sys sys, boolean wdAck) {
            this.s = s;
            this.sys = sys;
            this.wdAck = wdAck;
        }
    }

    static boolean done(Step step, Ctx c) {
        switch (step) {
            case DEV: return c.sys.dev;
            case WD: return c.sys.dev && (c.sys.wd == Wd.ON || c.sys.wd == Wd.UNKNOWN && c.wdAck
                    // 配对会话开着时不再退回第 2 步（用户正在设置里，OriginOS 读数可能抖动）；
                    // 已经结束的旧结果不算（检视 m1：否则旧错误让第 2 步自动打勾，用户看不到「勾上始终允许」）
                    || c.s.pair.live());
            case WIFI: return c.sys.wifi;
            case PAIR: return c.s.pairOk();
            case PREPARE: return c.s.helper == Helper.READY;
            default: return false;
        }
    }

    /**
     * 当前是第几步（下标，从 0 起）；全做完返回 {@code steps.size()}。配对、准备这两步做完了，前面的步骤一律算完成
     * （之后开发者选项被关也不倒回去，由准备那一步报错）；开发者选项、无线调试、Wi‑Fi 按顺序判断。
     */
    static int current(Flow flow, Ctx c) {
        List<Step> steps = steps(flow, c.sys.dev);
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

    /**
     * 恢复页开着时路线变了，换成哪一页（§12.10.7：连上 Wi‑Fi 后按选路继续，可能还要 V50；连上时 TLS 被拒 → V52）。
     * 首次设置和重新配对页不换（它们自己按步骤走到底）；准备中、要启动时留在原页（准备那一步显示进度）。
     */
    static Flow follow(Flow open, Route r) {
        if (open.endsWithDone()) return open;
        if (r == Route.REPAIR || r == Route.NEED_WIRELESS || r == Route.NEED_WIFI || r == Route.NEED_DEV) {
            return flowFor(r);
        }
        return open;
    }

    // ---------------- 文案选择 ----------------

    static String title(Flow flow) {
        switch (flow) {
            case WIRELESS: return CopyVdSetup.VD_HR_WD_TITLE;
            case WIFI: return CopyVdSetup.VD_HR_WIFI_TITLE;
            case DEV: return CopyVdSetup.VD_HR_DEV_TITLE;
            case REPAIR: return CopyVdSetup.VD_HR_REPAIR_TITLE;
            case FAILED: return CopyVdSetup.VD_HR_FAILED_TITLE;
            default: return Copy.VD_SETUP_TITLE;
        }
    }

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
        switch (step) {
            case DEV: return CopyVdSetup.VD_HS1_TITLE;
            case WD: return flow == Flow.WIRELESS ? CopyVdSetup.VD_HR_WD_STEP_TITLE : CopyVdSetup.VD_HS2_TITLE;
            case WIFI: return CopyVdSetup.VD_HR_WIFI_TITLE;
            case PAIR: return CopyVdSetup.VD_HS3_TITLE;
            default: return CopyVdSetup.VD_HS4_TITLE;
        }
    }

    /** 步骤耗时；一步页里那一步不写（§12.10.7 没给），已完成的步骤由页面隐藏。 */
    static String stepTime(Flow flow, Step step) {
        if (flow == Flow.WIRELESS || flow == Flow.WIFI || flow == Flow.FAILED) return null;
        switch (step) {
            case DEV: return CopyVdSetup.VD_HS1_TIME;
            case WD: return CopyVdSetup.VD_HS2_TIME;
            case PAIR: return CopyVdSetup.VD_HS3_TIME;
            case PREPARE: return CopyVdSetup.VD_HS4_TIME;
            default: return null;
        }
    }

    static String stepBody(Flow flow, Step step) {
        switch (step) {
            case DEV: return CopyVdSetup.VD_HS1_BODY;
            case WD: return flow == Flow.WIRELESS ? CopyVdSetup.VD_HR_WD_STEP_BODY : CopyVdSetup.VD_HS2_BODY;
            case WIFI: return null;
            case PAIR: return null; // 三行 ①②③
            default: return CopyVdSetup.VD_HS4_BODY;
        }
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
        switch (p) {
            case WAITING:
            case WORKING: return Mark.SPIN;
            case FOUND: return Mark.BELL;
            default: return Mark.NONE;
        }
    }

    /**
     * 实心按钮：还没开始 =「开始配对」；会话已结束的失败 =「重新开始配对」；其余没有实心按钮
     * （等弹框、码不对、找不到弹框时给文字链接「再打开无线调试」，通知里的输入框还在，§12.10.4 V45）。
     */
    static String pairButton(Pair p) {
        switch (p) {
            case NONE: return CopyVdSetup.VD_HS3_BTN;
            case ERR_TIMEOUT:
            case ERR_NOWIFI:
            case ERR_UNKNOWN: return CopyVdSetup.VD_HS3_BTN_AGAIN;
            default: return null;
        }
    }

    static boolean pairReopen(Pair p) {
        return p == Pair.WAITING || p == Pair.FOUND || p == Pair.ERR_CODE || p == Pair.ERR_WINDOW
                || p == Pair.ERR_LOCKED;
    }

    /** V46 提醒卡正文；通知能用时 null。 */
    static String notifText(Notif n) {
        switch (n) {
            case PERM:
            case PERM_DENIED: return CopyVdSetup.VD_HP_NOTIF_PERM;
            case OFF: return CopyVdSetup.VD_HP_NOTIF_OFF;
            case LOW: return CopyVdSetup.VD_HP_NOTIF_LOW;
            default: return null;
        }
    }

    static String notifButton(Notif n) {
        switch (n) {
            case PERM:
            case PERM_DENIED: return CopyVdSetup.VD_HP_NOTIF_PERM_BTN;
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

    // ---------------- 第 4 步：准备镜投助手 ----------------

    static String prepareStatus(Helper h, int attempt) {
        return prepareStatus(h, attempt, false);
    }

    /**
     * 第 4 步失败时要用户做的事（集成检视 M5）：不在 Wi‑Fi、无线调试关着这两种引擎不自动重试，
     * 再试一次、重新配对都没用，要让用户连 Wi‑Fi / 打开无线调试。连不上本机无线调试、开关又读不到时也按「关着」给。
     */
    enum PrepFix { NONE, WIFI, WIRELESS }

    static PrepFix prepareFix(VdBuiltinUi.State s, VdBuiltinUi.Sys sys) {
        if (!s.helper.failed()) return PrepFix.NONE;
        if (s.cause == VdBuiltinUi.Cause.NO_WIFI || !sys.wifi) return sys.wifi ? PrepFix.NONE : PrepFix.WIFI;
        boolean wdNotOn = sys.wd != Wd.ON;
        if (s.cause == VdBuiltinUi.Cause.WIRELESS_OFF && wdNotOn) return PrepFix.WIRELESS;
        if (s.cause == VdBuiltinUi.Cause.CONNECT_FAILED && sys.wd == Wd.UNKNOWN) return PrepFix.WIRELESS;
        if (sys.wd == Wd.OFF) return PrepFix.WIRELESS;
        return PrepFix.NONE;
    }

    /** 失败原因已经不在了（连上了 Wi‑Fi、打开了无线调试）：该自动再准备一次，不让用户点「再试一次」。 */
    static boolean prepareCauseGone(VdBuiltinUi.State s, VdBuiltinUi.Sys sys) {
        if (!s.helper.failed()) return false;
        return s.cause == VdBuiltinUi.Cause.NO_WIFI && sys.wifi
                || s.cause == VdBuiltinUi.Cause.WIRELESS_OFF && sys.wifi && sys.wd == Wd.ON;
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
    static boolean noPairStepBefore(Flow flow) {
        return flow != Flow.SETUP && flow != Flow.REPAIR;
    }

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

    static String doneCta(boolean fromStart, VdUi.App app) {
        if (fromStart) return CopyVdSetup.VD_HS_OK_CTA_START;
        return app == null ? Copy.VD_OK_CTA_PICK : Copy.VD_OK_CTA_DONE;
    }

    // ---------------- 首页「投什么」行、操作坞说明、面板状态行（§12.10.2 路线 → 界面）----------------

    /**
     * 首页行副文；就绪时沿用原文案。{@code busy}：引擎此刻真在准备（集成检视 M2：「正在准备」以引擎状态为准，
     * 路线是「可以启动 / 自动打开」但引擎空闲时说「点开始时会准备」）。
     */
    static String rowSub(Route r, int sdk, boolean busy) {
        switch (r) {
            case SETUP: return CopyVdSetup.VD_ROW_APP_SETUP_IN;
            case PREPARING: return CopyVdSetup.VD_HR_ROW_PREPARING;
            case AUTO_ENABLE:
            case LAUNCH: return busy ? CopyVdSetup.VD_HR_ROW_PREPARING : CopyVdSetup.VD_HR_ROW_IDLE;
            case NEED_WIRELESS: return CopyVdSetup.VD_HR_ROW_WIRELESS;
            case NEED_WIFI: return CopyVdSetup.VD_HR_ROW_WIFI;
            case REPAIR: return CopyVdSetup.VD_HR_ROW_REPAIR;
            case NEED_DEV: return CopyVdSetup.VD_HR_ROW_DEV;
            case LAUNCH_FAILED: return CopyVdSetup.VD_HR_ROW_FAILED;
            case NO_WIRELESS: return CopyVdSetup.VD_HR_STATE_NOWD;
            default: return VdUi.lockMayStop(sdk) ? Copy.VD_ROW_APP_SUB_A12 : Copy.VD_ROW_APP_SUB;
        }
    }

    /** 行副文用琥珀色：要用户做事的（首次设置和 V38 各种）。准备中用 text2（§12.10.2：这不是要用户做的事）。 */
    static boolean rowAmber(Route r) {
        return r == Route.SETUP || r.needsStep();
    }

    static String dock(Route r, int sdk, boolean busy) {
        switch (r) {
            case SETUP: return CopyVdSetup.VD_DOCK_PRE_SETUP_IN;
            case PREPARING: return CopyVdSetup.VD_HR_DOCK_PREPARING;
            case AUTO_ENABLE:
            case LAUNCH: return busy ? CopyVdSetup.VD_HR_DOCK_PREPARING : CopyVdSetup.VD_HR_DOCK_IDLE;
            case NEED_WIRELESS: return CopyVdSetup.VD_HR_DOCK_WIRELESS;
            case NEED_WIFI: return CopyVdSetup.VD_HR_DOCK_WIFI;
            case REPAIR: return CopyVdSetup.VD_HR_DOCK_REPAIR;
            case NEED_DEV: return CopyVdSetup.VD_HR_DOCK_DEV;
            case LAUNCH_FAILED: return CopyVdSetup.VD_HR_DOCK_FAILED;
            default: return VdUi.lockMayStop(sdk) ? Copy.VD_DOCK_PRE_A12 : Copy.VD_DOCK_PRE;
        }
    }

    /** 「投什么」面板里单独投选项的状态行。 */
    static String optionState(Route r, VdUi.App app, boolean busy) {
        switch (r) {
            case SETUP: return CopyVdSetup.VD_STATE_SETUP_IN;
            case PREPARING: return CopyVdSetup.VD_HR_STATE_PREPARING;
            case AUTO_ENABLE:
            case LAUNCH: return busy ? CopyVdSetup.VD_HR_STATE_PREPARING : CopyVdSetup.VD_HR_STATE_IDLE;
            case NEED_WIRELESS: return CopyVdSetup.VD_HR_STATE_WIRELESS;
            case NEED_WIFI: return CopyVdSetup.VD_HR_STATE_WIFI;
            case REPAIR: return CopyVdSetup.VD_HR_STATE_REPAIR;
            case NEED_DEV: return CopyVdSetup.VD_HR_STATE_DEV;
            case LAUNCH_FAILED: return CopyVdSetup.VD_HR_STATE_FAILED;
            case NO_WIRELESS: return CopyVdSetup.VD_HR_STATE_NOWD;
            default: return app == null ? Copy.VD_STATE_READY_SHORT : Copy.f(Copy.VD_STATE_READY, app.label);
        }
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
