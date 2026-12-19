package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.local.mirror.sender.VdBuiltinUi.Helper;
import com.local.mirror.sender.VdBuiltinUi.Notif;
import com.local.mirror.sender.VdBuiltinUi.Pair;
import com.local.mirror.sender.VdSetupFlow.Flow;
import com.local.mirror.sender.VdSetupFlow.Step;
import com.local.mirror.sender.vd.ShizukuStartWatch;
import com.local.mirror.sender.vd.ShizukuStatus;
import com.local.mirror.sender.vd.VdRoute;
import com.local.mirror.sender.vd.VdRoute.Route;
import com.local.mirror.sender.vd.VdRoute.Wd;
import com.local.mirror.sender.vd.builtin.VdBuiltinSnapshot;

import java.util.Arrays;

import org.junit.Test;

/** IMPL-SPEC §12.10.4 / §12.10.7 的步骤判定和 §12.10.2「路线 → 界面」的文案选择。 */
public class VdSetupFlowTest {
    private static VdBuiltinUi.Sys sys(boolean wifi, boolean dev, Wd wd) { return new VdBuiltinUi.Sys(wifi, dev, wd); }

    private static VdSetupFlow.Ctx ctx(VdBuiltinUi.Builder b, VdBuiltinUi.Sys sys, boolean ack) {
        return new VdSetupFlow.Ctx(b.build(), sys, ack);
    }

    private static VdBuiltinUi.Builder unpaired() { return new VdBuiltinUi.Builder(); }

    private static VdBuiltinUi.Builder paired() { return new VdBuiltinUi.Builder().paired(true); }

    @Test public void setupWalksFourSteps() {
        assertEquals(Arrays.asList(Step.DEV, Step.WD, Step.PAIR, Step.PREPARE), VdSetupFlow.steps(Flow.SETUP, false));
        // 1 开发者选项
        assertEquals(0, VdSetupFlow.current(Flow.SETUP, ctx(unpaired(), sys(true, false, Wd.OFF), false)));
        // 开发者选项没开时，无线调试读到开着也不跳过（开关在开发者选项里）
        assertEquals(0, VdSetupFlow.current(Flow.SETUP, ctx(unpaired(), sys(true, false, Wd.ON), false)));
        // 2 无线调试
        assertEquals(1, VdSetupFlow.current(Flow.SETUP, ctx(unpaired(), sys(true, true, Wd.OFF), false)));
        assertEquals(1, VdSetupFlow.current(Flow.SETUP, ctx(unpaired(), sys(false, true, Wd.OFF), false)));
        // 读不到：点了「已经打开了，下一步」才往下
        assertEquals(1, VdSetupFlow.current(Flow.SETUP, ctx(unpaired(), sys(true, true, Wd.UNKNOWN), false)));
        assertEquals(2, VdSetupFlow.current(Flow.SETUP, ctx(unpaired(), sys(true, true, Wd.UNKNOWN), true)));
        // 3 配对
        assertEquals(2, VdSetupFlow.current(Flow.SETUP, ctx(unpaired(), sys(true, true, Wd.ON), false)));
        // 会话开始后无线调试读数抖动也不退回第 2 步
        assertEquals(2, VdSetupFlow.current(Flow.SETUP, ctx(unpaired().pair(Pair.WAITING), sys(true, true, Wd.OFF), false)));
        // 已经结束的旧结果（等太久、断了 Wi‑Fi）不让第 2 步自动打勾（检视 m1）
        assertEquals(1, VdSetupFlow.current(Flow.SETUP, ctx(unpaired().pair(Pair.ERR_TIMEOUT), sys(true, true, Wd.OFF), false)));
        assertEquals(1, VdSetupFlow.current(Flow.SETUP, ctx(unpaired().pair(Pair.ERR_NOWIFI), sys(true, true, Wd.OFF), false)));
        // 会话还开着的出错（码错、没找到弹框、锁屏）照旧不退回
        assertEquals(2, VdSetupFlow.current(Flow.SETUP, ctx(unpaired().pair(Pair.ERR_LOCKED), sys(true, true, Wd.OFF), false)));
        // 4 准备
        assertEquals(3, VdSetupFlow.current(Flow.SETUP, ctx(paired().helper(Helper.PREPARING), sys(true, true, Wd.ON), false)));
        // 配对好了以后开发者选项被关：不倒回第 1 步，由第 4 步报错
        assertEquals(3, VdSetupFlow.current(Flow.SETUP, ctx(paired().helper(Helper.FAILED), sys(true, false, Wd.OFF), false)));
        // 全部做完 → 设置好了
        assertEquals(4, VdSetupFlow.current(Flow.SETUP, ctx(paired().helper(Helper.READY), sys(true, true, Wd.ON), false)));
        assertTrue(Flow.SETUP.endsWithDone());
        assertTrue(Flow.REPAIR.endsWithDone());
        assertFalse(Flow.WIRELESS.endsWithDone());
    }

