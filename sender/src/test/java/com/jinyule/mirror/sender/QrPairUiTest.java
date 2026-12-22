package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.VdBuiltinUi.Pair;
import com.jinyule.mirror.sender.VdSetupFlow.PairVariant;
import com.jinyule.mirror.sender.VdSetupFlow.QrAct;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairError;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairMode;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairSession;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/** 第 3 步二维码版的纯逻辑（DESIGN-qr-pairing §2.1、§3.2、§5.1、§5.3；Q3）。 */
public class QrPairUiTest {

    // ---------------- §2.1 选哪一版 ----------------

    @Test public void variantFollowsSessionThenChoiceThenTvs() {
        // 会话开着 / 有结果：跟着会话的模式，不中途换
        assertEquals(PairVariant.QR, VdSetupFlow.pairVariant(Pair.QR_WAITING, true, false));
        assertEquals(PairVariant.QR, VdSetupFlow.pairVariant(Pair.ERR_QR_TVOFF, false, false));
        assertEquals(PairVariant.CODE, VdSetupFlow.pairVariant(Pair.WAITING, false, true));
        assertEquals(PairVariant.CODE, VdSetupFlow.pairVariant(Pair.ERR_TIMEOUT, false, true));
        // 没有会话：点过「用配对码」→ 配对码版（有电视时带「扫二维码更快」）
        assertEquals(PairVariant.CODE_QR_BACK, VdSetupFlow.pairVariant(Pair.NONE, true, true));
        assertEquals(PairVariant.CODE_QR_NONE, VdSetupFlow.pairVariant(Pair.NONE, true, false));
        // 有能显示二维码的电视 → 二维码版；没有 → 配对码版 + 「没找到… · 找电视」（用户 12-19 拍板 Q4-A）
        assertEquals(PairVariant.QR, VdSetupFlow.pairVariant(Pair.NONE, false, true));
        assertEquals(PairVariant.CODE_QR_NONE, VdSetupFlow.pairVariant(Pair.NONE, false, false));
        assertEquals(CopyVdSetup.VD_HQ3_TITLE, VdSetupFlow.pairTitle(PairVariant.QR));
        assertEquals(CopyVdSetup.VD_HS3_TITLE, VdSetupFlow.pairTitle(PairVariant.CODE_QR_NONE));
        assertEquals("约 30 秒", VdSetupFlow.pairTime(PairVariant.QR));
    }

    @Test public void pairClassification() {
        for (Pair p : Pair.values()) {
            boolean qrLive = p == Pair.TV_PENDING || p == Pair.QR_WAITING || p == Pair.QR_WORKING;
            if (qrLive) {
                assertTrue(p.name(), p.live() && p.qr() && !p.error());
            }
            if (p.name().startsWith("ERR_QR_")) assertTrue(p.name(), p.qr() && p.error() && !p.live());
            if (!p.name().contains("QR") && p != Pair.TV_PENDING) assertFalse(p.name(), p.qr());
        }
        assertTrue(Pair.ERR_QR_TVOFF.tvUnusable() && Pair.ERR_QR_TVOLD.tvUnusable() && Pair.ERR_QR_TVBUSY.tvUnusable());
        assertFalse(Pair.ERR_QR_TIMEOUT.tvUnusable());
    }

    @Test public void pickTv() {
        List<VdBuiltinUi.QrTv> two = Arrays.asList(TestExtras.QR_TV, TestExtras.QR_TV2);
        assertNull(VdSetupFlow.pickQrTv(Collections.emptyList(), null));
        assertEquals(TestExtras.QR_TV, VdSetupFlow.pickQrTv(two, null));
        assertEquals(TestExtras.QR_TV2, VdSetupFlow.pickQrTv(two, TestExtras.QR_TV2.key()));
        // 只有一台时可以安全退回它；多台且选择失效时必须让用户明确选择，不能静默发到另一台
        assertEquals(TestExtras.QR_TV, VdSetupFlow.pickQrTv(Collections.singletonList(TestExtras.QR_TV),
                TestExtras.QR_TV2.key()));
        assertNull(VdSetupFlow.pickQrTv(two, "missing"));
    }

    // ---------------- §3.2 状态行、按钮、链接 ----------------

    @Test public void countdownRoundsUp() {
        assertEquals("5:00", VdSetupFlow.countdown(com.jinyule.mirror.proto.Protocol.PAIR_QR_TTL_MS));
        assertEquals("2:41", VdSetupFlow.countdown(161_000));
        assertEquals("2:41", VdSetupFlow.countdown(160_001));
        assertEquals("0:01", VdSetupFlow.countdown(400));
        assertEquals("0:00", VdSetupFlow.countdown(0));
        assertEquals("0:00", VdSetupFlow.countdown(-5_000));
    }

