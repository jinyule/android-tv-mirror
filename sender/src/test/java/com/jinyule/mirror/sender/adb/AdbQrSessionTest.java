package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.sender.CopyPairNotif;
import com.jinyule.mirror.sender.adb.AdbPairingCoordinator.Fallback;
import com.jinyule.mirror.sender.adb.AdbPairingSession.Phase;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;

import org.junit.Test;

/** 二维码模式的会话、通知和快照（DESIGN-qr-pairing §3.5、§5.1–§5.3；纯逻辑）。 */
public class AdbQrSessionTest {
    private static final long T0 = 1_000_000L;
    private static final long WALL = 1_700_000_000_000L;

    private static AdbPairingSession.Clock at(long sec) {
        return new AdbPairingSession.Clock(T0 + sec * 1000, WALL + T0 + sec * 1000);
    }

    private static AdbPairingSession.Qr qr() {
        return AdbPairingSession.Qr.start("abcd1234efgh", "example-session", "10.0.0.96", 27183, "示例电视", "tv-1", "phone-1");
    }

    private static AdbPairingSession pending() {
        return AdbPairingSession.NONE.beginQr(at(0), true, AdbPairingNotifCheck.Result.OK, qr());
    }

    private static AdbPairingSession waiting() {
        return pending().qrShown(at(1), 300_000L);
    }

    @Test public void beginAndShown() {
        AdbPairingSession p = pending();
        assertEquals(Phase.TV_PENDING, p.phase);
        assertTrue(p.isQr());
        assertTrue(p.phase.open());
        assertNull(AdbPairingNotice.of(p));
        AdbPairingSession w = p.qrShown(at(1), 300_000L);
        assertEquals(Phase.WAITING, w.phase);
        assertEquals(T0 + 1000 + 300_000L, w.qrDeadline());
        assertEquals(w.qrDeadline(), w.until);
        // 不滑动
        assertSame(w, w.touch(at(100)));
        // 开始不了：通知 / Wi‑Fi
        assertEquals(AdbPairingFailure.NO_WIFI,
                AdbPairingSession.NONE.beginQr(at(0), false, AdbPairingNotifCheck.Result.OK, qr()).failure);
        AdbPairingSession np = AdbPairingSession.NONE.beginQr(at(0), true, AdbPairingNotifCheck.Result.OFF, qr());
        assertEquals(AdbPairingFailure.NOTIF_OFF, np.failure);
        assertTrue(np.isQr());
    }

    @Test public void failuresBeforeShown() {
        assertEquals(AdbPairingFailure.QR_TV_BUSY, pending().qrRefused(at(1), "busy").failure);
        assertEquals(AdbPairingFailure.QR_TV_UNSUPPORTED, pending().qrRefused(at(1), "version").failure);
        assertEquals(AdbPairingFailure.QR_TV_UNSUPPORTED, pending().qrLinkFailed(at(1), QrDisplay.Failure.UNSUPPORTED).failure);
        assertEquals(AdbPairingFailure.QR_TV_UNREACHABLE, pending().qrLinkFailed(at(1), QrDisplay.Failure.UNREACHABLE).failure);
        assertEquals(AdbPairingFailure.QR_TV_UNREACHABLE, pending().tick(at(9)).failure);
        assertEquals(Phase.TV_PENDING, pending().tick(at(8)).phase);
    }

    @Test public void waitingEvents() {
        AdbPairingSession w = waiting();
        assertEquals(AdbPairingFailure.TIMEOUT, w.tick(at(302)).failure);
        assertEquals(Phase.WAITING, w.tick(at(300)).phase);
        assertEquals(AdbPairingFailure.QR_TV_CLOSED, w.qrHidden(at(5), Protocol.PAIR_QR_WHY_USER).failure);
        assertEquals(AdbPairingFailure.QR_TV_CLOSED, w.qrHidden(at(5), Protocol.PAIR_QR_WHY_LEFT).failure);
        assertEquals(AdbPairingFailure.TIMEOUT, w.qrHidden(at(5), Protocol.PAIR_QR_WHY_TTL).failure);
        // 第 29 轮 N1：连接断了（重连也没接上）不再说成「按了返回」
        assertEquals(AdbPairingFailure.QR_TV_LOST, w.qrLinkFailed(at(5), QrDisplay.Failure.LOST).failure);
        assertEquals("tvlost", new AdbPairingSnapshot(w.qrLinkFailed(at(5), QrDisplay.Failure.LOST), T0, null, false).pageReason());
        assertEquals(VdBuiltinSnapshot.PairError.QR_TV_LOST,
                new AdbPairingSnapshot(w.qrLinkFailed(at(5), QrDisplay.Failure.LOST), T0, null, false).engineError());
        assertEquals(AdbPairingFailure.NO_WIFI, w.wifiLost(at(5)).failure);
        AdbPairingSession l = w.screenLocked(at(5));
        assertTrue(l.locked);
        assertEquals(Phase.WAITING, l.phase);
        assertNull(l.failure);
        AdbPairingSession k = w.qrKicked(at(6)).qrKickMissed(at(11));
        assertEquals(1, k.qr.kicks);
        assertEquals(AdbPairingFailure.QR_NOT_FOUND, k.failure);
        assertEquals(Phase.WAITING, k.phase);
        assertNull(k.qrKicked(at(12)).failure);
        assertTrue(w.qrForeign(at(7)).qr.foreign);
        assertTrue(w.qrPip(at(7), true).qr.pip);
        assertEquals(Phase.IDLE, w.cancel(at(8)).phase);
        assertTrue("取消后保留模式", w.cancel(at(8)).isQr());
        // 二维码会话中不收填码
        assertSame(w, w.submitted(at(9), true));
    }