    @Test public void recoveryPages() {
        // V50：打开无线调试 → 准备
        VdSetupFlow.Ctx off = ctx(paired(), sys(true, true, Wd.OFF), false);
        assertEquals(0, VdSetupFlow.current(Flow.WIRELESS, off));
        assertTrue(VdSetupFlow.hiddenUntilReached(Flow.WIRELESS, Step.PREPARE));
        assertEquals(1, VdSetupFlow.current(Flow.WIRELESS, ctx(paired().helper(Helper.PREPARING), sys(true, true, Wd.ON), false)));
        assertEquals(2, VdSetupFlow.current(Flow.WIRELESS, ctx(paired().helper(Helper.READY), sys(true, true, Wd.ON), false)));
        // V51：Wi‑Fi
        assertEquals(0, VdSetupFlow.current(Flow.WIFI, ctx(paired(), sys(false, true, Wd.OFF), false)));
        // V53：开发者选项、无线调试两步
        assertEquals(Arrays.asList(Step.DEV, Step.WD, Step.PREPARE), VdSetupFlow.steps(Flow.DEV, false));
        assertEquals(0, VdSetupFlow.current(Flow.DEV, ctx(paired(), sys(true, false, Wd.OFF), false)));
        assertEquals(1, VdSetupFlow.current(Flow.DEV, ctx(paired(), sys(true, true, Wd.OFF), false)));
        // V52：开发者选项开着时三步；关着时先多一步
        assertEquals(Arrays.asList(Step.WD, Step.PAIR, Step.PREPARE), VdSetupFlow.steps(Flow.REPAIR, true));
        assertEquals(Arrays.asList(Step.DEV, Step.WD, Step.PAIR, Step.PREPARE), VdSetupFlow.steps(Flow.REPAIR, false));
        assertEquals(1, VdSetupFlow.current(Flow.REPAIR, ctx(paired().revoked(true), sys(true, true, Wd.ON), false)));
        assertEquals(1, VdSetupFlow.current(Flow.REPAIR, ctx(paired().keyBad(true), sys(true, true, Wd.ON), false)));
        assertEquals(2, VdSetupFlow.current(Flow.REPAIR, ctx(paired().helper(Helper.PREPARING), sys(true, true, Wd.ON), false)));
        assertFalse(VdSetupFlow.hiddenUntilReached(Flow.REPAIR, Step.PREPARE));
        // V49 一步页
        assertEquals(0, VdSetupFlow.current(Flow.FAILED, ctx(paired().helper(Helper.FAILED), sys(true, true, Wd.ON), false)));
    }

