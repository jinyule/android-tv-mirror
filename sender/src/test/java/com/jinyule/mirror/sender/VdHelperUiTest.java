package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.VdHelperUi.StateCard;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.Result;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.UnpairIssue;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Grant;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Helper;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.NoExpiry;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Pairing;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** 镜投助手设置页的纯函数（IMPL-SPEC §12.10.8、§12.10.9）和本包文案规则（§12.10.12「文案单测」；WP-P1-UI-B）。 */
public class VdHelperUiTest {
    private static VdBuiltinSnapshot.Builder paired() {
        return new VdBuiltinSnapshot.Builder().pairing(Pairing.PAIRED);
    }

    private static VdBuiltinSnapshot helper(VdBuiltinSnapshot.Builder b, Helper h) {
        return b.helper(h, h == Helper.PREPARING ? 1 : 0, false, false, FailCause.NONE).build();
    }

    // ---------------- 状态卡 ----------------

    @Test public void stateCardFollowsRouteOrder() {
        assertEquals(VdHelperUi.StateCard.RUNNING, VdHelperUi.stateCard(helper(paired(), Helper.READY), false));
        // 助手就绪优先于 Shizuku（选路 READY_HELPER 在 READY_SHIZUKU 前面）
        assertEquals(VdHelperUi.StateCard.RUNNING, VdHelperUi.stateCard(helper(paired(), Helper.READY), true));
        assertEquals(VdHelperUi.StateCard.SHIZUKU, VdHelperUi.stateCard(helper(paired(), Helper.IDLE), true));
        assertEquals(VdHelperUi.StateCard.SHIZUKU, VdHelperUi.stateCard(VdBuiltinSnapshot.initial(), true));
        assertEquals(VdHelperUi.StateCard.UNPAIRED, VdHelperUi.stateCard(VdBuiltinSnapshot.initial(), false));
        assertEquals(VdHelperUi.StateCard.REPAIR,
                VdHelperUi.stateCard(helper(paired().pairing(Pairing.REVOKED), Helper.IDLE), false));
        assertEquals(VdHelperUi.StateCard.REPAIR,
                VdHelperUi.stateCard(helper(paired().pairing(Pairing.KEY_BAD), Helper.IDLE), false));
        assertEquals(VdHelperUi.StateCard.PREPARING, VdHelperUi.stateCard(helper(paired(), Helper.PREPARING), false));
        assertEquals(VdHelperUi.StateCard.STOPPED, VdHelperUi.stateCard(helper(paired(), Helper.IDLE), false));
        // 这一轮失败：单独一张卡说原因（检视 m5），按钮同样是「现在准备」
        assertEquals(VdHelperUi.StateCard.FAILED, VdHelperUi.stateCard(helper(paired(), Helper.FAILED), false));
        assertEquals(VdHelperUi.CardAction.PREPARE, VdHelperUi.StateCard.FAILED.action);
        assertEquals(CopyVdHelper.VD_HM_START, VdHelperUi.StateCard.FAILED.button);
    }

    @Test public void stateCardButtons() {
        assertEquals(VdHelperUi.CardAction.PREPARE, VdHelperUi.StateCard.STOPPED.action);
        assertEquals(CopyVdHelper.VD_HM_START, VdHelperUi.StateCard.STOPPED.button);
        assertEquals(VdHelperUi.CardAction.REPAIR, VdHelperUi.StateCard.REPAIR.action);
        assertEquals(VdHelperUi.CardAction.SETUP, VdHelperUi.StateCard.UNPAIRED.action);
        assertNull(VdHelperUi.StateCard.RUNNING.button);
        assertNull(VdHelperUi.StateCard.PREPARING.button);
        assertNull(VdHelperUi.StateCard.PREPARING.sub);
        assertNull(VdHelperUi.StateCard.SHIZUKU.button);
        assertEquals(VdHelperUi.Badge.OK, VdHelperUi.StateCard.RUNNING.badge);
        assertEquals(VdHelperUi.Badge.IDLE, VdHelperUi.StateCard.STOPPED.badge);
        assertEquals(VdHelperUi.Badge.ATTENTION, VdHelperUi.StateCard.REPAIR.badge);
        assertEquals(VdHelperUi.Badge.BUSY, VdHelperUi.StateCard.PREPARING.badge);
    }

