package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.testing.Prop;

import org.junit.Test;

public class RetryPolicyTest {
    @Test
    public void sendsOneWithdrawalInEitherOrder() {
        RetryPolicy waiting = new RetryPolicy(0);
        assertFalse(waiting.sawConfirmationRequest());
        assertTrue(waiting.withdrawConfirmationRequest());
        assertFalse(waiting.withdrawConfirmationRequest());
        assertFalse(waiting.sawConfirmationRequest());

        RetryPolicy cancelling = new RetryPolicy(0);
        assertFalse(cancelling.withdrawConfirmationRequest());
        assertTrue(cancelling.sawConfirmationRequest());
        assertFalse(cancelling.sawConfirmationRequest());
    }

    /** 检视 m7：连上后等确认状态清零，断线重连时再等确认、再取消仍能撤回一次。 */
    @Test
    public void confirmationStateResetsOnConnected() {
        RetryPolicy p = new RetryPolicy(0);
        assertFalse(p.sawConfirmationRequest());
        p.onConnected(1000);
        p.onLost(2000);
        assertFalse("重连还没等确认，不发撤回", p.withdrawConfirmationRequest());
        assertTrue(p.sawConfirmationRequest());

        RetryPolicy q = new RetryPolicy(0);
        assertFalse(q.sawConfirmationRequest());
        assertTrue(q.withdrawConfirmationRequest());
        q.onConnected(1000);
        q.onLost(2000);
        assertFalse(q.sawConfirmationRequest());
        assertTrue("新一轮等确认时可再撤回", q.withdrawConfirmationRequest());
    }

    /** 连接被拒：立即返回（约 10ms）。 */
    private static final long REFUSED_MS = 10;
    /** 不可达：连接超时 3 秒。 */
    private static final long TIMEOUT_MS = 3000;

    /** 模拟一轮连续失败，返回 {放弃时相对开始的毫秒数, 尝试次数, 最大间隔}。 */
    private static long[] failUntilGiveUp(RetryPolicy p, long start, long attemptMs) {
        return failUntilGiveUp(p, start, attemptMs, null);
    }

    private static long[] failUntilGiveUp(RetryPolicy p, long start, long attemptMs, ConnectFailure f) {
        long t = start;
        int n = 0;
        long maxGap = 0;
        long lastStart = -1;
        while (n < 1000) {
            p.onAttemptStart(t);
            if (lastStart >= 0) maxGap = Math.max(maxGap, t - lastStart);
            lastStart = t;
            n++;
            t += attemptMs;
            long d = f == null ? p.onFailure(t) : p.onFailure(t, f);
            if (d < 0) break;
            assertTrue("等待时间不能为负: " + d, d >= 0);
            t += d;
        }
        return new long[] {t - start, n, maxGap};
    }

    @Test
    public void firstConnectionWaits120sWhenRefused() {
        RetryPolicy p = new RetryPolicy(0);
        assertTrue(p.firstConnection());
        long[] r = failUntilGiveUp(p, 0, REFUSED_MS);
        // 电视冷开机到接收端被拉起约 60–65 秒，首次连接要耐心等到 120 秒
        assertTrue("放弃得太早: " + r[0] + "ms", r[0] >= 119_000);
        assertTrue("等得太久: " + r[0] + "ms", r[0] <= 121_000);
        // 约每 2 秒试一次
        assertTrue("尝试次数 " + r[1], r[1] >= 55 && r[1] <= 65);
        assertTrue("间隔过大 " + r[2], r[2] <= 2100);
    }

    @Test
    public void firstConnectionWaits120sWhenUnreachable() {
        RetryPolicy p = new RetryPolicy(5_000);
        long[] r = failUntilGiveUp(p, 5_000, TIMEOUT_MS);
        // 超时本身 3 秒，不再额外等待；最后一次尝试在预算内开始
        assertTrue("放弃得太早: " + r[0] + "ms", r[0] >= 120_000);
        assertTrue("等得太久: " + r[0] + "ms", r[0] <= 124_000);
        assertTrue("间隔过大 " + r[2], r[2] <= 3500);
    }

    @Test
    public void reconnectBudgetAbout30s() {
        RetryPolicy p = new RetryPolicy(0);
        p.onAttemptStart(0);
        p.onConnected(50);
        assertFalse(p.firstConnection());
        p.onLost(600_000);
        assertEquals(0, p.waitedMs(600_000));
        long[] r = failUntilGiveUp(p, 600_000, REFUSED_MS);
        assertTrue("重连放弃得太早: " + r[0] + "ms", r[0] >= 29_000);
        assertTrue("重连等得太久: " + r[0] + "ms", r[0] <= 31_000);
        // 重连起步快一点（1 秒），之后不超过 3 秒一次
        assertTrue("间隔过大 " + r[2], r[2] <= 3100);
    }

