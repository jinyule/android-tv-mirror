package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.vd.builtin.HelperRound.AfterLost;
import com.jinyule.mirror.sender.vd.builtin.HelperRound.Decision;
import com.jinyule.mirror.sender.vd.builtin.HelperRound.Phase;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;

import org.junit.Test;

/** #23：退避、生存确认（M5 时序）、代次、主动交接、主因、看门狗（WP-P1-ENG-A）。 */
public class HelperRoundTest {
    private final HelperRound r = new HelperRound();

    /** 从 CONNECTING 走到 READY，返回结束时的时刻。 */
    private long runToReady(int g, long t) {
        assertTrue(r.to(g, Phase.LAUNCHING));
        assertTrue(r.to(g, Phase.WAITING_HANDOFF));
        assertTrue(r.handoff(g, t));
        t += HelperRound.CONFIRM_MS;
        assertNull(r.hold(g, t, true));
        assertTrue(r.heldOk(g));
        assertTrue(r.streamClosed(g, t));
        t += HelperRound.POST_CLOSE_MS;
        assertNull(r.confirm(g, t, true));
        assertEquals(Phase.READY, r.phase());
        return t;
    }

    @Test
    public void roundStartTimeIsRenewedForEveryRound() {
        // 复检 M7：每开一轮（begin / adopt）换成新的开始时刻；失败后还是那一轮的；空闲时为 0
        assertEquals(0, r.startedAt());
        int g = r.begin(true, 100);
        assertEquals(100, r.startedAt());
        r.fail(g, FailCause.REVOKED);
        assertEquals(Phase.FAILED, r.phase());
        assertEquals(100, r.startedAt());
        r.clearFailed();
        assertEquals(0, r.startedAt());
        r.begin(true, 200);
        assertEquals(200, r.startedAt());
        r.adopt(300);
        assertEquals(300, r.startedAt());
        r.stop();
        assertEquals(0, r.startedAt());
    }

    @Test
    public void defaultsMatchSpec() {
        assertEquals(5, HelperRound.MAX_ATTEMPTS);
        assertEquals(2_500, HelperRound.CONFIRM_MS);
        assertEquals(1_000, HelperRound.POST_CLOSE_MS);
        assertEquals(2_000, HelperRound.WATCHDOG_DELAY_MS);
    }

    @Test
    public void successPathFollowsM5Timing() {
        int g = r.begin(false);
        assertTrue(g > 0);
        assertEquals(Phase.CONNECTING, r.phase());
        assertEquals(1, r.attempt());
        assertTrue(r.to(g, Phase.LAUNCHING));
        assertTrue(r.to(g, Phase.WAITING_HANDOFF));
        assertFalse(r.confirming());
        assertTrue(r.handoff(g, 1_000));
        assertTrue(r.confirming());
        assertEquals(2_500, r.holdWait(g, 1_000));
        // 没到点的 ping 不算，也不能关流
        assertNull(r.hold(g, 3_000, true));
        assertFalse(r.heldOk(g));
        assertFalse(r.streamClosed(g, 3_000));
        assertNull(r.hold(g, 3_500, true));
        assertTrue(r.heldOk(g));
        assertTrue(r.streamClosed(g, 3_600));
        assertEquals(Phase.CONFIRMING, r.phase());
        assertTrue(r.confirming());
        assertEquals(1_000, r.confirmWait(g, 3_600));
        assertNull(r.confirm(g, 4_000, true));
        assertEquals(Phase.CONFIRMING, r.phase());
        assertNull(r.confirm(g, 4_600, true));
        assertEquals(Phase.READY, r.phase());
        assertFalse(r.confirming());
        assertEquals(4_600, r.readyAt());
        assertEquals(-1, r.begin(true));
    }

    @Test
    public void backoffIs2_4_8_16ThenFailsAfterFiveAttempts() {
        int g = r.begin(false);
        long[] want = {2_000, 4_000, 8_000, 16_000};
        for (int i = 0; i < 4; i++) {
            Decision d = r.fail(g, FailCause.CONNECT_FAILED);
            assertEquals(Phase.RETRY_WAIT, d.phase);
            assertEquals(want[i], d.delayMs);
            assertEquals(i + 2, d.nextAttempt);
            assertTrue(r.preparing());
            // 退避中再报失败不算
            assertNull(r.fail(g, FailCause.CONNECT_FAILED));
            assertTrue(r.retryNow(g));
        }
        assertEquals(5, r.attempt());
        Decision last = r.fail(g, FailCause.CONNECT_FAILED);
        assertEquals(Phase.FAILED, last.phase);
        assertEquals(FailCause.CONNECT_FAILED, last.cause);
        assertEquals(Phase.FAILED, r.phase());
        assertEquals(FailCause.CONNECT_FAILED, r.cause());
    }