    @Test public void routeToPage() {
        assertEquals(Flow.SETUP, VdSetupFlow.flowFor(Route.SETUP));
        assertEquals(Flow.WIRELESS, VdSetupFlow.flowFor(Route.NEED_WIRELESS));
        assertEquals(Flow.WIFI, VdSetupFlow.flowFor(Route.NEED_WIFI));
        assertEquals(Flow.DEV, VdSetupFlow.flowFor(Route.NEED_DEV));
        assertEquals(Flow.REPAIR, VdSetupFlow.flowFor(Route.REPAIR));
        assertEquals(Flow.FAILED, VdSetupFlow.flowFor(Route.LAUNCH_FAILED));
        for (Route r : new Route[] {Route.READY_HELPER, Route.READY_SHIZUKU, Route.PREPARING, Route.LAUNCH,
                Route.AUTO_ENABLE, Route.UNSUPPORTED, Route.NO_WIRELESS, Route.SHIZUKU_LEGACY}) {
            assertNull(r.name(), VdSetupFlow.flowFor(r));
        }
        // 连上 Wi‑Fi 以后还要打开无线调试 → 换成 V50；TLS 被拒 → V52；准备中留在原页
        assertEquals(Flow.WIRELESS, VdSetupFlow.follow(Flow.WIFI, Route.NEED_WIRELESS));
        assertEquals(Flow.REPAIR, VdSetupFlow.follow(Flow.WIRELESS, Route.REPAIR));
        assertEquals(Flow.WIFI, VdSetupFlow.follow(Flow.WIFI, Route.PREPARING));
        assertEquals(Flow.FAILED, VdSetupFlow.follow(Flow.FAILED, Route.LAUNCH_FAILED));
        // 首次设置、重新配对页不换
        assertEquals(Flow.SETUP, VdSetupFlow.follow(Flow.SETUP, Route.NEED_WIFI));
        assertEquals(Flow.REPAIR, VdSetupFlow.follow(Flow.REPAIR, Route.NEED_DEV));
    }

    @Test public void pageTexts() {
        VdBuiltinUi.State plain = paired().build();
        assertEquals(CopyVdSetup.VD_HS_LEAD, VdSetupFlow.lead(Flow.SETUP, plain, false));
        assertEquals(CopyVdSetup.VD_HS_LEAD_FROM_SHIZUKU, VdSetupFlow.lead(Flow.SETUP, plain, true));
        assertEquals(CopyVdSetup.VD_HR_WD_LEAD, VdSetupFlow.lead(Flow.WIRELESS, plain, false));
        assertEquals(CopyVdSetup.VD_HR_WD_LEAD_NA, VdSetupFlow.lead(Flow.WIRELESS, paired().notAllowed(true).build(), false));
        assertEquals(CopyVdSetup.VD_HR_REPAIR_LEAD, VdSetupFlow.lead(Flow.REPAIR, plain, false));
        assertEquals(CopyVdSetup.VD_HR_REPAIR_LEAD_KEY, VdSetupFlow.lead(Flow.REPAIR, paired().keyBad(true).build(), false));
        assertNull(VdSetupFlow.lead(Flow.FAILED, plain, false));
        assertEquals(CopyVdSetup.VD_HR_FAILED_TITLE, VdSetupFlow.title(Flow.FAILED));
        assertEquals(Copy.VD_SETUP_TITLE, VdSetupFlow.title(Flow.SETUP));
        assertEquals(CopyVdSetup.VD_HR_WD_STEP_TITLE, VdSetupFlow.stepTitle(Flow.WIRELESS, Step.WD));
        assertEquals(CopyVdSetup.VD_HS2_TITLE, VdSetupFlow.stepTitle(Flow.SETUP, Step.WD));
        assertEquals(CopyVdSetup.VD_HS2_TIME, VdSetupFlow.stepTime(Flow.SETUP, Step.WD));
        assertEquals(CopyVdSetup.VD_HS2_TIME, VdSetupFlow.stepTime(Flow.DEV, Step.WD));
        assertNull(VdSetupFlow.stepTime(Flow.WIRELESS, Step.WD));
        assertNull(VdSetupFlow.stepBody(Flow.SETUP, Step.PAIR));
    }

