package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.CopyPairNotif;
import com.jinyule.mirror.sender.adb.AdbPairingNotice.Kind;
import com.jinyule.mirror.sender.adb.AdbPairingNotifCheck.Result;
import com.jinyule.mirror.sender.adb.AdbPairingSession.Clock;

import org.junit.Test;

/** 配对通知 N1–N9（IMPL-SPEC §12.10.5）：会话 → 通知、响不响、再提醒、文案。 */
public class AdbPairingNoticeTest {
    private static Clock at(long t) {
        return new Clock(t, 1_700_000_000_000L + t);
    }

    private static AdbPairingSession waiting() {
        return AdbPairingSession.NONE.begin(at(0), true, Result.OK);
    }

    @Test public void sessionMapsToN1ToN9() {
        AdbPairingSession w = waiting();
        AdbPairingNotice n1 = AdbPairingNotice.of(w);
        assertEquals(Kind.N1_QUIET, n1.kind);
        assertNull(n1.port);
        AdbPairingSession f = w.found(at(1), 37001);
        AdbPairingNotice n2 = AdbPairingNotice.of(f);
        assertEquals(Kind.N2_FOUND, n2.kind);
        assertEquals(Integer.valueOf(37001), n2.port);
        assertEquals(Kind.N3_BAD_FORMAT, AdbPairingNotice.of(w.submitted(at(2), false)).kind);
        AdbPairingSession p = f.submitted(at(2), true);
        assertEquals(Kind.N6_WORKING, AdbPairingNotice.of(p).kind);
        AdbPairingNotice n4 = AdbPairingNotice.of(p.pairResult(at(3), p.id, Fallback.Kind.WRONG_CODE, 37001));
        assertEquals(Kind.N4_BAD_CODE, n4.kind);
        assertEquals(Integer.valueOf(37001), n4.port);
        assertEquals(Kind.N4_BAD_CODE, AdbPairingNotice.of(p.pairResult(at(3), p.id, Fallback.Kind.FAILED, 1)).kind);
        assertEquals(Kind.N5_NO_WINDOW, AdbPairingNotice.of(p.pairResult(at(3), p.id, Fallback.Kind.NOT_FOUND, null)).kind);
        AdbPairingSession prep = p.pairResult(at(3), p.id, Fallback.Kind.SUCCESS, 37001);
        assertEquals(Kind.N7_PREPARING, AdbPairingNotice.of(prep).kind);
        assertEquals(Kind.N8_DONE, AdbPairingNotice.of(prep.helperReady(at(4))).kind);
        assertEquals(Kind.N9_PROBLEM, AdbPairingNotice.of(prep.helperFailed(at(4), null)).kind);
        // 没有会话、结束、取消：撤掉
        assertNull(AdbPairingNotice.of(AdbPairingSession.NONE));
        assertNull(AdbPairingNotice.of(w.tick(at(AdbPairingSession.WINDOW_MS))));
        assertNull(AdbPairingNotice.of(w.cancel(at(5))));
        assertNull(AdbPairingNotice.of((AdbPairingSession) null));
    }

    @Test public void alertColumnMatchesSpec() {
        assertFalse(AdbPairingNotice.of(Kind.N1_QUIET).alerts());
        assertTrue(AdbPairingNotice.of(Kind.N2_FOUND).alerts());
        assertFalse(AdbPairingNotice.of(Kind.N3_BAD_FORMAT).alerts());
        assertTrue(AdbPairingNotice.of(Kind.N4_BAD_CODE).alerts());
        assertTrue(AdbPairingNotice.of(Kind.N5_NO_WINDOW).alerts());
        assertTrue(AdbPairingNotice.of(Kind.N5_LOCKED).alerts());
        assertEquals(CopyPairNotif.N_PAIR_LOCKED, AdbPairingNotice.of(Kind.N5_LOCKED).text());
        assertEquals(CopyPairNotif.N_PAIR_QUIET_TITLE, AdbPairingNotice.of(Kind.N5_LOCKED).title());
        assertFalse(AdbPairingNotice.of(Kind.N6_WORKING).alerts());
        assertFalse(AdbPairingNotice.of(Kind.N7_PREPARING).alerts());
        assertFalse(AdbPairingNotice.of(Kind.N8_DONE).alerts());
        assertTrue(AdbPairingNotice.of(Kind.N9_PROBLEM).alerts());
    }

    @Test public void inputOngoingAndTimeouts() {
        for (Kind k : new Kind[] {Kind.N1_QUIET, Kind.N2_FOUND, Kind.N3_BAD_FORMAT, Kind.N4_BAD_CODE, Kind.N5_NO_WINDOW,
                Kind.N5_LOCKED}) {
            AdbPairingNotice n = AdbPairingNotice.of(k);
            assertTrue(k.name(), n.hasInput());
            assertTrue(k.name(), n.ongoing());
            assertEquals(k.name(), AdbPairingSession.WINDOW_MS, n.timeoutMs());
        }
        assertFalse(AdbPairingNotice.of(Kind.N6_WORKING).hasInput());
        assertTrue(AdbPairingNotice.of(Kind.N7_PREPARING).ongoing());
        assertEquals(AdbPairingNotice.PREPARING_TIMEOUT_MS, AdbPairingNotice.of(Kind.N7_PREPARING).timeoutMs());
        assertEquals(8_000L, AdbPairingNotice.of(Kind.N8_DONE).timeoutMs());
        assertFalse(AdbPairingNotice.of(Kind.N8_DONE).ongoing());
        assertFalse(AdbPairingNotice.of(Kind.N9_PROBLEM).ongoing());
        assertEquals(0, AdbPairingNotice.of(Kind.N9_PROBLEM).timeoutMs());
    }

