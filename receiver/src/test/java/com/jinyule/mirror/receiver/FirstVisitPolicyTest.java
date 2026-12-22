package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.Protocol;
import org.junit.Test;

/** 第一次来访要在电视上同意（BEHAVIOR-SPEC 第 51 节）：{@link TakeoverPolicy} 里电视空闲、手机不认识的那一支。 */
public class FirstVisitPolicyTest {
    private static final long S = 1000000L;
    private final TakeoverPolicy p = new TakeoverPolicy();

    private static TakeoverPolicy.Request stranger(String id, String ip) {
        return new TakeoverPolicy.Request(id, "手机" + id, ip, 0, 120000);
    }

    private static TakeoverPolicy.Request known(String id, String ip) {
        return stranger(id, ip).trusted(true);
    }

    private String idle(TakeoverPolicy.Request r, long t) {
        return p.decide(r, null, t).reason;
    }

    @Test
    public void strangerOnIdleTvIsAskedThenAccepted() {
        TakeoverPolicy.Decision d = p.decide(stranger("B", "1.1.1.2"), null, 0);
        assertEquals(Protocol.REASON_NEED_CONFIRM, d.reason);
        assertTrue(d.firstVisit);
        TakeoverPolicy.Prompt q = p.prompt(0);
        assertTrue(q.visible && q.firstVisit);
        assertEquals("手机B", q.name);
        assertTrue(p.approve(q.cycle, 1 * S));
        assertNull(idle(stranger("B", "1.1.1.2"), 2 * S));
        assertFalse(p.promptVisible(2 * S));
    }

    @Test
    public void knownPhoneIsNeverAsked() {
        assertNull(idle(known("A", "1.1.1.1"), 0));
        // 陌生手机的提示正显示着，也不挡认识的手机
        assertEquals(Protocol.REASON_NEED_CONFIRM, idle(stranger("B", "1.1.1.2"), 1 * S));
        assertNull(idle(known("A", "1.1.1.1"), 2 * S));
    }

    @Test
    public void scanningWhilePromptIsUpClosesIt() {
        idle(stranger("B", "1.1.1.2"), 0);
        assertNull("扫了码，下一次请求就带着令牌", idle(known("B", "1.1.1.2"), 1 * S));
        assertFalse(p.promptVisible(1 * S));
    }