    @Test public void pairStep() {
        assertEquals(CopyVdSetup.VD_HS3_BTN, VdSetupFlow.pairButton(Pair.NONE));
        assertNull(VdSetupFlow.pairStatus(Pair.NONE));
        assertEquals(VdSetupFlow.Mark.SPIN, VdSetupFlow.pairMark(Pair.WAITING));
        assertEquals(VdSetupFlow.Mark.BELL, VdSetupFlow.pairMark(Pair.FOUND));
        assertEquals(VdSetupFlow.Mark.SPIN, VdSetupFlow.pairMark(Pair.WORKING));
        assertNull(VdSetupFlow.pairButton(Pair.WORKING));
        assertFalse(VdSetupFlow.pairReopen(Pair.WORKING));
        // P2 / P3：会话还在，给「再打开无线调试」，不重开会话
        for (Pair p : new Pair[] {Pair.ERR_CODE, Pair.ERR_WINDOW, Pair.ERR_LOCKED}) {
            assertNull(VdSetupFlow.pairButton(p));
            assertTrue(VdSetupFlow.pairReopen(p));
            assertEquals(VdSetupFlow.Mark.ERROR, VdSetupFlow.pairMark(p));
            assertTrue(p.live());
        }
        // P4 / P6 / 其他：会话已结束，「重新开始配对」
        for (Pair p : new Pair[] {Pair.ERR_TIMEOUT, Pair.ERR_NOWIFI, Pair.ERR_UNKNOWN}) {
            assertEquals(CopyVdSetup.VD_HS3_BTN_AGAIN, VdSetupFlow.pairButton(p));
            assertFalse(VdSetupFlow.pairReopen(p));
            assertFalse(p.live());
        }
        assertEquals(CopyVdSetup.VD_HP_ERR_CODE, VdSetupFlow.pairStatus(Pair.ERR_CODE));
        assertEquals(CopyVdSetup.VD_HP_ERR_WINDOW, VdSetupFlow.pairStatus(Pair.ERR_WINDOW));
        assertEquals(CopyVdSetup.VD_HP_ERR_TIMEOUT, VdSetupFlow.pairStatus(Pair.ERR_TIMEOUT));
        assertEquals(CopyVdSetup.VD_HP_ERR_NOWIFI, VdSetupFlow.pairStatus(Pair.ERR_NOWIFI));
        assertEquals(CopyVdSetup.VD_HP_ERR_UNKNOWN, VdSetupFlow.pairStatus(Pair.ERR_UNKNOWN));
    }

    @Test public void notificationsAndHelp() {
        assertNull(VdSetupFlow.notifText(Notif.OK));
        assertEquals(CopyVdSetup.VD_HP_NOTIF_PERM, VdSetupFlow.notifText(Notif.PERM));
        assertEquals(CopyVdSetup.VD_HP_NOTIF_PERM_BTN, VdSetupFlow.notifButton(Notif.PERM_DENIED));
        assertEquals(CopyVdSetup.VD_HP_NOTIF_OFF_BTN, VdSetupFlow.notifButton(Notif.OFF));
        assertEquals(CopyVdSetup.VD_HP_NOTIF_LOW, VdSetupFlow.notifText(Notif.LOW));
        // 永久拒绝、频道被关不开始；横幅弱只是提醒，照常可开始
        assertTrue(VdSetupFlow.canStartPairing(Notif.OK));
        assertTrue(VdSetupFlow.canStartPairing(Notif.LOW));
        assertFalse(VdSetupFlow.canStartPairing(Notif.OFF));
        assertFalse(VdSetupFlow.canStartPairing(Notif.PERM_DENIED));
        // 「遇到问题？」默认收起；出错、通知不能用时自动展开；用户点过以后按用户的
        assertFalse(VdSetupFlow.helpExpanded(Pair.NONE, Notif.OK, null));
        assertFalse(VdSetupFlow.helpExpanded(Pair.WAITING, Notif.OK, null));
        assertTrue(VdSetupFlow.helpExpanded(Pair.ERR_CODE, Notif.OK, null));
        assertTrue(VdSetupFlow.helpExpanded(Pair.NONE, Notif.PERM, null));
        assertFalse(VdSetupFlow.helpExpanded(Pair.ERR_CODE, Notif.OK, false));
        assertTrue(VdSetupFlow.helpExpanded(Pair.NONE, Notif.OK, true));
    }

