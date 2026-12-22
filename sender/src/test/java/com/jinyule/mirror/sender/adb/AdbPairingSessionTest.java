package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.adb.AdbPairingCoordinator.Fallback.Kind;
import com.jinyule.mirror.sender.adb.AdbPairingNotifCheck.Result;
import com.jinyule.mirror.sender.adb.AdbPairingSession.Clock;
import com.jinyule.mirror.sender.adb.AdbPairingSession.Phase;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairError;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairSession;

import org.junit.Test;

import java.util.Map;

/** 配对会话状态机（IMPL-SPEC §12.10.4 第 3 步、§12.10.6；BEHAVIOR 增补稿 §3）、滑动窗口、持久化和重启判断。 */
public class AdbPairingSessionTest {
    private static final long BOOT = 1_700_000_000_000L;
    private static final long W = AdbPairingSession.WINDOW_MS;

    private static Clock at(long elapsed) {
        return new Clock(elapsed, BOOT + elapsed);
    }

    private static AdbPairingSession started(long t) {
        return AdbPairingSession.NONE.begin(at(t), true, Result.OK);
    }

    @Test public void beginStartsQuietWaitingSessionWithTenMinuteWindow() {
        AdbPairingSession s = started(1_000);
        assertEquals(Phase.WAITING, s.phase);
        assertEquals(1, s.id);
        assertNull(s.failure);
        assertEquals(1_000 + W, s.until);
        assertEquals(W, s.windowLeft(1_000));
        assertTrue(s.phase.open());
    }

    @Test public void beginAgainOnlyExtendsWindowAndKeepsState() {
        AdbPairingSession s = started(0).found(at(5_000), 40001);
        AdbPairingSession again = s.begin(at(60_000), true, Result.OK);
        assertEquals(s.id, again.id);
        assertEquals(Phase.FOUND, again.phase);
        assertEquals(Integer.valueOf(40001), again.port);
        assertEquals(60_000 + W, again.until);
    }

    @Test public void beginRefusesWithoutWifiOrNotifications() {
        AdbPairingSession noWifi = AdbPairingSession.NONE.begin(at(0), false, Result.OK);
        assertEquals(Phase.FAILED, noWifi.phase);
        assertEquals(AdbPairingFailure.NO_WIFI, noWifi.failure);
        assertEquals(AdbPairingFailure.NOTIF_PERMISSION, AdbPairingSession.NONE.begin(at(0), true, Result.NO_PERMISSION).failure);
        assertEquals(AdbPairingFailure.NOTIF_PERMISSION, AdbPairingSession.NONE.begin(at(0), true, Result.PERMISSION_BLOCKED).failure);
        assertEquals(AdbPairingFailure.NOTIF_OFF, AdbPairingSession.NONE.begin(at(0), true, Result.OFF).failure);
        // 不弹横幅不挡：下拉通知栏照样能填
        assertEquals(Phase.WAITING, AdbPairingSession.NONE.begin(at(0), true, Result.LOW).phase);
    }

    @Test public void slidingWindowIsResetByTouchAndSubmit() {
        AdbPairingSession s = started(0);
        s = s.touch(at(9 * 60_000));
        assertEquals(9 * 60_000 + W, s.until);
        // 原来的 10 分钟到了也不算超时
        assertSame(s, s.tick(at(W + 1)));
        s = s.submitted(at(15 * 60_000), false);
        assertEquals(15 * 60_000 + W, s.until);
        assertEquals(AdbPairingFailure.BAD_FORMAT, s.failure);
        AdbPairingSession timedOut = s.tick(at(25 * 60_000));
        assertEquals(Phase.FAILED, timedOut.phase);
        assertEquals(AdbPairingFailure.TIMEOUT, timedOut.failure);
        assertEquals(0, timedOut.windowLeft(25 * 60_000));
    }

    @Test public void touchDoesNothingWithoutOpenSession() {
        assertSame(AdbPairingSession.NONE, AdbPairingSession.NONE.touch(at(5)));
    }

    @Test public void pairingIsNotInterruptedByDeadline() {
        AdbPairingSession s = started(0).submitted(at(1_000), true);
        assertEquals(Phase.PAIRING, s.phase);
        assertSame(s, s.tick(at(1_000 + W + 10)));
    }