    @Test
    public void nonRetryableCausesFailAtOnce() {
        for (FailCause c : new FailCause[] {FailCause.WIRELESS_OFF, FailCause.NO_WIFI, FailCause.REVOKED,
                FailCause.KEY_BAD, FailCause.UNPAIRED, FailCause.UNSUPPORTED}) {
            HelperRound x = new HelperRound();
            int g = x.begin(false);
            Decision d = x.fail(g, c);
            assertEquals(c.name(), Phase.FAILED, d.phase);
            assertEquals(c, x.cause());
        }
        assertTrue(HelperRound.retryable(FailCause.STOPPED_AGAIN));
        assertTrue(HelperRound.retryable(FailCause.NO_HANDOFF));
        assertFalse(HelperRound.retryable(FailCause.REVOKED));
    }

    @Test
    public void anyDisconnectBeforeConfirmationIsStoppedAgain() {
        // 流开着时死亡通知
        int g = r.begin(false);
        r.to(g, Phase.WAITING_HANDOFF);
        r.handoff(g, 0);
        Object o = r.died(g, 100);
        assertTrue(o instanceof Decision);
        assertEquals(FailCause.STOPPED_AGAIN, ((Decision) o).cause);
        assertEquals(Phase.RETRY_WAIT, r.phase());
        // 到点 ping 不通
        r.retryNow(g);
        r.handoff(g, 10_000);
        Decision d = r.hold(g, 12_500, false);
        assertEquals(FailCause.STOPPED_AGAIN, d.cause);
        // 关流后那 1 秒里死了（f600335：晚到的死亡通知也不当成「就绪后丢了」）
        r.retryNow(g);
        r.handoff(g, 20_000);
        r.hold(g, 22_500, true);
        r.streamClosed(g, 22_500);
        o = r.died(g, 23_499);
        assertTrue(o instanceof Decision);
        assertEquals(FailCause.STOPPED_AGAIN, ((Decision) o).cause);
        // 关流后到点 ping 不通
        r.retryNow(g);
        r.handoff(g, 30_000);
        r.hold(g, 32_500, true);
        r.streamClosed(g, 32_500);
        d = r.confirm(g, 33_500, false);
        assertEquals(FailCause.STOPPED_AGAIN, d.cause);
        assertEquals(5, d.nextAttempt);
    }

    @Test
    public void mainCauseIsStoppedAgainWhenMoreThanHalf() {
        int g = r.begin(false);
        FailCause[] seq = {FailCause.STOPPED_AGAIN, FailCause.NO_HANDOFF, FailCause.STOPPED_AGAIN,
                FailCause.CONNECT_FAILED, FailCause.STOPPED_AGAIN};
        Decision d = null;
        for (FailCause c : seq) {
            d = r.fail(g, c);
            if (d.phase == Phase.RETRY_WAIT) r.retryNow(g);
        }
        assertEquals(Phase.FAILED, d.phase);
        assertEquals(FailCause.STOPPED_AGAIN, d.cause);
        VdBuiltinSnapshot s = new VdBuiltinSnapshot.Builder()
                .helper(VdBuiltinSnapshot.Helper.FAILED, 0, false, false, d.cause).build();
        assertTrue(s.failedMostlyStopped());
    }

    @Test
    public void mainCauseOtherwiseMostFrequentThenLatest() {
        assertEquals(FailCause.NO_HANDOFF, roundOf(FailCause.CONNECT_FAILED, FailCause.NO_HANDOFF, FailCause.OTHER,
                FailCause.CONNECT_FAILED, FailCause.NO_HANDOFF));
        assertEquals(FailCause.CONNECT_FAILED, roundOf(FailCause.CONNECT_FAILED, FailCause.STOPPED_AGAIN,
                FailCause.CONNECT_FAILED, FailCause.STOPPED_AGAIN, FailCause.CONNECT_FAILED));
        // 正好一半不算过半
        HelperRound x = new HelperRound();
        int g = x.begin(false);
        x.fail(g, FailCause.STOPPED_AGAIN);
        x.retryNow(g);
        x.fail(g, FailCause.NO_HANDOFF);
        assertEquals(FailCause.NO_HANDOFF, x.mainCause());
    }

    /** 集成检视 a3：两次「起来又停了」没过半，即使它是最近一次，也不当主因。 */
    @Test
    public void stoppedAgainNeedsMajorityEvenWhenLatest() {
        assertEquals(FailCause.CONNECT_FAILED, roundOf(FailCause.CONNECT_FAILED, FailCause.NO_HANDOFF,
                FailCause.STOPPED_AGAIN, FailCause.CONNECT_FAILED, FailCause.STOPPED_AGAIN));
        // 并列：其余原因里取最近出现的
        assertEquals(FailCause.OTHER, roundOf(FailCause.STOPPED_AGAIN, FailCause.CONNECT_FAILED,
                FailCause.NO_HANDOFF, FailCause.STOPPED_AGAIN, FailCause.OTHER));
        // 过半才是它
        assertEquals(FailCause.STOPPED_AGAIN, roundOf(FailCause.STOPPED_AGAIN, FailCause.CONNECT_FAILED,
                FailCause.STOPPED_AGAIN, FailCause.NO_HANDOFF, FailCause.STOPPED_AGAIN));
    }