    /** 检视 m5：失败原因 → 状态卡副文。 */
    @Test public void failedCardSubFollowsCause() {
        Map<FailCause, String> want = new LinkedHashMap<>();
        want.put(FailCause.NO_WIFI, CopyVdSetup.VD_HR_ROW_WIFI);
        want.put(FailCause.WIRELESS_OFF, CopyVdSetup.VD_HR_ROW_WIRELESS);
        want.put(FailCause.CONNECT_FAILED, CopyVdHelper.VD_HM_FAIL_CONNECT);
        want.put(FailCause.STOPPED_AGAIN, CopyVdHelper.VD_HM_FAIL_STOPPED);
        want.put(FailCause.NO_HANDOFF, CopyVdHelper.VD_HM_FAIL_OTHER);
        want.put(FailCause.OTHER, CopyVdHelper.VD_HM_FAIL_OTHER);
        for (Map.Entry<FailCause, String> e : want.entrySet()) {
            VdBuiltinSnapshot s = paired().helper(Helper.FAILED, 0, false, false, e.getKey()).build();
            assertEquals(e.getKey().name(), e.getValue(), VdHelperUi.cardSub(VdHelperUi.stateCard(s, false), s));
        }
        VdBuiltinSnapshot idle = helper(paired(), Helper.IDLE);
        assertEquals(CopyVdHelper.VD_HM_STATE_STOPPED_SUB, VdHelperUi.cardSub(VdHelperUi.StateCard.STOPPED, idle));
    }

    // ---------------- 开关 ----------------

    /** 检视 m4：按实际授权显示。 */
    @Test public void autoFollowsActualGrant() {
        VdHelperUi.Brand o = VdHelperUi.Brand.OTHER;
        VdHelperUi.Toggle onOk = VdHelperUi.auto(paired().secureSettings(Grant.GRANTED).build(), o);
        assertTrue(onOk.on);
        assertEquals(CopyVdHelper.VD_HM_AUTO_SUB, onOk.sub);
        // 拨关没做成：权限还在 → 显示开，说还没关掉
        VdHelperUi.Toggle revokePending = VdHelperUi.auto(paired().autoPrepare(false).secureSettings(Grant.GRANTED).build(), o);
        assertTrue(revokePending.on);
        assertEquals(CopyVdHelper.VD_HM_AUTO_PENDING_OFF, revokePending.sub);
        // 想开、还没给上 → 显示开，说还没生效
        VdHelperUi.Toggle grantPending = VdHelperUi.auto(paired().secureSettings(Grant.NOT_GRANTED).build(), o);
        assertTrue(grantPending.on);
        assertEquals(CopyVdHelper.VD_HM_AUTO_PENDING_ON, grantPending.sub);
        VdHelperUi.Toggle off = VdHelperUi.auto(paired().autoPrepare(false).secureSettings(Grant.NOT_GRANTED).build(), o);
        assertFalse(off.on);
        assertEquals(CopyVdHelper.VD_HM_AUTO_SUB, off.sub);
    }