    @Test public void statusTexts() {
        assertEquals("正在让「示例电视」显示二维码…", VdSetupFlow.qrStatus(Pair.TV_PENDING, "示例电视", "5:00"));
        assertTrue(VdSetupFlow.qrStatus(Pair.QR_WAITING, "示例电视", "4:59").startsWith("「示例电视」上已经显示二维码，还剩 4:59。"));
        assertEquals(CopyVdSetup.VD_HQ_WORKING, VdSetupFlow.qrStatus(Pair.QR_WORKING, "示例电视", ""));
        assertTrue(VdSetupFlow.qrStatus(Pair.ERR_QR_TVOFF, "示例电视", "").startsWith("连不上「示例电视」"));
        assertNull(VdSetupFlow.qrStatus(Pair.NONE, "示例电视", ""));
        assertTrue(VdSetupFlow.qrStatus(Pair.ERR_QR_TIMEOUT, null, "").startsWith("5 分钟没扫"));
        assertEquals(VdSetupFlow.Mark.SPIN, VdSetupFlow.qrMark(Pair.TV_PENDING));
        assertEquals(VdSetupFlow.Mark.BELL, VdSetupFlow.qrMark(Pair.QR_WAITING));
        assertEquals(VdSetupFlow.Mark.SPIN, VdSetupFlow.qrMark(Pair.QR_WORKING));
        assertEquals(VdSetupFlow.Mark.ERROR, VdSetupFlow.qrMark(Pair.ERR_QR_HIJACK));
    }

    /** 主次规则：问题出在这次扫码 → 主按钮「再显示一次」；出在电视用不了 → 主按钮「用配对码配对」。 */
    @Test public void buttonsAndLinks() {
        assertEquals(QrAct.START, VdSetupFlow.qrButton(Pair.NONE));
        assertEquals(CopyVdSetup.VD_HQ_BTN, VdSetupFlow.qrButtonLabel(Pair.NONE));
        assertEquals(QrAct.CODE_PAGE, VdSetupFlow.qrLink(Pair.NONE));
        assertEquals(CopyVdSetup.VD_HQ_TOCODE, VdSetupFlow.qrLinkLabel(Pair.NONE));
        assertNull(VdSetupFlow.qrButtonLabel(Pair.TV_PENDING));
        assertEquals(QrAct.TO_CODE, VdSetupFlow.qrLink(Pair.TV_PENDING));
        assertEquals(QrAct.REOPEN, VdSetupFlow.qrButton(Pair.QR_WAITING));
        assertEquals(CopyVdSetup.VD_HQ_STOP, VdSetupFlow.qrLinkLabel(Pair.QR_WAITING));
        assertEquals(QrAct.TO_CODE, VdSetupFlow.qrLink(Pair.QR_WAITING));
        assertNull(VdSetupFlow.qrButtonLabel(Pair.QR_WORKING));
        assertNull(VdSetupFlow.qrLinkLabel(Pair.QR_WORKING));
        for (Pair p : new Pair[] {Pair.ERR_QR_TIMEOUT, Pair.ERR_QR_FAILED, Pair.ERR_QR_HIJACK, Pair.ERR_QR_TVCLOSED,
                Pair.ERR_QR_NOWIFI}) {
            assertEquals(p.name(), CopyVdSetup.VD_HQ_AGAIN, VdSetupFlow.qrButtonLabel(p));
            assertEquals(p.name(), CopyVdSetup.VD_HQ_TOCODE_LINK, VdSetupFlow.qrLinkLabel(p));
            assertEquals(QrAct.TO_CODE, VdSetupFlow.qrLink(p));
        }
        for (Pair p : new Pair[] {Pair.ERR_QR_TVOFF, Pair.ERR_QR_TVOLD, Pair.ERR_QR_TVBUSY}) {
            assertEquals(p.name(), CopyVdSetup.VD_HQ_TOCODE_BTN, VdSetupFlow.qrButtonLabel(p));
            assertEquals(QrAct.TO_CODE, VdSetupFlow.qrButton(p));
        }
        assertEquals(CopyVdSetup.VD_HQ_RETRY, VdSetupFlow.qrLinkLabel(Pair.ERR_QR_TVOFF));
        assertEquals(CopyVdSetup.VD_HQ_RETRY, VdSetupFlow.qrLinkLabel(Pair.ERR_QR_TVBUSY));
        assertNull(VdSetupFlow.qrLinkLabel(Pair.ERR_QR_TVOLD));
        assertTrue(VdSetupFlow.qrNeedsWifi(QrAct.START) && VdSetupFlow.qrNeedsWifi(QrAct.TO_CODE));
        assertFalse(VdSetupFlow.qrNeedsWifi(QrAct.REOPEN));
    }