    @Test
    public void backDeniesForOneMinuteThenAsksAgain() {
        idle(stranger("B", "1.1.1.2"), 0);
        assertTrue(p.deny(p.prompt(0).cycle, 1 * S));
        TakeoverPolicy.Decision d = p.decide(stranger("B", "1.1.1.2"), null, 31 * S);
        assertEquals(Protocol.REASON_DENIED, d.reason);
        assertTrue(d.firstVisit);
        assertEquals("老手机要按倒数显示，不能是 idle", Protocol.DENY_SCOPE_BUSY, d.denyScope);
        assertEquals(30000, d.retryAfterMs);
        assertFalse(p.promptVisible(31 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, idle(stranger("B", "1.1.1.2"), 62 * S));
        // 被拒以后去扫码，马上能投
        p.deny(p.prompt(62 * S).cycle, 62 * S);
        assertNull(idle(known("B", "1.1.1.2"), 63 * S));
    }

    @Test
    public void afterBackOtherStrangersFromSameIpWaitOneMinute() {
        idle(stranger("B", "1.1.1.2"), 0);
        p.deny(p.prompt(0).cycle, 1 * S);
        assertEquals("换个 id 接着弹", Protocol.REASON_BUSY, idle(stranger("B2", "1.1.1.2"), 2 * S));
        assertFalse(p.promptVisible(2 * S));
        assertEquals("别的 IP 不受影响", Protocol.REASON_NEED_CONFIRM, idle(stranger("C", "1.1.1.3"), 3 * S));
        p.approve(p.prompt(3 * S).cycle, 3 * S);
        assertEquals(Protocol.REASON_NEED_CONFIRM, idle(stranger("B2", "1.1.1.2"), 62 * S));
    }

    @Test
    public void twoStrangersAreAskedOneAfterAnother() {
        assertEquals(Protocol.REASON_NEED_CONFIRM, idle(stranger("B", "1.1.1.2"), 0));
        TakeoverPolicy.Decision c = p.decide(stranger("C", "1.1.1.3"), null, 1 * S);
        assertEquals(Protocol.REASON_BUSY, c.reason);
        assertTrue("排队的也要知道是第一次来访", c.firstVisit);
        assertEquals("手机B", p.promptName());
        int cycleB = p.prompt(1 * S).cycle;
        p.deny(cycleB, 2 * S);
        assertEquals(Protocol.REASON_NEED_CONFIRM, idle(stranger("C", "1.1.1.3"), 3 * S));
        assertFalse("按键只对画面上那一台生效", p.approve(cycleB, 4 * S));
        assertTrue(p.promptVisible(4 * S));
        assertFalse(p.deny(cycleB, 4 * S));
        assertTrue(p.approve(p.prompt(4 * S).cycle, 4 * S));
    }

    @Test
    public void changingIdsCannotFloodTheTv() {
        int shown = 0;
        int last = p.prompt(0).cycle;
        // 每 35 秒换一个 id 和 IP，一直没人理；半小时内没被同意的最多弹 6 次
        for (int i = 0; i < 51; i++) {
            long t = i * 35L * S;
            idle(stranger("X" + i, "1.1.2." + i), t);
            TakeoverPolicy.Prompt q = p.prompt(t);
            if (q.visible && q.cycle != last) {
                shown++;
                last = q.cycle;
            }
        }
        assertEquals(TakeoverPolicy.FIRST_PROMPT_MAX, shown);
        long end = 50 * 35L * S;
        assertEquals(Protocol.REASON_BUSY, idle(stranger("Y", "1.1.1.9"), end));
        assertNull("扫过码的、认识的照样能投", idle(known("Z", "1.1.1.8"), end));
        assertEquals("过了窗口恢复", Protocol.REASON_NEED_CONFIRM,
                idle(stranger("Y", "1.1.1.9"), end + TakeoverPolicy.FIRST_PROMPT_WINDOW_US));
    }

    @Test
    public void approvalResetsTheFloodCounter() {
        for (int i = 0; i < TakeoverPolicy.FIRST_PROMPT_MAX * 2; i++) {
            long t = i * 10L * S;
            assertEquals("第 " + i + " 台", Protocol.REASON_NEED_CONFIRM, idle(stranger("G" + i, "1.1.3." + i), t));
            p.approve(p.prompt(t).cycle, t);
        }
    }

    @Test
    public void unansweredPromptCannotStayForever() {
        long t = 0;
        // 一直说自己还有 2 分钟
        while (t < TakeoverPolicy.FIRST_PROMPT_MAX_SHOW_US) {
            assertEquals(Protocol.REASON_NEED_CONFIRM, idle(stranger("B", "1.1.1.2"), t));
            t += S;
        }
        assertEquals(Protocol.REASON_DENIED, idle(stranger("B", "1.1.1.2"), t + S));
        assertFalse(p.promptVisible(t + S));
    }

    @Test
    public void waitingBudgetEndsThePrompt() {
        idle(new TakeoverPolicy.Request("B", "手机B", "1.1.1.2", 119000, 1500), 0);
        assertTrue(p.promptVisible(0));
        assertEquals(Protocol.REASON_NEED_CONFIRM, idle(new TakeoverPolicy.Request("B", "手机B", "1.1.1.2", 119900, 100), S));
        assertFalse(p.promptVisible(S));
        // 手机上马上再点一次，可以再问
        assertEquals(Protocol.REASON_NEED_CONFIRM, idle(stranger("B", "1.1.1.2"), 3 * S));
        assertTrue(p.promptVisible(3 * S));
    }

    @Test
    public void takeoverApprovalIsNotAskedAgainWhenTvBecomesIdle() {
        assertFalse(p.decide(stranger("B", "1.1.1.2"), "A", 0).firstVisit);
        assertTrue(p.approve(1 * S));
        assertNull("按过确认以后原来那台刚好停了", idle(stranger("B", "1.1.1.2"), 2 * S));
    }

    @Test
    public void takeoverPromptBecomesFirstVisitWhenTvBecomesIdle() {
        p.decide(stranger("B", "1.1.1.2"), "A", 0);
        int takeoverCycle = p.prompt(0).cycle;
        assertFalse(p.prompt(0).firstVisit);
        assertEquals(Protocol.REASON_NEED_CONFIRM, idle(stranger("B", "1.1.1.2"), 1 * S));
        assertTrue(p.prompt(1 * S).firstVisit);
        assertNotEquals("换了问法算新的一轮", takeoverCycle, p.prompt(1 * S).cycle);
        // 反过来：问到一半，认识的手机开始投了
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(stranger("B", "1.1.1.2"), "A", 2 * S).reason);
        assertFalse(p.prompt(2 * S).firstVisit);
    }