    @Test public void realertOnlyForFoundAt8_20_40() {
        AdbPairingNotice n2 = AdbPairingNotice.of(waiting().found(at(1), 5));
        assertEquals(Long.valueOf(8_000L), AdbPairingNotice.realertAfter(n2, 0));
        assertEquals(Long.valueOf(20_000L), AdbPairingNotice.realertAfter(n2, 1));
        assertEquals(Long.valueOf(40_000L), AdbPairingNotice.realertAfter(n2, 2));
        assertNull(AdbPairingNotice.realertAfter(n2, 3));
        assertNull(AdbPairingNotice.realertAfter(n2, -1));
        assertEquals(3, AdbPairingNotice.MAX_REALERTS);
        for (Kind k : Kind.values()) {
            if (k != Kind.N2_FOUND) assertNull(k.name(), AdbPairingNotice.realertAfter(AdbPairingNotice.of(k), 0));
        }
        assertNull(AdbPairingNotice.realertAfter(null, 0));
    }

    @Test public void titlesFollowWhetherWindowWasFound() {
        AdbPairingSession w = waiting();
        assertEquals(CopyPairNotif.N_PAIR_QUIET_TITLE, AdbPairingNotice.of(w).title());
        assertEquals(CopyPairNotif.N_PAIR_QUIET_TEXT, AdbPairingNotice.of(w).text());
        AdbPairingSession f = w.found(at(1), 2);
        assertEquals(CopyPairNotif.N_PAIR_FOUND_TITLE, AdbPairingNotice.of(f).title());
        assertEquals(CopyPairNotif.N_PAIR_FOUND_TEXT, AdbPairingNotice.of(f).text());
        // N3–N5 标题「不变」
        AdbPairingNotice badHere = AdbPairingNotice.of(f.submitted(at(2), false));
        assertEquals(CopyPairNotif.N_PAIR_FOUND_TITLE, badHere.title());
        assertEquals(CopyPairNotif.N_PAIR_BAD_FORMAT, badHere.text());
        AdbPairingNotice badQuiet = AdbPairingNotice.of(w.submitted(at(2), false));
        assertEquals(CopyPairNotif.N_PAIR_QUIET_TITLE, badQuiet.title());
        AdbPairingSession p = f.submitted(at(2), true);
        assertEquals(CopyPairNotif.N_PAIR_BAD_CODE, AdbPairingNotice.of(p.pairResult(at(3), p.id, Fallback.Kind.WRONG_CODE, 2)).text());
        AdbPairingNotice nw = AdbPairingNotice.of(p.pairResult(at(3), p.id, Fallback.Kind.NOT_FOUND, null));
        assertEquals(CopyPairNotif.N_PAIR_NO_WINDOW, nw.text());
        assertEquals(CopyPairNotif.N_PAIR_QUIET_TITLE, nw.title());
        assertEquals(CopyPairNotif.N_PAIR_WORKING, AdbPairingNotice.of(Kind.N6_WORKING).title());
        assertNull(AdbPairingNotice.of(Kind.N6_WORKING).text());
        assertEquals(CopyPairNotif.N_PAIR_PREPARING, AdbPairingNotice.of(Kind.N7_PREPARING).title());
        assertNull(AdbPairingNotice.of(Kind.N7_PREPARING).text());
        assertEquals(CopyPairNotif.N_PAIR_DONE_TITLE, AdbPairingNotice.of(Kind.N8_DONE).title());
        assertEquals(CopyPairNotif.N_PAIR_DONE_TEXT, AdbPairingNotice.of(Kind.N8_DONE).text());
        assertEquals(CopyPairNotif.N_PAIR_PROBLEM_TITLE, AdbPairingNotice.of(Kind.N9_PROBLEM).title());
        assertEquals(CopyPairNotif.N_PAIR_PROBLEM_TEXT, AdbPairingNotice.of(Kind.N9_PROBLEM).text());
    }

    @Test public void equality() {
        AdbPairingNotice a = AdbPairingNotice.of(waiting().found(at(1), 7));
        AdbPairingNotice b = AdbPairingNotice.of(waiting().found(at(9), 7));
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, AdbPairingNotice.of(waiting().found(at(1), 8)));
        assertNotEquals(a, AdbPairingNotice.of(waiting()));
        assertTrue(a.describe().contains("7"));
    }

    /** 别名：内部类和枚举同名时用。 */
    private static final class Fallback {
        static final class Kind {
            static final AdbPairingCoordinator.Fallback.Kind SUCCESS = AdbPairingCoordinator.Fallback.Kind.SUCCESS;
            static final AdbPairingCoordinator.Fallback.Kind WRONG_CODE = AdbPairingCoordinator.Fallback.Kind.WRONG_CODE;
            static final AdbPairingCoordinator.Fallback.Kind NOT_FOUND = AdbPairingCoordinator.Fallback.Kind.NOT_FOUND;
            static final AdbPairingCoordinator.Fallback.Kind FAILED = AdbPairingCoordinator.Fallback.Kind.FAILED;
        }
    }
}