    @Test
    public void reconnectBudgetWhenUnreachable() {
        RetryPolicy p = new RetryPolicy(0);
        p.onConnected(0);
        p.onLost(10_000);
        long[] r = failUntilGiveUp(p, 10_000, TIMEOUT_MS);
        assertTrue("重连放弃得太早: " + r[0] + "ms", r[0] >= 30_000);
        assertTrue("重连等得太久: " + r[0] + "ms", r[0] <= 34_000);
    }

    @Test
    public void budgetResetsAfterSuccessfulConnect() {
        RetryPolicy p = new RetryPolicy(0);
        // 首次连接失败 100 秒后才连上（电视刚开机）
        long t = 0;
        while (t < 100_000) {
            p.onAttemptStart(t);
            t += REFUSED_MS;
            long d = p.onFailure(t);
            assertTrue("首次连接 100 秒内不应放弃，t=" + t, d >= 0);
            t += d;
        }
        p.onAttemptStart(t);
        p.onConnected(t + 20);
        assertFalse(p.firstConnection());
        // 断线：从断线时刻起有完整的 30 秒重连预算，与首次连接用掉的时间无关
        long lost1 = t + 60_000;
        p.onLost(lost1);
        long[] r1 = failUntilGiveUp(p, lost1, REFUSED_MS);
        assertTrue(r1[0] >= 29_000 && r1[0] <= 31_000);

        // 另一条时间线：重连成功后再次断线，预算重新计算
        RetryPolicy q = new RetryPolicy(0);
        q.onConnected(100);
        q.onLost(1_000);
        long t2 = 1_000;
        for (int i = 0; i < 5; i++) {
            q.onAttemptStart(t2);
            t2 += REFUSED_MS;
            t2 += q.onFailure(t2);
        }
        q.onAttemptStart(t2);
        q.onConnected(t2 + 10);
        long lost2 = t2 + 5_000;
        q.onLost(lost2);
        assertEquals(0, q.waitedMs(lost2));
        long[] r2 = failUntilGiveUp(q, lost2, REFUSED_MS);
        assertTrue("第二次断线的预算 " + r2[0], r2[0] >= 29_000 && r2[0] <= 31_000);
    }

    @Test
    public void waitedTimeCountsFromSessionStart() {
        RetryPolicy p = new RetryPolicy(1_000);
        p.onAttemptStart(1_000);
        long d = p.onFailure(1_010);
        assertTrue(d > 0);
        assertEquals(37_000, p.waitedMs(38_000));
    }

    @Test
    public void needConfirmRetriesEverySecondWithinFirstBudget() {
        // 电视正在投另一台手机：等用户在电视上按确认键，约每 1 秒再请求一次（电视端提示最后一次请求 5 秒后消失）
        RetryPolicy p = new RetryPolicy(0);
        long[] r = failUntilGiveUp(p, 0, 15, ConnectFailure.NEED_CONFIRM);
        assertTrue("放弃得太早: " + r[0] + "ms", r[0] >= 119_000 && r[0] <= 121_000);
        assertTrue("尝试次数 " + r[1], r[1] >= 110 && r[1] <= 125);
        assertTrue("间隔过大 " + r[2], r[2] <= 1100);
    }

    @Test
    public void busyRetriesEverySecondWithinBudget() {
        // 电视正在为另一台手机显示确认提示：和 need_confirm 一样约每 1 秒再试，预算不变（首次 120 秒、重连 30 秒）
        RetryPolicy p = new RetryPolicy(0);
        long[] r = failUntilGiveUp(p, 0, 15, ConnectFailure.BUSY);
        assertTrue("放弃得太早: " + r[0] + "ms", r[0] >= 119_000 && r[0] <= 121_000);
        assertTrue("间隔过大 " + r[2], r[2] <= 1100);
        RetryPolicy q = new RetryPolicy(0);
        q.onConnected(0);
        q.onLost(1_000);
        long[] r2 = failUntilGiveUp(q, 1_000, 15, ConnectFailure.BUSY);
        assertTrue(r2[0] >= 29_000 && r2[0] <= 31_000);
        assertTrue("间隔过大 " + r2[2], r2[2] <= 1100);
    }