    @Test public void prepareStep() {
        assertEquals(CopyVdSetup.VD_HS4_WORKING, VdSetupFlow.prepareStatus(Helper.PREPARING, 1));
        assertEquals("正在准备镜投助手（第 3 次）…", VdSetupFlow.prepareStatus(Helper.PREPARING, 3));
        assertEquals(CopyVdSetup.VD_HS4_CONFIRM, VdSetupFlow.prepareStatus(Helper.CONFIRMING, 2));
        assertEquals(CopyVdSetup.VD_HS4_FAILED, VdSetupFlow.prepareStatus(Helper.FAILED, 5));
        assertEquals(CopyVdSetup.VD_HS4_FAILED_STOPPED, VdSetupFlow.prepareStatus(Helper.FAILED_STOPPED, 5));
        // V49 一步页没有「上一步」（协调者裁定）：红字不提上一步，和「重新配对」对上
        assertEquals(CopyVdSetup.VD_HS4_FAILED_ONE, VdSetupFlow.prepareStatus(Helper.FAILED, 5, true));
        assertEquals(CopyVdSetup.VD_HS4_FAILED_STOPPED, VdSetupFlow.prepareStatus(Helper.FAILED_STOPPED, 5, true));
        assertFalse(CopyVdSetup.VD_HS4_FAILED_ONE.contains("上一步"));
        assertNull(VdSetupFlow.prepareStatus(Helper.IDLE, 0));
        assertNull(VdSetupFlow.prepareStatus(Helper.READY, 0));
    }

    @Test public void donePage() {
        assertEquals(Copy.VD_OK_TITLE, VdSetupFlow.doneTitle(Flow.SETUP));
        assertEquals(CopyVdSetup.VD_HR_REPAIR_OK_TITLE, VdSetupFlow.doneTitle(Flow.REPAIR));
        assertEquals(CopyVdSetup.VD_HS_OK_AUTO, VdSetupFlow.doneAuto(paired().build()));
        assertEquals(CopyVdSetup.VD_HS_OK_AUTO_REFUSED, VdSetupFlow.doneAuto(paired().autoRefused(true).build()));
        assertTrue(VdSetupFlow.showExpireCard(paired().build()));
        assertFalse(VdSetupFlow.showExpireCard(paired().expireOff(true).build()));
        assertEquals(CopyVdSetup.VD_HC_CARD_BODY_REPAIR, VdSetupFlow.expireBody(Flow.REPAIR));
        assertEquals(CopyVdSetup.VD_HC_CARD_BODY, VdSetupFlow.expireBody(Flow.SETUP));
        assertEquals(CopyVdSetup.VD_HS_OK_CTA_START, VdSetupFlow.doneCta(true, null));
        assertEquals(Copy.VD_OK_CTA_PICK, VdSetupFlow.doneCta(false, null));
        assertEquals(Copy.VD_OK_CTA_DONE, VdSetupFlow.doneCta(false, TestExtras.APP));
    }