    @Test public void pairingResults() {
        AdbPairingSession p = waiting().qrFound(at(10), 40001);
        assertEquals(Phase.PAIRING, p.phase);
        // 正在配对时电视撤码 / 到点都不打断
        assertSame(p, p.qrHidden(at(11), Protocol.PAIR_QR_WHY_TTL));
        assertSame(p, p.qrLinkFailed(at(11), QrDisplay.Failure.LOST));
        assertSame(p, p.tick(at(400)));
        assertEquals(Phase.PREPARING, p.pairResult(at(12), p.id, Fallback.Kind.SUCCESS, 40001).phase);
        assertEquals(AdbPairingFailure.QR_HIJACK, p.pairResult(at(12), p.id, Fallback.Kind.NOT_FOUND, null).failure);
        assertEquals(AdbPairingFailure.QR_HIJACK, p.pairResult(at(12), p.id, Fallback.Kind.WRONG_CODE, 40001).failure);
        AdbPairingSession f = p.pairResult(at(12), p.id, Fallback.Kind.FAILED, 40001);
        assertEquals(Phase.FAILED, f.phase);
        assertEquals(AdbPairingFailure.QR_FAILED, f.failure);
    }

    @Test public void persistAndRestore() {
        AdbPairingSession w = waiting().qrKicked(at(3)).qrPip(at(3), true);
        AdbPairingSession back = AdbPairingSession.fromMap(w.toMap());
        assertEquals(w, back);
        assertEquals("example-session", back.qr.service);
        // 落盘字段里没有密码（会话里本来就没有）
        assertFalse(w.toMap().toString().contains("WIFI:"));
        // 进程被杀后回来：接不下去
        AdbPairingSession r = back.restore(at(20), false);
        assertEquals(AdbPairingFailure.QR_FAILED, r.failure);
        AdbPairingSession p = waiting().qrFound(at(10), 40001);
        assertEquals(Phase.PREPARING, p.restore(at(20), true).phase);
        assertEquals(AdbPairingFailure.QR_FAILED, p.restore(at(20), false).failure);
        // 配对码模式的旧记录（没有 qr_ 字段）照旧读回
        AdbPairingSession code = AdbPairingSession.NONE.begin(at(0), true, AdbPairingNotifCheck.Result.OK);
        assertFalse(AdbPairingSession.fromMap(code.toMap()).isQr());
        // 二维码会话结束后点「开始配对」开配对码会话
        assertFalse(waiting().qrHidden(at(5), "user").begin(at(6), true, AdbPairingNotifCheck.Result.OK).isQr());
    }