    /** 走查 A9（第 25 轮）：拨动后还在处理时不说「再点一次试试」，说正在关 / 正在打开；开关位置照实际授权。 */
    @Test public void autoBusySaysWorking() {
        VdHelperUi.Brand o = VdHelperUi.Brand.OTHER;
        VdBuiltinSnapshot pendingOff = paired().autoPrepare(false).secureSettings(Grant.GRANTED).build();
        VdHelperUi.Toggle busyOff = VdHelperUi.auto(pendingOff, o, false);
        assertTrue(busyOff.on);
        assertEquals(CopyVdHelper.VD_HM_AUTO_WORKING_OFF, busyOff.sub);
        assertFalse(busyOff.sub.contains("再点一次"));
        assertEquals(CopyVdHelper.VD_HM_AUTO_WORKING_ON,
                VdHelperUi.auto(paired().secureSettings(Grant.NOT_GRANTED).build(), o, true).sub);
        // 处理完（不忙）还没关掉，才说再点一次
        assertEquals(CopyVdHelper.VD_HM_AUTO_PENDING_OFF, VdHelperUi.auto(pendingOff, o, null).sub);
        // 被系统拒绝的说明不被盖掉
        assertEquals(CopyVdHelper.VD_HM_AUTO_REFUSED,
                VdHelperUi.auto(paired().secureSettings(Grant.REFUSED).build(), o, true).sub);
    }

    /** 走查 #32 / WALK-final m5（第 25 轮）：Shizuku 入口是问句，不读成「镜投已经在用 Shizuku」；V58 没装时也看，标题不说已经在用。 */
    @Test public void shizukuEntryIsAQuestion() {
        assertTrue(CopyVdHelper.VD_HM_SHIZUKU.endsWith("？"));
        assertTrue(CopyVdHelper.VD_HZ_LINK.endsWith("？"));
        assertTrue(CopyVdSetup.VD_HP_HELP_SHIZUKU.startsWith("**已经在用 Shizuku？**"));
        assertFalse(CopyVdHelper.VD_HZ_TITLE.contains("已经在用"));
    }

    /** 检视 m4：拨完以后显示的已经是想要的，就不报「没改成」。 */
    @Test public void autoSnackOnlyWhenDisplayDiffers() {
        Result nr = Result.NOT_READY;
        VdHelperUi.Toggle on = new VdHelperUi.Toggle(true, true, CopyVdHelper.VD_HM_AUTO_PENDING_OFF, null);
        VdHelperUi.Toggle off = new VdHelperUi.Toggle(false, true, CopyVdHelper.VD_HM_AUTO_SUB, null);
        assertEquals(CopyVdHelper.VD_HC_FAIL, VdHelperUi.autoSnack(nr, false, on));
        assertNull(VdHelperUi.autoSnack(nr, false, off));
        assertNull(VdHelperUi.autoSnack(nr, true, on));
        assertNull(VdHelperUi.autoSnack(Result.OK, true, on));
    }

    @Test public void autoDefaultsOnAndCanBeOff() {
        VdHelperUi.Toggle t = VdHelperUi.auto(VdBuiltinSnapshot.initial(), VdHelperUi.Brand.OTHER);
        assertTrue("Q1：默认开", t.on);
        assertTrue(t.enabled);
        assertEquals(CopyVdHelper.VD_HM_AUTO_SUB, t.sub);
        assertNull(t.hint);
        assertFalse(VdHelperUi.auto(paired().autoPrepare(false).build(), VdHelperUi.Brand.OTHER).on);
    }

    @Test public void autoRefusedIsLockedWithBrandHint() {
        VdBuiltinSnapshot s = paired().secureSettings(Grant.REFUSED).build();
        VdHelperUi.Toggle x = VdHelperUi.auto(s, VdHelperUi.Brand.XIAOMI);
        assertFalse(x.on);
        assertFalse(x.enabled);
        assertEquals(CopyVdHelper.VD_HM_AUTO_REFUSED, x.sub);
        assertEquals(CopyVdHelper.VD_HM_AUTO_HINT_XIAOMI, x.hint);
        assertEquals(CopyVdHelper.VD_HM_AUTO_HINT_OPPO, VdHelperUi.auto(s, VdHelperUi.Brand.OPPO).hint);
        assertNull(VdHelperUi.auto(s, VdHelperUi.Brand.OTHER).hint);
    }