    @Test public void foundThenCorrectCodeGoesToPreparingAndDone() {
        AdbPairingSession s = started(0).found(at(2_000), 37001);
        assertEquals(Phase.FOUND, s.phase);
        s = s.submitted(at(3_000), true);
        assertEquals(Phase.PAIRING, s.phase);
        assertEquals(Integer.valueOf(37001), s.port);
        s = s.pairResult(at(4_000), s.id, Kind.SUCCESS, 37001);
        assertEquals(Phase.PREPARING, s.phase);
        assertTrue(s.phase.paired());
        assertFalse(s.phase.open());
        assertEquals(Phase.DONE, s.helperReady(at(9_000)).phase);
    }

    @Test public void wrongCodeKeepsSessionAndPort() {
        AdbPairingSession s = started(0).submitted(at(1_000), true).pairResult(at(1_500), 1, Kind.WRONG_CODE, 37001);
        assertEquals(Phase.FOUND, s.phase);
        assertEquals(AdbPairingFailure.WRONG_CODE, s.failure);
        assertEquals(Integer.valueOf(37001), s.port);
        // 再填（码对了）
        s = s.submitted(at(2_000), true);
        assertEquals(Phase.PAIRING, s.phase);
        assertNull(s.failure);
    }

    @Test public void noWindowAndOtherFailuresKeepInput() {
        AdbPairingSession s = started(0).submitted(at(1_000), true);
        AdbPairingSession nw = s.pairResult(at(7_000), s.id, Kind.NOT_FOUND, null);
        assertEquals(Phase.WAITING, nw.phase);
        assertEquals(AdbPairingFailure.NO_WINDOW, nw.failure);
        AdbPairingSession other = s.pairResult(at(7_000), s.id, Kind.FAILED, 1);
        assertEquals(Phase.WAITING, other.phase);
        assertEquals(AdbPairingFailure.PAIR_FAILED, other.failure);
        // 找到新弹框清掉旧错误
        assertNull(nw.found(at(8_000), 2).failure);
    }

    @Test public void staleResultsAreIgnored() {
        AdbPairingSession s = started(0).submitted(at(1_000), true);
        assertSame(s, s.pairResult(at(2_000), s.id + 1, Kind.SUCCESS, 1));
        AdbPairingSession waiting = started(0);
        assertSame(waiting, waiting.pairResult(at(2_000), waiting.id, Kind.SUCCESS, 1));
        // 正在配对时找到端口不动
        assertSame(s, s.found(at(2_000), 5));
        // 正在配对时再填码不动
        assertSame(s, s.submitted(at(2_000), true));
    }

    @Test public void submitWithoutSessionStartsOne() {
        AdbPairingSession s = AdbPairingSession.NONE.submitted(at(100), true);
        assertEquals(Phase.PAIRING, s.phase);
        assertEquals(1, s.id);
        assertEquals(100 + W, s.until);
        AdbPairingSession bad = AdbPairingSession.NONE.submitted(at(100), false);
        assertEquals(Phase.WAITING, bad.phase);
        assertEquals(AdbPairingFailure.BAD_FORMAT, bad.failure);
    }

    @Test public void badFormatAfterFoundStaysFound() {
        AdbPairingSession s = started(0).found(at(1), 9).submitted(at(2), false);
        assertEquals(Phase.FOUND, s.phase);
        assertEquals(AdbPairingFailure.BAD_FORMAT, s.failure);
        assertEquals(Integer.valueOf(9), s.port);
    }

    @Test public void wifiLostEndsOpenSession() {
        AdbPairingSession s = started(0).wifiLost(at(10));
        assertEquals(Phase.FAILED, s.phase);
        assertEquals(AdbPairingFailure.NO_WIFI, s.failure);
        // 正在配对时不打断；没有会话时不动
        AdbPairingSession p = started(0).submitted(at(1), true);
        assertSame(p, p.wifiLost(at(2)));
        assertSame(AdbPairingSession.NONE, AdbPairingSession.NONE.wifiLost(at(2)));
    }

    @Test public void cancelGoesIdleAndNextBeginIsNewSession() {
        AdbPairingSession s = started(0).cancel(at(5));
        assertEquals(Phase.IDLE, s.phase);
        AdbPairingSession next = s.begin(at(6), true, Result.OK);
        assertEquals(2, next.id);
        assertEquals(Phase.WAITING, next.phase);
    }