    @Test public void noticesFollowDesignTable() {
        AdbPairingSession w = waiting();
        AdbPairingNotice n = AdbPairingNotice.of(w);
        assertEquals(AdbPairingNotice.Kind.N11_QR, n.kind);
        assertFalse(n.hasInput());
        assertFalse("静静放进通知栏", n.alerts());
        assertTrue(n.ongoing());
        assertEquals(CopyPairNotif.N_PAIR_QR_TITLE, n.title());
        assertEquals(CopyPairNotif.N_PAIR_QR_TEXT, n.text());
        assertEquals(AdbPairingNotice.Kind.N11_QR_RETRY, AdbPairingNotice.of(w.qrKicked(at(2)).qrKickMissed(at(7))).kind);
        assertEquals(AdbPairingNotice.Kind.N11_QR_LOCKED, AdbPairingNotice.of(w.screenLocked(at(2))).kind);
        AdbPairingSession p = w.qrFound(at(10), 40001);
        assertEquals(AdbPairingNotice.Kind.N6_WORKING, AdbPairingNotice.of(p).kind);
        assertEquals(AdbPairingNotice.Kind.N7_PREPARING,
                AdbPairingNotice.of(p.pairResult(at(11), p.id, Fallback.Kind.SUCCESS, 40001)).kind);
        AdbPairingNotice failed = AdbPairingNotice.of(p.pairResult(at(11), p.id, Fallback.Kind.FAILED, 40001));
        assertEquals(AdbPairingNotice.Kind.N12_QR_FAILED, failed.kind);
        assertTrue("N12 响一次", failed.alerts());
        assertEquals(10 * 60_000L, failed.timeoutMs());
        assertEquals(AdbPairingNotice.Kind.N12_QR_HIJACK,
                AdbPairingNotice.of(p.pairResult(at(11), p.id, Fallback.Kind.NOT_FOUND, null)).kind);
        // 超时、取消、电视关掉、断网：只撤 N11
        assertNull(AdbPairingNotice.of(w.tick(at(302))));
        assertNull(AdbPairingNotice.of(w.cancel(at(3))));
        assertNull(AdbPairingNotice.of(w.qrHidden(at(3), "left")));
        assertNull(AdbPairingNotice.of(w.wifiLost(at(3))));
    }

    @Test public void snapshotMapsToEngineAndPages() {
        AdbPairingSnapshot s = new AdbPairingSnapshot(pending(), T0, null, false);
        assertEquals(VdBuiltinSnapshot.PairSession.TV_PENDING, s.enginePhase());
        assertEquals(VdBuiltinSnapshot.PairMode.QR, s.engineMode());
        assertEquals("V63", s.pageState());
        AdbPairingSession w = waiting();
        assertEquals("V64", new AdbPairingSnapshot(w, T0, null, false).pageState());
        assertEquals("locked", new AdbPairingSnapshot(w.screenLocked(at(2)), T0, null, false).pageReason());
        assertEquals("foreign", new AdbPairingSnapshot(w.qrForeign(at(2)), T0, null, false).pageReason());
        AdbPairingSnapshot retry = new AdbPairingSnapshot(w.qrKicked(at(2)).qrKickMissed(at(7)), T0, null, false);
        assertEquals(VdBuiltinSnapshot.PairSession.WAITING, retry.enginePhase());
        assertEquals(VdBuiltinSnapshot.PairError.NONE, retry.engineError());
        assertEquals("V65", new AdbPairingSnapshot(w.qrFound(at(3), 1), T0, null, false).pageState());
        String[][] cases = {
                {"tvclosed", "QR_TV_CLOSED"}, {"timeout", "TIMEOUT"}, {"nowifi", "NO_WIFI"},
        };
        AdbPairingSession[] ss = {w.qrHidden(at(3), "user"), w.tick(at(302)), w.wifiLost(at(3))};
        for (int i = 0; i < ss.length; i++) {
            AdbPairingSnapshot x = new AdbPairingSnapshot(ss[i], T0, null, false);
            assertEquals("V66", x.pageState());
            assertEquals(cases[i][0], x.pageReason());
            assertEquals(VdBuiltinSnapshot.PairSession.ERROR, x.enginePhase());
            assertEquals(VdBuiltinSnapshot.PairError.valueOf(cases[i][1]), x.engineError());
        }
        assertEquals(VdBuiltinSnapshot.PairError.QR_TV_BUSY,
                new AdbPairingSnapshot(pending().qrRefused(at(1), "rate"), T0, null, false).engineError());
        assertEquals(VdBuiltinSnapshot.PairError.QR_TV_UNSUPPORTED,
                new AdbPairingSnapshot(pending().qrLinkFailed(at(1), QrDisplay.Failure.UNSUPPORTED), T0, null, false).engineError());
        assertEquals("V62", new AdbPairingSnapshot(w.cancel(at(3)), T0, null, false).pageState());
        assertEquals(VdBuiltinSnapshot.PairMode.CODE,
                new AdbPairingSnapshot(AdbPairingSession.NONE, T0, null, false).engineMode());
    }

    @Test public void expiryStartsOnShownProperty() {
        com.jinyule.mirror.proto.testing.Prop.forAll("qr expiry", 100, r -> {
            int shown = r.nextInt(0, 8), ttl = r.nextInt(2, 300);
            AdbPairingSession p = pending();
            assertSame(p, p.qrExpired(at(shown)));
            AdbPairingSession w = p.qrShown(at(shown), ttl * 1000L);
            assertSame(w, w.qrExpired(at(shown + ttl - 1)));
            assertEquals(AdbPairingFailure.TIMEOUT, w.qrExpired(at(shown + ttl)).failure);
        });
    }
}