    private static FailCause roundOf(FailCause... seq) {
        HelperRound x = new HelperRound();
        int g = x.begin(false);
        Decision d = null;
        for (FailCause c : seq) {
            d = x.fail(g, c);
            if (d.phase == Phase.RETRY_WAIT) x.retryNow(g);
        }
        assertEquals(Phase.FAILED, d.phase);
        return d.cause;
    }

    @Test
    public void staleGenerationResultsAreIgnored() {
        int g1 = r.begin(false);
        r.stop();
        int g2 = r.begin(false);
        assertTrue(g2 != g1);
        assertFalse(r.to(g1, Phase.LAUNCHING));
        assertFalse(r.handoff(g1, 0));
        assertNull(r.fail(g1, FailCause.CONNECT_FAILED));
        assertNull(r.died(g1, 0));
        assertNull(r.confirm(g1, 99_999, true));
        assertEquals(Phase.CONNECTING, r.phase());
        assertTrue(r.current(g2));
        assertFalse(r.current(g1));
    }

    @Test
    public void failedRoundOnlyRestartsWhenCleared() {
        int g = r.begin(false);
        r.fail(g, FailCause.WIRELESS_OFF);
        assertEquals(-1, r.begin(false));
        assertEquals(Phase.FAILED, r.phase());
        assertTrue(r.begin(true) > 0);
        assertEquals(1, r.attempt());
        assertEquals(FailCause.NONE, r.cause());
        r.stop();
        g = r.begin(false);
        r.fail(g, FailCause.NO_WIFI);
        r.clearFailed();
        assertEquals(Phase.IDLE, r.phase());
        assertTrue(r.begin(false) > 0);
    }

    @Test
    public void adoptReplacesRunningAttemptAndConfirmsFullWindow() {
        int g = r.begin(false);
        r.to(g, Phase.WAITING_HANDOFF);
        int a = r.adopt(5_000);
        assertTrue(a != g);
        assertTrue(r.adoptedGeneration(a));
        assertEquals(Phase.CONFIRMING, r.phase());
        assertEquals(HelperRound.CONFIRM_MS, r.confirmWait(a, 5_000));
        assertNull(r.handoff(g, 5_000) ? "旧代次不该被收" : null);
        assertNull(r.confirm(a, 7_499, true));
        assertEquals(Phase.CONFIRMING, r.phase());
        assertNull(r.confirm(a, 7_500, true));
        assertEquals(Phase.READY, r.phase());
    }

    @Test
    public void adoptedHelperThatDiesGoesIdleNotCountedAsAttempt() {
        int a = r.adopt(0);
        Object o = r.died(a, 100);
        assertTrue(o instanceof Decision);
        assertEquals(Phase.IDLE, ((Decision) o).phase);
        assertEquals(Phase.IDLE, r.phase());
        assertTrue(r.begin(false) > 0);
        assertEquals(1, r.attempt());
    }

    @Test
    public void lostAfterReadyCountsShortLives() {
        long t = 0;
        for (int i = 1; i <= 3; i++) {
            int g = r.begin(false);
            t = runToReady(g, t);
            Object o = r.died(g, t + 10_000);
            assertTrue(o instanceof HelperRound.Lost);
            assertEquals(10_000, ((HelperRound.Lost) o).upMs);
            assertEquals(i, r.shortLives());
            assertEquals(Phase.IDLE, r.phase());
            t += 20_000;
        }
        assertEquals(AfterLost.WAIT, HelperRound.afterLost(false, true, r.shortLives()));
        // 活过 60 秒清零
        int g = r.begin(false);
        t = runToReady(g, t);
        r.died(g, t + HelperRound.SHORT_LIFE_MS);
        assertEquals(0, r.shortLives());
        r.resetShortLives();
        assertEquals(0, r.shortLives());
    }

    @Test
    public void watchdogRules() {
        assertEquals(AfterLost.RESTART_NOW, HelperRound.afterLost(true, false, 0));
        assertEquals(AfterLost.RESTART_NOW, HelperRound.afterLost(true, true, 9));
        assertEquals(AfterLost.RESTART_LATER, HelperRound.afterLost(false, true, 1));
        assertEquals(AfterLost.RESTART_LATER, HelperRound.afterLost(false, true, 2));
        assertEquals(AfterLost.WAIT, HelperRound.afterLost(false, true, 3));
        assertEquals(AfterLost.WAIT, HelperRound.afterLost(false, false, 0));
    }