    @Test public void brands() {
        assertEquals(VdHelperUi.Brand.XIAOMI, VdHelperUi.brand("Xiaomi"));
        assertEquals(VdHelperUi.Brand.XIAOMI, VdHelperUi.brand("Redmi"));
        assertEquals(VdHelperUi.Brand.OPPO, VdHelperUi.brand("OPPO"));
        assertEquals(VdHelperUi.Brand.OPPO, VdHelperUi.brand("OnePlus"));
        assertEquals(VdHelperUi.Brand.OPPO, VdHelperUi.brand("realme"));
        assertEquals(VdHelperUi.Brand.OTHER, VdHelperUi.brand("vivo"));
        assertEquals(VdHelperUi.Brand.OTHER, VdHelperUi.brand(null));
    }

    /** §12.10.8「显示的状态以系统实际值为准」三行 + 没读到过；POC 修订 2：不是镜投改的说「系统里已设置」。 */
    @Test public void expireFollowsSystemValue() {
        VdHelperUi.Toggle off = VdHelperUi.expire(paired().noExpiry(NoExpiry.OFF, 1).build());
        assertFalse(off.on);
        assertEquals(CopyVdHelper.VD_HM_EXPIRE_SUB_OFF, off.sub);
        VdHelperUi.Toggle unknown = VdHelperUi.expire(paired().build());
        assertFalse(unknown.on);
        assertEquals(CopyVdHelper.VD_HM_EXPIRE_UNKNOWN, unknown.sub);
        VdHelperUi.Toggle ours = VdHelperUi.expire(paired().noExpiry(NoExpiry.ON_BY_MIRROR, 1).build());
        assertTrue(ours.on);
        assertEquals(CopyVdHelper.VD_HM_EXPIRE_SUB_ON, ours.sub);
        VdHelperUi.Toggle system = VdHelperUi.expire(paired().noExpiry(NoExpiry.ON_BY_SYSTEM, 1).build());
        assertTrue(system.on);
        assertEquals(CopyVdHelper.VD_HM_EXPIRE_SUB_SYSTEM, system.sub);
        assertTrue(system.sub.startsWith("系统里已设置"));
    }

    @Test public void rowsVisibility() {
        VdBuiltinSnapshot none = VdBuiltinSnapshot.initial();
        assertFalse(VdHelperUi.expireVisible(none));
        assertTrue(VdHelperUi.expireVisible(none.toBuilder().noExpiry(NoExpiry.ON_BY_SYSTEM, 1).build()));
        assertTrue(VdHelperUi.expireVisible(paired().build()));
        assertFalse(VdHelperUi.unpairVisible(none));
        assertTrue(VdHelperUi.unpairVisible(paired().pairing(Pairing.REVOKED).build()));
        assertTrue(VdHelperUi.unpairVisible(paired().pairing(Pairing.KEY_BAD).build()));
        assertEquals(CopyVdHelper.VD_HM_STOP, VdHelperUi.stopLabel(StateCard.RUNNING, false));
        assertNull(VdHelperUi.stopLabel(StateCard.PREPARING, false));
        assertNull(VdHelperUi.stopLabel(StateCard.STOPPED, false));
    }

    @Test public void stopResultOverridesOnlyTheOldReadyOrDetachedCard() {
        for (StateCard previous : new StateCard[]{StateCard.RUNNING, StateCard.STOPPED}) {
            assertEquals(StateCard.STOPPING, VdHelperUi.stopCard(previous, null));
            assertEquals(StateCard.STOP_UNKNOWN, VdHelperUi.stopCard(previous, Result.PARTIAL));
            assertEquals(StateCard.STOPPED, VdHelperUi.stopCard(previous, Result.OK));
        }
        assertEquals(StateCard.RUNNING, VdHelperUi.stopCard(StateCard.RUNNING, Result.FAILED));
        assertEquals(StateCard.STOP_FAILED, VdHelperUi.stopCard(StateCard.STOPPED, Result.FAILED));
        for (StateCard other : new StateCard[]{StateCard.UNPAIRED, StateCard.REPAIR, StateCard.SHIZUKU,
                StateCard.PREPARING, StateCard.FAILED}) {
            assertEquals(other, VdHelperUi.stopCard(other, Result.PARTIAL));
        }
        assertNull(VdHelperUi.stopLabel(StateCard.STOPPING, true));
        assertNull(VdHelperUi.stopLabel(StateCard.STOP_UNKNOWN, false));
        assertEquals(CopyVdHelper.VD_HM_STOP_RETRY, VdHelperUi.stopLabel(StateCard.STOP_UNKNOWN, true));
    }