    @Test
    public void takeoverDenialStillHoldsForStrangerOnIdleTv() {
        p.decide(stranger("B", "1.1.1.2"), "A", 0);
        p.deny(1 * S);
        assertEquals(Protocol.REASON_DENIED, idle(stranger("B", "1.1.1.2"), 2 * S));
        assertNull("认识的手机和以前一样：那台停了就能直接连", idle(known("B", "1.1.1.2"), 3 * S));
    }

    @Test
    public void impostorWithCopiedIdIsAnotherDevice() {
        TakeoverPolicy.Request fake = stranger("A", "1.1.1.66").disputed(true);
        assertEquals("不能顶掉正在投的真手机", Protocol.REASON_NEED_CONFIRM, p.decide(fake, "A", 0).reason);
        p.deny(1 * S);
        assertNull("拒绝冒名的不连累真手机", p.decide(known("A", "1.1.1.1"), "A", 2 * S).reason);
        assertNull(idle(known("A", "1.1.1.1"), 3 * S));
        assertEquals(Protocol.REASON_DENIED, idle(fake, 4 * S));
    }

    @Test
    public void approvingImpostorKeyDoesNotOpenOtherIps() {
        TakeoverPolicy.Request fake = stranger("A", "1.1.1.66").disputed(true);
        idle(fake, 0);
        p.approve(p.prompt(0).cycle, S);
        assertNotNull(idle(stranger("A", "1.1.1.67").disputed(true), 2 * S));
        assertNull(idle(fake, 3 * S));
    }

    @Test
    public void phoneCancelClosesPrompt() {
        idle(stranger("B", "1.1.1.2"), 0);
        assertTrue(p.cancel("B", "1.1.1.2", S));
        assertFalse(p.promptVisible(S));
        idle(stranger("A", "1.1.1.66").disputed(true), 2 * S);
        assertFalse("别的 IP 撤不掉", p.cancel("A", "1.1.1.1", 3 * S));
        assertTrue(p.promptVisible(3 * S));
        assertTrue(p.cancel("A", "1.1.1.66", 3 * S));
        assertFalse(p.promptVisible(3 * S));
    }

    @Test
    public void lostAckKeepsTheApproval() {
        idle(stranger("B", "1.1.1.2"), 0);
        p.approve(p.prompt(0).cycle, 1 * S);
        TakeoverPolicy.Request r = stranger("B", "1.1.1.2");
        TakeoverPolicy.Decision d = p.decide(r, null, 2 * S);
        assertTrue(d.accepted());
        p.settle("B", "1.1.1.2");
        // 会话建起来了，但一条手机消息都没等到就断了
        p.restoreApproval(d, 3 * S);
        assertNull(idle(stranger("B", "1.1.1.2"), 4 * S));
        p.restoreApproval(d, 70 * S);
        assertEquals("过了批准的 60 秒不再还", Protocol.REASON_NEED_CONFIRM, idle(stranger("B", "1.1.1.2"), 71 * S));
    }

    @Test
    public void heldBackWhilePairingCodeIsUp() {
        TakeoverPolicy.Decision d = p.decide(stranger("B", "1.1.1.2").hold(true), null, 0);
        assertEquals(Protocol.REASON_BUSY, d.reason);
        assertFalse(p.promptVisible(0));
        assertEquals(Protocol.REASON_NEED_CONFIRM, idle(stranger("B", "1.1.1.2"), S));
    }

    @Test
    public void forgettingDropsPendingApprovals() {
        idle(stranger("B", "1.1.1.2"), 0);
        p.approve(p.prompt(0).cycle, S);
        p.forgetApprovals();
        assertEquals(Protocol.REASON_NEED_CONFIRM, idle(stranger("B", "1.1.1.2"), 2 * S));
    }