    @Test
    public void needConfirmWhileReconnectingAlsoEverySecond() {
        RetryPolicy p = new RetryPolicy(0);
        p.onConnected(0);
        p.onLost(1_000);
        long[] r = failUntilGiveUp(p, 1_000, 15, ConnectFailure.NEED_CONFIRM);
        assertTrue(r[0] >= 29_000 && r[0] <= 31_000);
        assertTrue("间隔过大 " + r[2], r[2] <= 1100);
    }

    /** 检视 m2：暂停期间「已等」不增长；下一轮 onLost 解除暂停、从头算。 */
    @Test
    public void pauseFreezesWaited() {
        RetryPolicy p = new RetryPolicy(1000);
        p.onConnected(1000);
        p.onLost(2000);
        p.pause(2500);
        assertEquals(500, p.waitedMs(2500));
        assertEquals(500, p.waitedMs(97_000));
        assertTrue(p.paused());
        p.onLost(100_000);
        assertFalse(p.paused());
        assertEquals(1000, p.waitedMs(101_000));
    }

    private enum Event { BUSY, CONFIRM, DENIED, NETWORK, RETRY, CANCEL, FIRST_CANCEL, CONNECT, LOST }

    /** 按实际拒绝、重试和撤回建模。Prop 会输出可重放的种子和缩减后的事件序列。 */
    @Test public void confirmationRoundProperty() {
        class Round {
            final RetryPolicy policy = new RetryPolicy(0);
            boolean seen, cancelled, connectedBefore;
            long now;
            void apply(Event event) {
                now += 1000;
                boolean alreadySent = seen && cancelled;
                boolean send = false;
                switch (event) {
                    case BUSY:
                    case CONFIRM:
                        seen = true;
                        send = policy.sawRejection(event == Event.BUSY
                                ? Protocol.REASON_BUSY : Protocol.REASON_NEED_CONFIRM);
                        break;
                    case DENIED:
                        send = policy.sawRejection(Protocol.REASON_DENIED);
                        break;
                    case NETWORK:
                        policy.onFailure(now, ConnectFailure.UNREACHABLE);
                        break;
                    case RETRY:
                        policy.onAttemptStart(now);
                        // 撤回只配对在途的应答。仍在排队的请求跨尝试保留。
                        if (cancelled) seen = cancelled = false;
                        break;
                    case CANCEL:
                        cancelled = true;
                        send = policy.withdrawConfirmationRequest();
                        break;
                    case FIRST_CANCEL:
                        if (!connectedBefore) cancelled = true;
                        send = policy.withdrawFirstConfirmationRequest();
                        break;
                    case CONNECT:
                        connectedBefore = true;
                        policy.onConnected(now);
                        seen = cancelled = false;
                        break;
                    case LOST:
                        policy.onLost(now);
                        seen = cancelled = false;
                        break;
                }
                assertEquals(seen && cancelled && !alreadySent, send);
            }
        }
        Prop.stateMachine("confirmation", 500, 100, Round::new, r -> r.pick(Event.values()), Round::apply);
    }

    @Test public void staleCancellationBeforeNextAttempt() {
        RetryPolicy policy = new RetryPolicy(0);
        policy.onConnected(1);
        policy.onLost(2);
        assertFalse(policy.withdrawConfirmationRequest());
        policy.onAttemptStart(3);
        assertFalse(policy.sawConfirmationRequest());
        policy.onAttemptStart(4);
        assertTrue(policy.withdrawConfirmationRequest());
    }

    /** 首连改投的撤回晚到，与重连中用户主动停止有不同的归属。 */
    @Test public void delayedFirstWithdrawalProperty() {
        Prop.forAll("first withdrawal", 100, r -> {
            for (int order = 0; order < 3; order++) {
                RetryPolicy policy = new RetryPolicy(0);
                assertTrue(policy.firstConnection());
                if (r.nextBoolean()) assertFalse(policy.sawConfirmationRequest());
                policy.onConnected(100);
                policy.onLost(101);
                if (order == 0) assertFalse(policy.withdrawFirstConfirmationRequest());
                policy.onAttemptStart(1101);
                if (order == 1) assertFalse(policy.withdrawFirstConfirmationRequest());
                assertFalse(policy.sawConfirmationRequest());
                if (order == 2) assertFalse(policy.withdrawFirstConfirmationRequest());
                assertTrue(policy.withdrawConfirmationRequest());
                assertFalse(policy.withdrawConfirmationRequest());
            }
        });
    }
}