    @Test public void helperFailureAndRetry() {
        AdbPairingSession s = started(0).submitted(at(1), true).pairResult(at(2), 1, Kind.SUCCESS, 1);
        AdbPairingSession bad = s.helperFailed(at(3), AdbPairingFailure.HELPER_STOPPED);
        assertEquals(Phase.PROBLEM, bad.phase);
        assertEquals(AdbPairingFailure.HELPER_STOPPED, bad.failure);
        assertEquals(Phase.PREPARING, bad.helperRetrying(at(4)).phase);
        assertEquals(Phase.DONE, bad.helperReady(at(4)).phase);
        assertEquals(AdbPairingFailure.HELPER_FAILED, s.helperFailed(at(3), null).failure);
        // 没配对成功时引擎的结果不影响会话
        AdbPairingSession w = started(0);
        assertSame(w, w.helperReady(at(1)));
        assertSame(w, w.helperFailed(at(1), AdbPairingFailure.HELPER_FAILED));
    }

    @Test public void persistsRoundTrip() {
        AdbPairingSession s = started(123).found(at(456), 37123);
        Map<String, String> m = s.toMap();
        assertEquals(s, AdbPairingSession.fromMap(m));
        AdbPairingSession failed = s.wifiLost(at(789));
        assertEquals(failed, AdbPairingSession.fromMap(failed.toMap()));
        assertSame(AdbPairingSession.NONE, AdbPairingSession.fromMap(null));
        m.put("phase", "NOT_A_PHASE");
        assertSame(AdbPairingSession.NONE, AdbPairingSession.fromMap(m));
        Map<String, String> m2 = s.toMap();
        m2.put("until", "abc");
        assertSame(AdbPairingSession.NONE, AdbPairingSession.fromMap(m2));
    }

    @Test public void restoreContinuesOpenSessionAfterProcessDeath() {
        AdbPairingSession s = started(0).found(at(1_000), 37001);
        AdbPairingSession r = AdbPairingSession.fromMap(s.toMap()).restore(at(60_000), false);
        assertEquals(s, r);
    }

    @Test public void restoreAfterDeathMidPairingGoesBackToWaitingForCode() {
        AdbPairingSession s = started(0).found(at(1), 37001).submitted(at(2), true);
        AdbPairingSession r = s.restore(at(10_000), false);
        assertEquals(Phase.FOUND, r.phase);
        assertNull(r.failure);
        assertEquals(Integer.valueOf(37001), r.port);
        assertEquals(Phase.PREPARING, s.restore(at(10_000), true).phase);
        AdbPairingSession noPort = started(0).submitted(at(2), true).restore(at(10_000), false);
        assertEquals(Phase.WAITING, noPort.phase);
    }

    @Test public void restoreExpiresStaleOrRebootedSessions() {
        AdbPairingSession s = started(0);
        // 过了窗口
        AdbPairingSession late = s.restore(at(W + 1), false);
        assertEquals(Phase.FAILED, late.phase);
        assertEquals(AdbPairingFailure.TIMEOUT, late.failure);
        // 重启过：elapsed 变小了
        Clock afterReboot = new Clock(5_000, BOOT + 3_600_000);
        assertTrue(s.rebooted(afterReboot));
        assertEquals(AdbPairingFailure.TIMEOUT, s.restore(afterReboot, false).failure);
        // 重启过：elapsed 没变小，但开机时刻差得多
        AdbPairingSession at50 = AdbPairingSession.NONE.begin(at(50_000), true, Result.OK);
        Clock reboot2 = new Clock(60_000, BOOT + 10 * 3_600_000L);
        assertTrue(at50.rebooted(reboot2));
        // 墙上时钟被网络校时拨了几秒不算重启
        assertFalse(at50.rebooted(new Clock(60_000, BOOT + 60_000 + 5_000)));
        // 配对中途重启
        AdbPairingSession p = started(0).submitted(at(1), true);
        assertEquals(AdbPairingFailure.TIMEOUT, p.restore(afterReboot, false).failure);
        assertEquals(Phase.PREPARING, p.restore(afterReboot, true).phase);
    }