    @Test public void homeAndPanelTexts() {
        assertEquals(CopyVdSetup.VD_ROW_APP_SETUP_IN, VdSetupFlow.rowSub(Route.SETUP, 34));
        for (Route r : new Route[] {Route.PREPARING, Route.AUTO_ENABLE, Route.LAUNCH}) {
            assertEquals(CopyVdSetup.VD_HR_ROW_PREPARING, VdSetupFlow.rowSub(r, 34));
            assertEquals(CopyVdSetup.VD_HR_DOCK_PREPARING, VdSetupFlow.dock(r, 34));
            assertEquals(CopyVdSetup.VD_HR_STATE_PREPARING, VdSetupFlow.optionState(r, null));
            assertFalse("准备中不用琥珀色", VdSetupFlow.rowAmber(r));
        }
        assertEquals(CopyVdSetup.VD_HR_ROW_WIRELESS, VdSetupFlow.rowSub(Route.NEED_WIRELESS, 34));
        assertEquals(CopyVdSetup.VD_HR_DOCK_WIFI, VdSetupFlow.dock(Route.NEED_WIFI, 34));
        assertEquals(CopyVdSetup.VD_HR_ROW_REPAIR, VdSetupFlow.rowSub(Route.REPAIR, 34));
        assertEquals(CopyVdSetup.VD_HR_DOCK_DEV, VdSetupFlow.dock(Route.NEED_DEV, 34));
        assertEquals(CopyVdSetup.VD_HR_STATE_FAILED, VdSetupFlow.optionState(Route.LAUNCH_FAILED, null));
        assertEquals(CopyVdSetup.VD_HR_STATE_NOWD, VdSetupFlow.optionState(Route.NO_WIRELESS, null));
        assertEquals(CopyVdSetup.VD_DOCK_PRE_SETUP_IN, VdSetupFlow.dock(Route.SETUP, 34));
        for (Route r : new Route[] {Route.SETUP, Route.NEED_WIRELESS, Route.NEED_WIFI, Route.REPAIR, Route.NEED_DEV,
                Route.LAUNCH_FAILED}) {
            assertTrue(r.name(), VdSetupFlow.rowAmber(r));
        }
        // 就绪沿用原文案
        assertEquals(Copy.VD_ROW_APP_SUB, VdSetupFlow.rowSub(Route.READY_HELPER, 34));
        assertEquals(Copy.VD_ROW_APP_SUB_A12, VdSetupFlow.rowSub(Route.READY_HELPER, 31));
        assertEquals(Copy.VD_DOCK_PRE, VdSetupFlow.dock(Route.READY_HELPER, 34));
        assertEquals(Copy.f(Copy.VD_STATE_READY, "哔哩哔哩"), VdSetupFlow.optionState(Route.READY_HELPER, TestExtras.APP));
        assertEquals("check", VdSetupFlow.optionIcon(Route.READY_HELPER));
        assertEquals("wifi", VdSetupFlow.optionIcon(Route.NEED_WIFI));
        assertEquals(CopyVdSetup.VD_OPT_APP_DESC_IN, VdSetupFlow.optionDesc(34));
        assertEquals(CopyVdSetup.VD_OPT_APP_DESC_IN_A12, VdSetupFlow.optionDesc(32));
    }

    @Test public void manualCodeAndPort() {
        assertTrue(VdSetupFlow.validCode("012345"));
        assertFalse(VdSetupFlow.validCode("12345"));
        assertFalse(VdSetupFlow.validCode("1234567"));
        assertFalse(VdSetupFlow.validCode("12a456"));
        assertFalse(VdSetupFlow.validCode(null));
        assertEquals(Integer.valueOf(37099), VdSetupFlow.parsePort("37099"));
        assertNull(VdSetupFlow.parsePort("0"));
        assertNull(VdSetupFlow.parsePort("65536"));
        assertNull(VdSetupFlow.parsePort(""));
        assertNull(VdSetupFlow.parsePort("1a"));
    }