    @Test public void entryOnlyOnAndroid12AndNotBlocked() {
        assertFalse(VdHelperUi.entryVisible(30, false));
        assertTrue(VdHelperUi.entryVisible(31, false));
        assertTrue(VdHelperUi.entryVisible(36, false));
        assertFalse(VdHelperUi.entryVisible(34, true));
    }

    // ---------------- 停止、同意、解除配对 ----------------

    @Test public void stopAsksOnlyWhileCastingSingle() {
        assertFalse(VdHelperUi.stopNeedsConfirm(null));
        assertTrue(VdHelperUi.stopNeedsConfirm("哔哩哔哩"));
        assertEquals("正在单独投「哔哩哔哩」，停止后这次投屏会结束。", VdHelperUi.stopAskBody("哔哩哔哩"));
    }

    @Test public void consentButtonNeedsCheck() {
        assertFalse("默认不勾时不可点", VdHelperUi.consentOkEnabled(false, false));
        assertTrue(VdHelperUi.consentOkEnabled(true, false));
        assertFalse("设置中不可再点", VdHelperUi.consentOkEnabled(true, true));
        assertTrue(VdHelperUi.consentAlreadySet(paired().noExpiry(NoExpiry.ON_BY_SYSTEM, 1).build()));
        assertFalse(VdHelperUi.consentAlreadySet(paired().noExpiry(NoExpiry.OFF, 1).build()));
        assertTrue(VdHelperUi.consentNeedsPrepare(helper(paired(), Helper.IDLE)));
        assertFalse(VdHelperUi.consentNeedsPrepare(helper(paired(), Helper.READY)));
    }

    @Test public void snacks() {
        assertEquals(CopyVdHelper.VD_HC_SNACK_ON, VdHelperUi.expirySnack(true, Result.OK));
        assertEquals(CopyVdHelper.VD_HC_SNACK_OFF, VdHelperUi.expirySnack(false, Result.OK));
        assertEquals(CopyVdHelper.VD_HC_FAIL, VdHelperUi.expirySnack(true, Result.NOT_READY));
        assertEquals(CopyVdHelper.VD_HC_UNVERIFIED, VdHelperUi.expirySnack(false, Result.FAILED));
        assertNull(VdHelperUi.autoSnack(Result.OK));
        assertNull("拒绝的说明在开关副文里", VdHelperUi.autoSnack(Result.REFUSED));
        assertEquals(CopyVdHelper.VD_HC_FAIL, VdHelperUi.autoSnack(Result.NOT_READY));
        assertEquals(CopyVdHelper.VD_HM_UNPAIR_SNACK, VdHelperUi.unpairSnack(Result.OK));
        assertEquals(CopyVdHelper.VD_HM_UNPAIR_PARTIAL, VdHelperUi.unpairSnack(Result.PARTIAL));
        assertEquals(CopyVdHelper.VD_HM_UNPAIR_PARTIAL, VdHelperUi.unpairSnack(Result.NOT_READY));
        assertFalse(VdHelperUi.unpairSnack(Result.PARTIAL).contains("已删掉"));
    }

    @Test public void unconfirmedLocalClearDoesNotClaimDeletion() {
        String text = VdHelperUi.unpairSnack(java.util.EnumSet.of(UnpairIssue.LOCAL_UNKNOWN, UnpairIssue.STORAGE));
        assertTrue(text.startsWith(CopyVdHelper.VD_HM_UNPAIR_LOCAL_UNKNOWN));
        assertTrue(text.contains(CopyVdHelper.VD_HM_UNPAIR_STORAGE));
        assertFalse(text.contains("已删掉"));
        assertFalse(VdHelperUi.unpairSnack(java.util.EnumSet.of(UnpairIssue.STORAGE)).contains("已删掉"));
        assertTrue(VdHelperUi.unpairSnack(java.util.EnumSet.of(UnpairIssue.EXPIRY))
                .startsWith(CopyVdHelper.VD_HM_UNPAIR_CLEARED));
    }