    @Test public void restoreKeepsRecentResultsAndDropsOldOnes() {
        AdbPairingSession done = started(0).submitted(at(1), true).pairResult(at(2), 1, Kind.SUCCESS, 1).helperReady(at(3));
        assertEquals(done, done.restore(at(60_000), false));
        AdbPairingSession old = done.restore(at(3 + W), false);
        assertEquals(Phase.IDLE, old.phase);
        assertEquals(done.id, old.id);
        AdbPairingSession failed = started(0).tick(at(W));
        assertEquals(Phase.FAILED, failed.restore(at(W + 1_000), false).phase);
        assertEquals(Phase.IDLE, failed.restore(new Clock(5, BOOT + 99 * W), false).phase);
        assertSame(AdbPairingSession.NONE, AdbPairingSession.NONE.restore(at(5), false));
    }

    // —— 快照：页面状态和回报给引擎的子状态 ——

    private static AdbPairingSnapshot snap(AdbPairingSession s) {
        return new AdbPairingSnapshot(s, 0, Result.OK, false);
    }

    @Test public void snapshotPageStates() {
        assertEquals("V41", snap(AdbPairingSession.NONE).pageState());
        AdbPairingSession w = started(0);
        assertEquals("V42", snap(w).pageState());
        assertEquals("V43", snap(w.found(at(1), 3)).pageState());
        AdbPairingSession p = w.submitted(at(2), true);
        assertEquals("V44", snap(p).pageState());
        AdbPairingSession code = p.pairResult(at(3), p.id, Kind.WRONG_CODE, 3);
        assertEquals("V45", snap(code).pageState());
        assertEquals("code", snap(code).pageReason());
        assertFalse(snap(code).needsRestart());
        AdbPairingSession win = p.pairResult(at(3), p.id, Kind.NOT_FOUND, null);
        assertEquals("window", snap(win).pageReason());
        assertEquals("unknown", snap(p.pairResult(at(3), p.id, Kind.FAILED, 3)).pageReason());
        // P1 只在通知里提示，页面照旧
        assertEquals("V42", snap(w.submitted(at(2), false)).pageState());
        AdbPairingSession to = w.tick(at(W));
        assertEquals("V45", snap(to).pageState());
        assertEquals("timeout", snap(to).pageReason());
        assertTrue(snap(to).needsRestart());
        assertEquals("nowifi", snap(w.wifiLost(at(5))).pageReason());
        AdbPairingSession prep = p.pairResult(at(3), p.id, Kind.SUCCESS, 3);
        assertEquals("V48", snap(prep).pageState());
        assertEquals("V49", snap(prep.helperFailed(at(4), AdbPairingFailure.HELPER_FAILED)).pageState());
        assertNull(snap(prep.helperFailed(at(4), AdbPairingFailure.HELPER_FAILED)).pageReason());
        assertEquals("stopped", snap(prep.helperFailed(at(4), AdbPairingFailure.HELPER_STOPPED)).pageReason());
        assertEquals("V10", snap(prep.helperReady(at(4))).pageState());
    }

    @Test public void snapshotNotificationStates() {
        AdbPairingSession perm = AdbPairingSession.NONE.begin(at(0), true, Result.NO_PERMISSION);
        assertEquals("V46", snap(perm).pageState());
        assertEquals("perm", snap(perm).pageReason());
        assertEquals("off", snap(AdbPairingSession.NONE.begin(at(0), true, Result.OFF)).pageReason());
        // 没有会话时按此刻读到的通知情况
        AdbPairingSnapshot idle = new AdbPairingSnapshot(AdbPairingSession.NONE, 0, Result.OFF, false);
        assertEquals("V46", idle.pageState());
        assertEquals("off", idle.pageReason());
        AdbPairingSnapshot blocked = new AdbPairingSnapshot(AdbPairingSession.NONE, 0, Result.PERMISSION_BLOCKED, false);
        assertEquals("perm", blocked.pageReason());
        // LOW 只是提醒卡，第 3 步照旧
        assertEquals("V41", new AdbPairingSnapshot(AdbPairingSession.NONE, 0, Result.LOW, false).pageState());
        assertEquals(Result.OK, new AdbPairingSnapshot(AdbPairingSession.NONE, 0, null, false).notif);
    }