    /** ENG-A 快照 → 界面状态。 */
    @Test public void snapshotAdapter() {
        VdBuiltinSnapshot base = VdBuiltinSnapshot.initial();
        VdBuiltinUi.State s = VdBuiltinUi.from(base, Notif.OK);
        assertFalse(s.paired);
        assertEquals(Pair.NONE, s.pair);
        assertEquals(Helper.IDLE, s.helper);

        s = VdBuiltinUi.from(base.toBuilder().pairing(VdBuiltinSnapshot.Pairing.REVOKED).build(), Notif.OK);
        assertTrue(s.paired);
        assertTrue(s.revoked);
        assertFalse(s.pairOk());
        s = VdBuiltinUi.from(base.toBuilder().pairing(VdBuiltinSnapshot.Pairing.KEY_BAD).build(), Notif.OK);
        assertTrue(s.keyBad);

        s = VdBuiltinUi.from(base.toBuilder().pairing(VdBuiltinSnapshot.Pairing.PAIRED)
                .helper(VdBuiltinSnapshot.Helper.PREPARING, 3, false, false, VdBuiltinSnapshot.FailCause.NONE).build(), Notif.OK);
        assertEquals(Helper.PREPARING, s.helper);
        assertEquals(3, s.attempt);
        s = VdBuiltinUi.from(base.toBuilder().helper(VdBuiltinSnapshot.Helper.PREPARING, 1, true, false, VdBuiltinSnapshot.FailCause.NONE).build(), Notif.OK);
        assertEquals(Helper.CONFIRMING, s.helper);
        s = VdBuiltinUi.from(base.toBuilder().helper(VdBuiltinSnapshot.Helper.FAILED, 0, false, false, VdBuiltinSnapshot.FailCause.STOPPED_AGAIN).build(), Notif.OK);
        assertEquals(Helper.FAILED_STOPPED, s.helper);
        s = VdBuiltinUi.from(base.toBuilder().helper(VdBuiltinSnapshot.Helper.FAILED, 0, false, false, VdBuiltinSnapshot.FailCause.CONNECT_FAILED).build(), Notif.OK);
        assertEquals(Helper.FAILED, s.helper);
        assertTrue(s.connectFailed);

        assertEquals(Pair.ERR_CODE, VdBuiltinUi.pair(VdBuiltinSnapshot.PairSession.ERROR, VdBuiltinSnapshot.PairError.BAD_CODE));
        assertEquals(Pair.ERR_WINDOW, VdBuiltinUi.pair(VdBuiltinSnapshot.PairSession.ERROR, VdBuiltinSnapshot.PairError.NO_WINDOW));
        assertEquals(Pair.ERR_TIMEOUT, VdBuiltinUi.pair(VdBuiltinSnapshot.PairSession.ERROR, VdBuiltinSnapshot.PairError.TIMEOUT));
        // 锁屏：ENG-A 加 SCREEN_LOCKED 之前借 NO_WINDOW + ENG-B 页面变体 locked；锁屏不问端口
        assertEquals(Pair.ERR_LOCKED, VdBuiltinUi.pair(VdBuiltinSnapshot.PairSession.ERROR,
                VdBuiltinSnapshot.PairError.NO_WINDOW, true));
        assertEquals(VdSetupFlow.pairStatus(Pair.ERR_LOCKED), CopyVdSetup.VD_HP_ERR_LOCKED);
        assertTrue(VdSetupFlow.pairReopen(Pair.ERR_LOCKED));
        assertEquals(Pair.ERR_NOWIFI, VdBuiltinUi.pair(VdBuiltinSnapshot.PairSession.ERROR, VdBuiltinSnapshot.PairError.NO_WIFI));
        assertEquals(Pair.ERR_UNKNOWN, VdBuiltinUi.pair(VdBuiltinSnapshot.PairSession.ERROR, VdBuiltinSnapshot.PairError.UNKNOWN));
        assertEquals(Pair.WAITING, VdBuiltinUi.pair(VdBuiltinSnapshot.PairSession.ERROR, VdBuiltinSnapshot.PairError.BAD_FORMAT));
        assertEquals(Pair.NONE, VdBuiltinUi.pair(VdBuiltinSnapshot.PairSession.PAIRED, VdBuiltinSnapshot.PairError.NONE));
        assertEquals(Pair.FOUND, VdBuiltinUi.pair(VdBuiltinSnapshot.PairSession.FOUND, VdBuiltinSnapshot.PairError.NONE));

        // P3 之后手动填码面板出端口框
        s = VdBuiltinUi.from(base.toBuilder().pairSession(VdBuiltinSnapshot.PairSession.ERROR,
                VdBuiltinSnapshot.PairError.NO_WINDOW).build(), Notif.OK);
        assertTrue(s.askPort);
        // P5 回报：没开始成，显示 V46
        s = VdBuiltinUi.from(base.toBuilder().pairSession(VdBuiltinSnapshot.PairSession.ERROR,
                VdBuiltinSnapshot.PairError.NOTIF_OFF).build(), null);
        assertEquals(Pair.NONE, s.pair);
        assertEquals(Notif.OFF, s.notif);
        // 环境字段
        s = VdBuiltinUi.from(base.toBuilder().noWd(true).romBlocked(true).notAllowed(true)
                .notifUsable(VdBuiltinSnapshot.NotifUsable.PERMISSION_DENIED_FOREVER)
                .hotspot(VdBuiltinSnapshot.Tri.ON).build(), null);
        assertTrue(s.noWd);
        assertTrue(s.romBlocked);
        assertTrue(s.notAllowed);
        assertEquals(Notif.PERM_DENIED, s.notif);
        assertEquals(Boolean.TRUE, s.hotspot);
    }