    // ---------------- V59 结果卡 ----------------

    @Test public void helperLostCardIsV59() {
        Target tv = Target.of("示例电视", "192.0.2.40", 27183);
        SessionUi.Card c = SessionUi.resultCard(EndReason.vdLost(tv, 0, true), 1080, 0, 34);
        assertNotNull(c);
        assertEquals(Copy.VD_END_LOST_EB, c.eyebrow);
        assertEquals("后台投屏服务停止了", c.eyebrow);
        assertEquals(CopyVdHelper.VD_HR_END_TITLE, c.title);
        assertEquals(CopyVdHelper.VD_HR_END_BODY, c.body);
        assertEquals(2, c.buttons.size());
        assertEquals(CopyVdHelper.VD_HR_END_ACT, c.buttons.get(0).label);
        assertEquals(SessionUi.CardAction.VD_HELPER_PREPARE, c.buttons.get(0).action);
        assertEquals(SessionUi.CardAction.VD_USE_SCREEN, c.buttons.get(1).action);
        // 经 Shizuku 的仍是 V24
        SessionUi.Card v24 = SessionUi.resultCard(EndReason.vdLost(tv, 0, false), 1080, 0, 34);
        assertEquals(Copy.VD_END_LOST_TITLE, v24.title);
        assertEquals(SessionUi.CardAction.VD_REACTIVATE, v24.buttons.get(0).action);
        assertEquals(EndReason.Kind.VD_LOST, EndReason.vdLost(tv, 0, true).kind);
        // 结果通知也说具体是谁停了
        assertEquals(CopyVdHelper.VD_HR_END_TITLE, SessionUi.resultNotification(EndReason.vdLost(tv, 0, true))[1]);
    }

    // ---------------- 夹具 ----------------

    @Test public void fixturesOnlyInDebugAndOnlyOurStates() {
        int debug = android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE;
        assertNull(VdHelperFixture.of(0, "V55", null));
        assertNull(VdHelperFixture.of(debug, "V53", null));
        assertNull(VdHelperFixture.of(debug, null, null));
        VdHelperFixture f = VdHelperFixture.of(debug, "v55", " Stopped ");
        assertNotNull(f);
        assertEquals("stopped", f.reason);
        assertEquals("V55:stopped", f.key());
        assertEquals(f.key(), VdHelperFixture.fromKey(debug, f.key()).key());
        assertEquals("V61", VdHelperFixture.fromKey(debug, "V61").key());
        assertEquals(TestExtras.VdCase.V17, VdHelperFixture.of(debug, "V56", null).base());
        assertEquals(TestExtras.VdCase.V24, VdHelperFixture.of(debug, "V59", null).base());
        assertEquals(TestExtras.VdCase.V03, VdHelperFixture.of(debug, "V54", null).base());
        assertEquals(VdHelperFixture.Notif.QUIET, VdHelperFixture.of(debug, "V60", null).notif());
        assertEquals(VdHelperFixture.Notif.CODE, VdHelperFixture.of(debug, "V60", "code").notif());
        assertEquals(VdHelperFixture.Notif.QR_RETRY, VdHelperFixture.of(debug, "V60", "qr_retry").notif());
        assertEquals(VdHelperFixture.Notif.QR_HIJACK, VdHelperFixture.of(debug, "V60", "qr_hijack").notif());
    }