    /** 按来源 IP 记的同意，只给当时那个 id 用。 */
    @Test
    public void approvalByIpIsTiedToTheAskedId() {
        idle(stranger("", "1.1.1.9"), 0);
        p.approve(p.prompt(0).cycle, S);
        TakeoverPolicy.Request fake = stranger("A", "1.1.1.9").disputed(true);
        assertNotNull(idle(fake, 2 * S));
        TakeoverPolicy.Decision d = p.decide(stranger("", "1.1.1.9"), null, 3 * S);
        assertTrue(d.accepted());
        p.refund(d.key, 4 * S);
        assertNotNull("退还以后也一样", idle(fake, 5 * S));
        assertNull(idle(stranger("", "1.1.1.9"), 6 * S));
    }

    /** 提示是给没有 id 的那台弹的：同一 IP 上抄 id 的来请求，只能排队，不能替它续着。 */
    @Test
    public void impostorOnSameIpDoesNotShareThePrompt() {
        idle(stranger("", "1.1.1.9"), 0);
        assertEquals(Protocol.REASON_BUSY, idle(stranger("A", "1.1.1.9").disputed(true), S));
        assertFalse(p.promptVisible(6 * S));
    }

    private boolean scanOnly(TakeoverPolicy.Request r, long t) {
        TakeoverPolicy.Decision d = p.decide(r, null, t);
        assertEquals(Protocol.REASON_BUSY, d.reason);
        return d.scanOnly;
    }

    /** 限频用完：等到手机放弃也不会问，要说「只能扫码」。快恢复时又变回排队。 */
    @Test
    public void floodLimitTellsPhoneToScan() {
        for (int i = 0; i < TakeoverPolicy.FIRST_PROMPT_MAX; i++) {
            assertEquals(Protocol.REASON_NEED_CONFIRM, idle(stranger("X" + i, "1.1.2." + i), i * 10L * S));
        }
        assertFalse("还有提示亮着，同意了就能问到", scanOnly(stranger("Y", "1.1.1.9"), 51 * S));
        assertTrue(scanOnly(stranger("Y", "1.1.1.9"), 60 * S));
        long back = TakeoverPolicy.FIRST_PROMPT_WINDOW_US;
        assertTrue(scanOnly(stranger("Y", "1.1.1.9"), back - 121 * S));
        assertFalse("它放弃之前能问到", scanOnly(stranger("Y", "1.1.1.9"), back - 100 * S));
        assertTrue("老手机按 2 分钟算",
                scanOnly(new TakeoverPolicy.Request("Z", "手机", "1.1.1.8", -1, -1), back - 120 * S));
        assertFalse("老手机也等得到",
                scanOnly(new TakeoverPolicy.Request("Z", "手机", "1.1.1.8", -1, -1), back - 119 * S));
    }

    /** 同一 IP 刚被拒：1 分钟内能轮到的算排队，等不到的说只能扫码。 */
    @Test
    public void ipHoldIsQueueWhenPhoneCanWaitItOut() {
        idle(stranger("B", "1.1.1.2"), 0);
        p.deny(p.prompt(0).cycle, 0);
        assertFalse(scanOnly(stranger("B2", "1.1.1.2"), S));
        assertTrue(scanOnly(new TakeoverPolicy.Request("B3", "手机", "1.1.1.2", 90000, 30000), S));
    }

    /** 同一 IP 30 秒内只给一台弹：前一台没人理，后一台等不到 30 秒的说只能扫码。 */
    @Test
    public void ipIntervalIsQueueOnlyWhenPhoneCanWaitItOut() {
        idle(stranger("B", "1.1.1.2"), 0);
        assertFalse(p.promptVisible(10 * S));
        assertTrue(scanOnly(new TakeoverPolicy.Request("B2", "手机", "1.1.1.2", 105000, 15000), 10 * S));
        assertFalse(scanOnly(new TakeoverPolicy.Request("B3", "手机", "1.1.1.2", 95000, 25000), 10 * S));
    }

    @Test
    public void pairingCodeAndTakeoverAreNeverScanOnly() {
        assertFalse(scanOnly(stranger("B", "1.1.1.2").hold(true), 0));
        p.decide(stranger("B", "1.1.1.2"), "A", S);
        assertFalse(p.decide(stranger("C", "1.1.1.3"), "A", S).scanOnly);
        assertFalse(p.decide(stranger("B", "1.1.1.2"), null, 2 * S).scanOnly);
    }
}