    /** 拼选路输入：Shizuku 确认中不算就绪；无线调试读不到又连不上时当作关着；内置不可用当作 romBlocked。 */
    @Test public void routeInput() {
        VdBuiltinUi.State s = paired().build();
        VdBuiltinUi.Sys good = sys(true, true, Wd.ON);
        assertEquals(Route.LAUNCH, VdRoute.of(VdBuiltinUi.input(34, true, s, good, ShizukuStatus.NOT_RUNNING,
                ShizukuStartWatch.Phase.NONE)));
        assertEquals(Route.READY_SHIZUKU, VdRoute.of(VdBuiltinUi.input(34, true, s, good, ShizukuStatus.READY,
                ShizukuStartWatch.Phase.STABLE)));
        assertEquals(Route.LAUNCH, VdRoute.of(VdBuiltinUi.input(34, true, s, good, ShizukuStatus.READY,
                ShizukuStartWatch.Phase.CONFIRMING)));
        // 在运行但没授权镜投：不弹框，走内置
        assertEquals(Route.LAUNCH, VdRoute.of(VdBuiltinUi.input(34, true, s, good, ShizukuStatus.NEED_PERMISSION,
                ShizukuStartWatch.Phase.NONE)));
        assertEquals(Route.SHIZUKU_LEGACY, VdRoute.of(VdBuiltinUi.input(34, false, s, good, ShizukuStatus.NOT_RUNNING,
                ShizukuStartWatch.Phase.NONE)));
        VdBuiltinUi.State failed = paired().helper(Helper.FAILED).connectFailed(true).build();
        assertEquals(Route.NEED_WIRELESS, VdRoute.of(VdBuiltinUi.input(34, true, failed.toBuilder().autoOn(false).build(),
                sys(true, true, Wd.UNKNOWN), ShizukuStatus.NOT_RUNNING, ShizukuStartWatch.Phase.NONE)));
        assertEquals(Route.LAUNCH_FAILED, VdRoute.of(VdBuiltinUi.input(34, true, failed, good,
                ShizukuStatus.NOT_RUNNING, ShizukuStartWatch.Phase.NONE)));
        assertEquals(Route.PREPARING, VdRoute.of(VdBuiltinUi.input(34, true, paired().helper(Helper.CONFIRMING).build(),
                good, ShizukuStatus.NOT_RUNNING, ShizukuStartWatch.Phase.NONE)));
        assertEquals(Route.READY_HELPER, VdRoute.of(VdBuiltinUi.input(34, true, paired().helper(Helper.READY).build(),
                good, ShizukuStatus.READY, ShizukuStartWatch.Phase.STABLE)));
    }
}