    @Test public void engineReportMapping() {
        assertEquals(PairSession.NONE, snap(AdbPairingSession.NONE).enginePhase());
        AdbPairingSession w = started(0);
        assertEquals(PairSession.WAITING, snap(w).enginePhase());
        assertEquals(PairError.NONE, snap(w).engineError());
        assertEquals(PairSession.FOUND, snap(w.found(at(1), 2)).enginePhase());
        AdbPairingSession bad = w.submitted(at(1), false);
        assertEquals(PairSession.WAITING, snap(bad).enginePhase());
        assertEquals(PairError.BAD_FORMAT, snap(bad).engineError());
        AdbPairingSession p = w.submitted(at(2), true);
        assertEquals(PairSession.WORKING, snap(p).enginePhase());
        AdbPairingSession code = p.pairResult(at(3), p.id, Kind.WRONG_CODE, 3);
        assertEquals(PairSession.ERROR, snap(code).enginePhase());
        assertEquals(PairError.BAD_CODE, snap(code).engineError());
        AdbPairingSession win = p.pairResult(at(3), p.id, Kind.NOT_FOUND, null);
        assertEquals(PairSession.ERROR, snap(win).enginePhase());
        assertEquals(PairError.NO_WINDOW, snap(win).engineError());
        assertEquals(PairError.UNKNOWN, snap(p.pairResult(at(3), p.id, Kind.FAILED, 3)).engineError());
        assertEquals(PairError.TIMEOUT, snap(w.tick(at(W))).engineError());
        assertEquals(PairSession.ERROR, snap(w.wifiLost(at(4))).enginePhase());
        assertEquals(PairError.NO_WIFI, snap(w.wifiLost(at(4))).engineError());
        AdbPairingSession prep = p.pairResult(at(3), p.id, Kind.SUCCESS, 3);
        assertEquals(PairSession.PAIRED, snap(prep).enginePhase());
        assertEquals(PairError.NONE, snap(prep).engineError());
        assertEquals(PairSession.PAIRED, snap(prep.helperFailed(at(4), null)).enginePhase());
        assertEquals(PairError.NONE, snap(prep.helperFailed(at(4), null)).engineError());
        // 通知不能用：会话没开始，回报 V46 的两种
        AdbPairingSession perm = AdbPairingSession.NONE.begin(at(0), true, Result.NO_PERMISSION);
        assertEquals(PairSession.ERROR, snap(perm).enginePhase());
        assertEquals(PairError.NOTIF_PERMISSION, snap(perm).engineError());
        assertEquals(PairError.NOTIF_OFF, snap(AdbPairingSession.NONE.begin(at(0), true, Result.OFF)).engineError());
    }

    /** POC 第二段实测：一锁屏系统就关掉配对码弹框。已找到弹框时当场改报锁屏（P3 变体），会话不结束、端口作废。 */
    @Test public void screenLockAfterFoundDropsPortAndReportsLocked() {
        AdbPairingSession f = started(0).found(at(5_000), 40001);
        AdbPairingSession l = f.screenLocked(at(6_000));
        assertEquals(Phase.WAITING, l.phase);
        assertEquals(AdbPairingFailure.SCREEN_LOCKED, l.failure);
        assertNull(l.port);
        assertTrue(l.locked);
        assertEquals(f.until, l.until); // 锁屏不延长窗口
        assertTrue(l.phase.open());
        assertEquals("V45", snap(l).pageState());
        assertEquals("locked", snap(l).pageReason());
        assertEquals(PairSession.ERROR, snap(l).enginePhase()); // 和 P3 一样：V45
        assertEquals(PairError.SCREEN_LOCKED, snap(l).engineError()); // 集成时接上 ENG-A 的 SCREEN_LOCKED
        assertEquals(AdbPairingNotice.Kind.N5_LOCKED, AdbPairingNotice.of(l).kind);
        // 重新打开弹框、找到了：提示和记号都清掉
        AdbPairingSession again = l.found(at(30_000), 40003);
        assertEquals(Phase.FOUND, again.phase);
        assertNull(again.failure);
        assertFalse(again.locked);
    }