    @Test
    public void shortTimingsForTests() {
        HelperRound x = new HelperRound(10, 5, new long[] {1, 1, 1, 1});
        assertEquals(10, x.confirmMs());
        assertEquals(5, x.postCloseMs());
        int g = x.begin(false);
        assertEquals(1, x.fail(g, FailCause.OTHER).delayMs);
        assertNotNull(x.toString());
    }

    @Test(expected = IllegalArgumentException.class)
    public void backoffTableMustCoverAllRetries() {
        new HelperRound(1, 1, new long[] {1, 2});
    }

    @Test(expected = IllegalArgumentException.class)
    public void toOnlyAdvancesEarlyPhases() {
        int g = r.begin(false);
        r.to(g, Phase.READY);
    }
    /** DAY2 问题 D：投屏中就绪后丢了的乐观恢复，交接后即可暂用；确认前死了照旧「起来又停了」，之后的尝试不再乐观。 */
    @Test
    public void optimisticRoundIsProvisionalAfterHandoffAndFallsBackAfterFailure() {
        int g = r.begin(true, 0, true);
        assertTrue(r.to(g, Phase.LAUNCHING));
        assertFalse("交接之前不能暂用", r.provisional(g));
        assertTrue(r.to(g, Phase.WAITING_HANDOFF));
        assertTrue(r.handoff(g, 1_000));
        assertTrue("交接后就能先接上投屏", r.provisional(g));
        assertFalse(r.reachedReady(g));
        // 确认窗口里死了：照旧按「起来又停了」退避重试（确认语义不变），并撤掉暂用
        Object d = r.died(g, 1_500);
        assertTrue(d instanceof Decision);
        assertEquals(Phase.RETRY_WAIT, ((Decision) d).phase);
        assertEquals(FailCause.STOPPED_AGAIN, ((Decision) d).cause);
        assertFalse(r.provisional(g));
        assertFalse(r.reachedReady(g));
        // 这一轮之后的尝试回到原来的语义：交接后不暂用，确认完才给
        assertTrue(r.retryNow(g));
        assertEquals(2, r.attempt());
        assertTrue(r.to(g, Phase.LAUNCHING));
        assertTrue(r.to(g, Phase.WAITING_HANDOFF));
        assertTrue(r.handoff(g, 5_000));
        assertFalse("回滚过一次后不再乐观", r.provisional(g));
        assertNull(r.hold(g, 5_000 + HelperRound.CONFIRM_MS, true));
        assertTrue(r.streamClosed(g, 5_000 + HelperRound.CONFIRM_MS));
        assertNull(r.confirm(g, 5_000 + HelperRound.CONFIRM_MS + HelperRound.POST_CLOSE_MS, true));
        assertEquals(Phase.READY, r.phase());
        assertTrue(r.reachedReady(g));
    }

    @Test
    public void optimisticRoundConfirmsNormally() {
        int g = r.begin(true, 0, true);
        assertTrue(r.to(g, Phase.LAUNCHING));
        assertTrue(r.to(g, Phase.WAITING_HANDOFF));
        assertTrue(r.handoff(g, 0));
        assertTrue(r.provisional(g));
        assertNull(r.hold(g, HelperRound.CONFIRM_MS, true));
        assertTrue(r.streamClosed(g, HelperRound.CONFIRM_MS));
        assertTrue("关流后的确认段也还是暂用", r.provisional(g));
        assertNull(r.confirm(g, HelperRound.CONFIRM_MS + HelperRound.POST_CLOSE_MS, true));
        assertEquals(Phase.READY, r.phase());
        assertFalse(r.provisional(g));
        assertTrue(r.reachedReady(g));
        // 确认过以后再死是「就绪后丢了」，reachedReady 仍为真（暂用方据此不当成回滚）
        assertTrue(r.died(g, 99_000) instanceof HelperRound.Lost);
        assertTrue(r.reachedReady(g));
    }

    @Test
    public void nonOptimisticRoundsNeverProvisional() {
        // 首次准备 / 刚配好 / 开机恢复：交接后照旧要确认完才给
        int g = r.begin(true, 0);
        assertTrue(r.to(g, Phase.LAUNCHING));
        assertTrue(r.to(g, Phase.WAITING_HANDOFF));
        assertTrue(r.handoff(g, 0));
        assertFalse(r.provisional(g));
        // 主动交接的助手也不乐观
        int a = r.adopt(10);
        assertFalse(r.provisional(a));
        // 停止后旧代次作废
        r.stop();
        int o = r.begin(true, 20, true);
        assertTrue(r.to(o, Phase.LAUNCHING));
        assertTrue(r.to(o, Phase.WAITING_HANDOFF));
        assertTrue(r.handoff(o, 20));
        r.stop();
        assertFalse(r.provisional(o));
    }
}