    /** 每个 V55 变体落到对应的状态卡 / 开关。 */
    @Test public void manageFixtureVariants() {
        int debug = android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE;
        Map<String, VdHelperUi.StateCard> cards = new LinkedHashMap<>();
        cards.put("", VdHelperUi.StateCard.RUNNING);
        cards.put("stopped", VdHelperUi.StateCard.STOPPED);
        cards.put("unpaired", VdHelperUi.StateCard.UNPAIRED);
        cards.put("repair", VdHelperUi.StateCard.REPAIR);
        cards.put("shizuku", VdHelperUi.StateCard.SHIZUKU);
        cards.put("preparing", VdHelperUi.StateCard.PREPARING);
        cards.put("refused", VdHelperUi.StateCard.RUNNING);
        cards.put("failed", VdHelperUi.StateCard.FAILED);
        cards.put("revoke-pending", VdHelperUi.StateCard.RUNNING);
        cards.put("grant-pending", VdHelperUi.StateCard.STOPPED);
        for (Map.Entry<String, VdHelperUi.StateCard> e : cards.entrySet()) {
            VdHelperFixture f = VdHelperFixture.of(debug, "V55", e.getKey());
            assertEquals(e.getKey(), e.getValue(), VdHelperUi.stateCard(f.state(), f.shizukuReady()));
        }
        VdHelperFixture refused = VdHelperFixture.of(debug, "V55", "refused");
        assertFalse(VdHelperUi.auto(refused.state(), refused.brand()).enabled);
        assertNotNull(VdHelperUi.auto(refused.state(), refused.brand()).hint);
        assertTrue(VdHelperFixture.of(debug, "V54", "checked").consentChecked());
        assertFalse(VdHelperFixture.of(debug, "V54", null).consentChecked());
        assertTrue(VdHelperFixture.of(debug, "V54", "working").consentWorking());
        assertTrue(VdHelperFixture.of(debug, "V56", null).state().inCast);
    }

    // ---------------- 文案规则（§12.10.12「文案单测」；合并时 UI-A 统一成扫多个类） ----------------