    /** 还没找到弹框时锁屏：只记下，不当场提示；之后填码连不上 → 按锁屏报；配对结果回来后记号清掉。 */
    @Test public void screenLockWhileWaitingIsBlamedWhenCodeFindsNoWindow() {
        AdbPairingSession w = started(0).screenLocked(at(2_000));
        assertEquals(Phase.WAITING, w.phase);
        assertNull(w.failure);
        assertTrue(w.locked);
        assertSame(w, w.screenLocked(at(3_000)));
        AdbPairingSession p = w.submitted(at(60_000), true);
        assertTrue(p.locked);
        AdbPairingSession r = p.pairResult(at(65_000), p.id, Kind.NOT_FOUND, null);
        assertEquals(AdbPairingFailure.SCREEN_LOCKED, r.failure);
        assertEquals(Phase.WAITING, r.phase);
        assertFalse(r.locked);
        // 再填一次还是没找到：这回是普通的 P3
        AdbPairingSession r2 = r.submitted(at(70_000), true).pairResult(at(72_000), r.id, Kind.NOT_FOUND, null);
        assertEquals(AdbPairingFailure.NO_WINDOW, r2.failure);
        // 「这次没配上」也按锁屏报；码错不改（对方应答了，弹框还在）；成功清掉记号
        AdbPairingSession p2 = started(0).screenLocked(at(1)).submitted(at(2), true);
        assertEquals(AdbPairingFailure.SCREEN_LOCKED, p2.pairResult(at(3), p2.id, Kind.FAILED, null).failure);
        assertEquals(AdbPairingFailure.WRONG_CODE, p2.pairResult(at(3), p2.id, Kind.WRONG_CODE, 40001).failure);
        AdbPairingSession ok = p2.pairResult(at(3), p2.id, Kind.SUCCESS, 40001);
        assertEquals(Phase.PREPARING, ok.phase);
        assertFalse(ok.locked);
    }

    /** 锁屏广播晚到（镜投被冻住，解冻后才送到）：已经报了没找到弹框 / 没配上的，改报锁屏；没开着的会话不理。 */
    @Test public void lateScreenLockUpgradesNoWindowAndIgnoresClosedSessions() {
        AdbPairingSession p = started(0).submitted(at(1_000), true);
        AdbPairingSession nw = p.pairResult(at(2_000), p.id, Kind.NOT_FOUND, null);
        assertEquals(AdbPairingFailure.SCREEN_LOCKED, nw.screenLocked(at(2_500)).failure);
        // 填的格式不对：不改（用户就在通知前，提示还是「要填 6 位数字」）
        AdbPairingSession bad = started(0).submitted(at(1), false);
        assertEquals(AdbPairingFailure.BAD_FORMAT, bad.screenLocked(at(2)).failure);
        assertSame(AdbPairingSession.NONE, AdbPairingSession.NONE.screenLocked(at(1)));
        AdbPairingSession failed = started(0).wifiLost(at(1));
        assertSame(failed, failed.screenLocked(at(2)));
    }

    @Test public void lockedMarkPersists() {
        AdbPairingSession w = started(0).screenLocked(at(2_000));
        Map<String, String> m = w.toMap();
        assertEquals(w, AdbPairingSession.fromMap(m));
        assertTrue(AdbPairingSession.fromMap(m).locked);
        // 旧版本存的（没有这个键）读出来当没锁过
        m.remove("locked");
        AdbPairingSession old = AdbPairingSession.fromMap(m);
        assertEquals(Phase.WAITING, old.phase);
        assertFalse(old.locked);
    }

    /** 集成检视 a4：配对中途被杀，已配对标记是这次会话写的才按配上了接着走；旧标记不算。 */
    @Test public void killedMidPairingCountsOnlyThisSessionsPairedFlag() {
        AdbPairingSession s = started(0).submitted(at(1_000), true);
        assertEquals(Phase.PAIRING, s.phase);
        assertTrue(AdbPairingSession.pairedDuring(s, true, s.id));
        // 重配：标记是上一次会话留下的
        assertFalse(AdbPairingSession.pairedDuring(s, true, s.id - 1));
        assertFalse(AdbPairingSession.pairedDuring(s, true, -1));
        assertFalse(AdbPairingSession.pairedDuring(s, false, s.id));
        // 不在配对中：不适用
        assertFalse(AdbPairingSession.pairedDuring(started(0), true, started(0).id));
        assertEquals(Phase.PREPARING, s.restore(at(2_000), AdbPairingSession.pairedDuring(s, true, s.id)).phase);
        assertFalse(s.restore(at(2_000), AdbPairingSession.pairedDuring(s, true, s.id - 1)).phase == Phase.PREPARING);
    }
}