    /** V64 提醒：陌生码比锁屏要紧；只在等扫码时有。 */
    @Test public void waitingWarnings() {
        VdBuiltinUi.Builder b = new VdBuiltinUi.Builder().pair(Pair.QR_WAITING);
        assertNull(VdSetupFlow.qrWarn(b.build(), "iQOO 12"));
        assertEquals(CopyVdSetup.VD_HQ_WARN_LOCKED, VdSetupFlow.qrWarn(b.qrLocked(true).build(), "iQOO 12"));
        assertTrue(VdSetupFlow.qrWarn(b.qrForeign(true).build(), "iQOO 12").contains("来自「iQOO 12」"));
        assertNull(VdSetupFlow.qrWarn(b.pair(Pair.QR_WORKING).build(), "iQOO 12"));
    }

    /** 「遇到问题？」：出错、锁屏、陌生码、点了 3 次还没配好时自动展开；用户点过以用户为准。 */
    @Test public void helpExpands() {
        VdBuiltinUi.Builder b = new VdBuiltinUi.Builder().pair(Pair.QR_WAITING);
        assertFalse(VdSetupFlow.qrHelpExpanded(b.build(), null));
        assertFalse(VdSetupFlow.qrHelpExpanded(b.qrKicks(2).build(), null));
        assertTrue(VdSetupFlow.qrHelpExpanded(b.qrKicks(3).build(), null));
        assertTrue(VdSetupFlow.qrStuck(b.build()));
        assertFalse(VdSetupFlow.qrHelpExpanded(b.build(), false));
        assertTrue(VdSetupFlow.qrHelpExpanded(new VdBuiltinUi.Builder().pair(Pair.QR_WAITING).qrLocked(true).build(), null));
        assertTrue(VdSetupFlow.qrHelpExpanded(new VdBuiltinUi.Builder().pair(Pair.ERR_QR_TVCLOSED).build(), null));
        // 二维码版不提醒「通知不弹横幅」（N11 本来就静静放进通知栏）
        assertFalse(VdSetupFlow.qrHelpExpanded(new VdBuiltinUi.Builder().notif(VdBuiltinUi.Notif.LOW).build(), null));
        assertTrue(VdSetupFlow.qrHelpExpanded(new VdBuiltinUi.Builder().notif(VdBuiltinUi.Notif.OFF).build(), null));
        assertNull(VdSetupFlow.notifText(VdBuiltinUi.Notif.LOW, true));
        assertEquals(CopyVdSetup.VD_HQ_NOTIF_PERM, VdSetupFlow.notifText(VdBuiltinUi.Notif.PERM_DENIED, true));
        assertEquals(CopyVdSetup.VD_HP_NOTIF_LOW, VdSetupFlow.notifText(VdBuiltinUi.Notif.LOW, false));
    }

    // ---------------- 引擎快照 → 界面（§5.1、§5.3；C2 接口）----------------

    private static VdBuiltinUi.State ui(PairSession session, PairError error) {
        VdBuiltinSnapshot snap = new VdBuiltinSnapshot.Builder().pairMode(PairMode.QR).pairSession(session, error)
                .qr("示例电视", 123_456L, 2, true, true, true).build();
        return VdBuiltinUi.from(snap, VdBuiltinUi.Notif.OK);
    }