    private static Map<String, String> copy() throws IllegalAccessException {
        Map<String, String> out = new LinkedHashMap<>();
        for (Field f : CopyVdHelper.class.getDeclaredFields()) {
            if (f.getType() != String.class || !Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            out.put(f.getName(), (String) f.get(null));
        }
        return out;
    }

    /** 不出现电脑、adb（VD_HC_COST 是唯一例外：讲的是代价，Q9）；也不出现 shell、Binder、端口。 */
    @Test public void noComputerNoJargon() throws IllegalAccessException {
        for (Map.Entry<String, String> e : copy().entrySet()) {
            String v = e.getValue().toLowerCase(Locale.ROOT);
            if (!e.getKey().equals("VD_HC_COST")) assertFalse(e.getKey(), v.contains("电脑"));
            assertFalse(e.getKey(), v.contains("adb"));
            assertFalse(e.getKey(), v.contains("shell"));
            assertFalse(e.getKey(), v.contains("binder"));
            assertFalse(e.getKey(), v.contains("端口"));
        }
        assertTrue(CopyVdHelper.VD_HC_COST.contains("电脑"));
    }

    /** V59 是内置路径的结果卡，不提 Shizuku（VD_HR_* 规则）；只有 Shizuku 相关的几条可以提。 */
    @Test public void shizukuOnlyWhereItBelongs() throws IllegalAccessException {
        for (Map.Entry<String, String> e : copy().entrySet()) {
            String k = e.getKey();
            boolean allowed = k.startsWith("VD_HZ") || k.startsWith("VD_HM_SHIZUKU") || k.startsWith("VD_HM_STATE_SHIZUKU");
            if (!allowed) assertFalse(k, e.getValue().contains("Shizuku"));
        }
    }

    /** 全角标点、Wi‑Fi 用不断行连字符、没有隐形断行字符、加粗标记成对。 */
    @Test public void typography() throws IllegalAccessException {
        for (Map.Entry<String, String> e : copy().entrySet()) {
            String v = e.getValue();
            assertFalse(e.getKey() + " 用 Wi‑Fi（U+2011）", v.contains("Wi-Fi"));
            for (char c : new char[] {'\u200B', '\u2060', '\u200C', '\u200D', '\uFEFF', '\u00AD'}) {
                assertTrue(e.getKey(), v.indexOf(c) < 0);
            }
            assertFalse(e.getKey() + " 半角逗号", v.matches(".*[\\u4e00-\\u9fff],.*"));
            assertFalse(e.getKey() + " 半角句号", v.matches(".*[\\u4e00-\\u9fff]\\.(\\s|$).*"));
            int marks = v.split("\\*\\*", -1).length - 1;
            assertEquals(e.getKey() + " 加粗标记成对", 0, marks % 2);
        }
        assertTrue(CopyVdHelper.VD_HR_END_BODY.contains("Wi\u2011Fi"));
    }

    /** 协调者裁定：系统列表里那一条叫 jingtou@型号，文案让用户找「名字以 jingtou 开头的那一条」。 */
    @Test public void pairedDeviceNameIsJingtou() {
        assertTrue(CopyVdHelper.VD_HM_UNPAIR_BODY2.contains("名字以 jingtou 开头的那一条"));
        assertTrue(CopyVdHelper.VD_HX_OFF.contains("名字以 jingtou 开头的那一条"));
        assertFalse(CopyVdHelper.VD_HX_OFF.contains("删掉「镜投」"));
    }

    /**
     * 协调者裁定（V61）：助手会做的事全部列出——虚拟屏和声音、自动准备的两项授权、同意后才改授权超时；
     * 「怎么关掉」按实际行为写：关掉无线调试以后起不来，正在运行的不一定跟着停（看 USB 调试开没开），要停就点停止或重启手机。
     */
    @Test public void privacyListsEverythingAndTellsTruthAboutOff() {
        String does = CopyVdHelper.VD_HX_DOES;
        assertTrue(does.contains("开后台屏幕"));
        assertTrue(does.contains("声音转到电视"));
        assertTrue(does.contains("点按"));
        assertTrue(does.contains("「重启后自动准备」"));
        assertTrue(does.contains("「修改安全设置」的权限"));
        assertTrue(does.contains("省电白名单"));
        assertTrue(does.contains("只有你同意了「不让配对过期」"));
        assertTrue(does.contains("「授权超时」"));
        assertFalse("不再说「两件小事」", CopyVdHelper.VD_HX_SAFE.contains("两件"));
        assertFalse(CopyVdHelper.VD_HX_SAFE.contains("四件"));
        String off = CopyVdHelper.VD_HX_OFF;
        assertTrue(off.contains("重启手机也会停"));
        // 检视 M6：开着「重启后自动准备」时开机会再启动；以后不用 = 关掉这一项或解除配对
        assertTrue(off.contains("开着「重启后自动准备」时，手机重启或镜投更新后它会自己再启动"));
        assertTrue(off.contains("就关掉这一项"));
        assertTrue(off.contains("以后不再用，就点「解除配对」"));
        assertFalse("关掉无线调试不一定能停，也可能被镜投自己再打开，不当成关掉的办法", off.contains("关掉「无线调试」"));
        assertTrue(off.contains("再也启动不了它"));
        assertTrue(CopyVdHelper.VD_HM_STOP_SUB.contains("开着「重启后自动准备」时，手机重启后也会"));
        assertTrue("V59 原因不武断", CopyVdHelper.VD_HR_END_BODY.startsWith("可能是"));
        assertTrue(CopyVdHelper.VD_HR_END_BODY.contains("开发者选项"));
    }

    /** 占位格式和 Copy.f 一致。 */
    @Test public void placeholders() throws IllegalAccessException {
        for (Map.Entry<String, String> e : copy().entrySet()) {
            String v = e.getValue();
            assertFalse(e.getKey() + " 用 %1$s 不用 {app}", v.contains("{app}"));
            if (v.contains("%")) assertEquals(String.format(Locale.ROOT, v, "X"), Copy.f(v, "X"));
        }
    }
}