    @Test public void snapshotMapsToQrStates() {
        assertEquals(Pair.TV_PENDING, ui(PairSession.TV_PENDING, PairError.NONE).pair);
        assertEquals(Pair.QR_WAITING, ui(PairSession.WAITING, PairError.NONE).pair);
        assertEquals(Pair.QR_WORKING, ui(PairSession.WORKING, PairError.NONE).pair);
        assertEquals(Pair.ERR_QR_TIMEOUT, ui(PairSession.ERROR, PairError.TIMEOUT).pair);
        assertEquals(Pair.ERR_QR_NOWIFI, ui(PairSession.ERROR, PairError.NO_WIFI).pair);
        assertEquals(Pair.ERR_QR_TVOFF, ui(PairSession.ERROR, PairError.QR_TV_UNREACHABLE).pair);
        assertEquals(Pair.ERR_QR_TVOLD, ui(PairSession.ERROR, PairError.QR_TV_UNSUPPORTED).pair);
        assertEquals(Pair.ERR_QR_TVBUSY, ui(PairSession.ERROR, PairError.QR_TV_BUSY).pair);
        assertEquals(Pair.ERR_QR_TVCLOSED, ui(PairSession.ERROR, PairError.QR_TV_CLOSED).pair);
        assertEquals(Pair.ERR_QR_FAILED, ui(PairSession.ERROR, PairError.QR_FAILED).pair);
        assertEquals(Pair.ERR_QR_HIJACK, ui(PairSession.ERROR, PairError.QR_HIJACK).pair);
        assertEquals(Pair.ERR_QR_FAILED, ui(PairSession.ERROR, PairError.UNKNOWN).pair);
        assertEquals(Pair.NONE, ui(PairSession.ERROR, PairError.NOTIF_PERMISSION).pair);
        assertEquals(Pair.NONE, ui(PairSession.NONE, PairError.NONE).pair);
        VdBuiltinUi.State s = ui(PairSession.WAITING, PairError.NONE);
        assertEquals("示例电视", s.qrTv);
        assertEquals(123_456L, s.qrDeadline);
        assertEquals(2, s.qrKicks);
        assertTrue(s.qrLocked && s.qrForeign);
        assertFalse(s.justPaired);
        // 配对码模式不受影响；二维码字段不带过去
        VdBuiltinUi.State code = VdBuiltinUi.from(new VdBuiltinSnapshot.Builder().pairMode(PairMode.CODE)
                .pairSession(PairSession.WAITING, PairError.NONE).qr("示例电视", 1L, 1, false, true, true).build(),
                VdBuiltinUi.Notif.OK);
        assertEquals(Pair.WAITING, code.pair);
        assertNull(code.qrTv);
        assertFalse(code.qrForeign);
        VdBuiltinUi.State done = VdBuiltinUi.from(new VdBuiltinSnapshot.Builder().pairMode(PairMode.QR)
                .pairSession(PairSession.PAIRED, PairError.NONE).build(), VdBuiltinUi.Notif.OK);
        assertTrue(done.justPaired);
        assertEquals(Pair.NONE, done.pair);
    }

    // ---------------- §2.1 候选电视的顺序（TvList）----------------

    private static DeviceDiscovery.Found found(String name, String host, String tvId, int pairQr) {
        return new DeviceDiscovery.Found(name, host, 27183, tvId, pairQr);
    }

    @Test public void candidatesOnlyPairQrAndOrdered() {
        DeviceDiscovery.Found a = found("A", "192.0.2.1", "ta", 1);
        DeviceDiscovery.Found b = found("B", "192.0.2.2", "tb", 1);
        DeviceDiscovery.Found c = found("C", "192.0.2.3", null, 1);
        DeviceDiscovery.Found old = found("旧", "192.0.2.4", "to", 0);
        List<DeviceDiscovery.Found> all = Arrays.asList(a, b, old, c);
        List<DeviceHistory.Entry> history = Arrays.asList(new DeviceHistory.Entry("C", "192.0.2.3", 27183),
                new DeviceHistory.Entry("B", "192.0.2.99", 27183, "tb"));
        // 没有投屏、没有选中：按历史（C、B）再其余（A）；老电视不算
        assertEquals(Arrays.asList("C", "B", "A"), names(TvList.qrCandidates(all, null, null, history)));
        // 首页选中的那台排前面（按 tvId 或地址认）
        assertEquals(Arrays.asList("A", "C", "B"), names(TvList.qrCandidates(all, null, "ta", history)));
        assertEquals(Arrays.asList("B", "C", "A"), names(TvList.qrCandidates(all, null, Target.key("192.0.2.2", 27183), history)));
        // 正在投屏的那台最前
        assertEquals(Arrays.asList("A", "B", "C"),
                names(TvList.qrCandidates(all, Target.of("A", "192.0.2.1", 27183), "tb", history)));
        assertTrue(TvList.qrCandidates(Collections.singletonList(old), null, null, history).isEmpty());
    }

    private static List<String> names(List<VdBuiltinUi.QrTv> tvs) {
        List<String> out = new java.util.ArrayList<>();
        for (VdBuiltinUi.QrTv t : tvs) out.add(t.name);
        return out;
    }
}
