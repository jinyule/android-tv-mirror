package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.Protocol;
import org.junit.Test;

/** 换手机要在电视上确认（DESIGN 第 4 节，用户决定 2026-12-17）。 */
public class TakeoverPolicyTest {
    private static final long S = 1000000L;

    @Test
    public void idleTvAcceptsAnyone() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertNull(decide(p, "A", "手机A", "1.1.1.1", null, 0));
        assertNull("缺 id 也直接接受", decide(p, "", "testsender", "1.1.1.1", null, 0));
    }

    @Test
    public void sameIdReconnectAccepted() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertNull(decide(p, "A", "手机A", "1.1.1.1", "A", 0));
        assertNull("IP 变了也按 id 认", decide(p, "A", "手机A", "1.1.1.9", "A", 0));
        assertFalse(p.promptVisible(0));
    }

    @Test
    public void otherPhoneNeedsConfirmAndShowsPrompt() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "B", "手机B", "1.1.1.2", "A", 10 * S));
        assertTrue(p.promptVisible(10 * S));
        assertEquals("手机B", p.promptName());
        // 手机每秒重试，提示一直显示；最后一次请求 5 秒后消失
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "B", "手机B", "1.1.1.2", "A", 13 * S));
        assertTrue(p.promptVisible(17 * S));
        assertFalse(p.promptVisible(18 * S + 1));
    }

    @Test
    public void missingIdIsAlwaysADifferentDevice() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertEquals("当前会话缺 id、新连接也缺 id：仍按不同设备", Protocol.REASON_NEED_CONFIRM,
                decide(p, "", "testsender", "1.1.1.2", "", 0));
    }

    @Test
    public void approveAcceptsNextRequestWithin60s() {
        TakeoverPolicy p = new TakeoverPolicy();
        decide(p, "B", "手机B", "1.1.1.2", "A", 0);
        assertTrue(p.approve(1 * S));
        assertFalse("批准后提示消失", p.promptVisible(1 * S));
        assertNull(decide(p, "B", "手机B", "1.1.1.2", "A", 2 * S));
        assertFalse("没有提示时确认键不算", p.approve(3 * S));
    }

    @Test
    public void approvalExpiresAfter60s() {
        TakeoverPolicy p = new TakeoverPolicy();
        decide(p, "B", "手机B", "1.1.1.2", "A", 0);
        p.approve(0);
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "B", "手机B", "1.1.1.2", "A", 61 * S));
    }

    @Test
    public void approvalIsForThatIdOnly() {
        TakeoverPolicy p = new TakeoverPolicy();
        decide(p, "B", "手机B", "1.1.1.2", "A", 0);
        p.approve(0);
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "C", "手机C", "1.1.1.3", "A", 1 * S));
    }

    @Test
    public void denyRejectsFor60s() {
        TakeoverPolicy p = new TakeoverPolicy();
        decide(p, "B", "手机B", "1.1.1.2", "A", 0);
        assertTrue(p.deny(1 * S));
        assertFalse(p.promptVisible(1 * S));
        assertEquals(Protocol.REASON_DENIED, decide(p, "B", "手机B", "1.1.1.2", "A", 30 * S));
        assertFalse("被拒期间的请求不再弹提示", p.promptVisible(30 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "B", "手机B", "1.1.1.2", "A", 62 * S));
    }

    @Test
    public void idLessDevicesKeyedByAddress() {
        TakeoverPolicy p = new TakeoverPolicy();
        decide(p, "", "testsender", "1.1.1.2", "A", 0);
        p.approve(0);
        assertEquals("另一台没有 id 的设备不沾光", Protocol.REASON_NEED_CONFIRM,
                decide(p, "", "testsender", "1.1.1.3", "A", 1 * S));
        p.approve(1 * S);
        assertNull(decide(p, "", "testsender", "1.1.1.3", "A", 2 * S));
    }

    // ---------------- 第七轮：Fable 复检 N3/N4/N5 ----------------

    @Test
    public void promptNameIsSanitizedAndTruncated() {
        TakeoverPolicy p = new TakeoverPolicy();
        StringBuilder longName = new StringBuilder("恶意\n设备\r\t");
        for (int i = 0; i < 200; i++) longName.append('长');
        decide(p, "B", longName.toString(), "1.1.1.2", "A", 0);
        String n = p.promptName();
        assertFalse("不能有换行", n.contains("\n") || n.contains("\r") || n.contains("\t"));
        assertTrue("截到 30 字以内（加省略号），实际 " + n.length(), n.codePointCount(0, n.length()) <= 31);
        assertTrue(n.startsWith("恶意 设备"));
    }

    @Test
    public void sameIpCannotSpawnNewPromptsRapidly() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "X1", "x", "1.1.1.9", "A", 0));
        assertTrue(p.promptVisible(0));
        // 提示过期后，同一 IP 换一个新 id 再来：30 秒内不弹新提示，回 busy（R2：手机不能以为电视上有它的提示）
        assertEquals(Protocol.REASON_BUSY, decide(p, "X2", "x", "1.1.1.9", "A", 10 * S));
        assertFalse("同一 IP 30 秒内不能换 id 刷新提示", p.promptVisible(10 * S));
        // 同一设备（同 id）继续请求可以重新弹
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "X1", "x", "1.1.1.9", "A", 12 * S));
        assertTrue(p.promptVisible(12 * S));
        // 别的 IP 不受影响（提示过期后）
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "Y", "y", "1.1.1.8", "A", 20 * S));
        assertTrue(p.promptVisible(20 * S));
        assertEquals("y", p.promptName());
        // 30 秒后同一 IP 的新 id 可以再弹
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "X3", "x3", "1.1.1.9", "A", 41 * S));
        assertTrue(p.promptVisible(41 * S));
        assertEquals("x3", p.promptName());
    }

    @Test
    public void promptKeepsFirstRequesterWhileVisible() {
        TakeoverPolicy p = new TakeoverPolicy();
        decide(p, "B", "手机B", "1.1.1.2", "A", 0);
        // 另一台设备冒用同样的名字来抢
        assertEquals(Protocol.REASON_BUSY, decide(p, "C", "手机B", "1.1.1.3", "A", 1 * S));
        assertTrue(p.approve(2 * S));
        assertNull("批准的是第一个请求者", decide(p, "B", "手机B", "1.1.1.2", "A", 3 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "C", "手机B", "1.1.1.3", "A", 3 * S));
    }

    /** R2：提示显示的是别的设备时回 busy；提示的主人继续回 need_confirm；提示结束后 busy 的设备再来弹自己的提示。 */
    @Test
    public void otherDeviceGetsBusyWhilePromptShowsSomeoneElse() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "B", "手机B", "1.1.1.2", "A", 0));
        assertEquals(Protocol.REASON_BUSY, decide(p, "C", "手机C", "1.1.1.3", "A", 1 * S));
        assertEquals("busy 不换提示", "手机B", p.promptName());
        assertEquals("提示的主人重试仍是 need_confirm",
                Protocol.REASON_NEED_CONFIRM, decide(p, "B", "手机B", "1.1.1.2", "A", 2 * S));
        assertEquals(Protocol.REASON_BUSY, decide(p, "C", "手机C", "1.1.1.3", "A", 3 * S));
        // B 停止请求，5 秒后提示消失；C 的下一次请求弹自己的提示
        assertFalse(p.promptVisible(8 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "C", "手机C", "1.1.1.3", "A", 8 * S));
        assertTrue(p.promptVisible(8 * S));
        assertEquals("手机C", p.promptName());
        // 拒绝优先于 busy：被拒的设备在别人的提示期间仍回 denied
        assertTrue(p.deny(9 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "B", "手机B", "1.1.1.2", "A", 10 * S));
        assertEquals(Protocol.REASON_DENIED, decide(p, "C", "手机C", "1.1.1.3", "A", 11 * S));
    }

    /** 风格 3：reset 之后 promptName 也不能是 null（界面直接拿来拼字符串）。 */
    @Test
    public void resetKeepsPromptNameNonNull() {
        TakeoverPolicy p = new TakeoverPolicy();
        decide(p, "B", "手机B", "1.1.1.2", "A", 0);
        p.reset();
        assertNotNull(p.promptName());
        assertFalse(p.promptVisible(0));
        assertEquals("reset 后限频也清掉", Protocol.REASON_NEED_CONFIRM, decide(p, "X", "x", "1.1.1.2", "A", 1 * S));
    }

    @Test
    public void refundRestoresConsumedApproval() {
        TakeoverPolicy p = new TakeoverPolicy();
        decide(p, "B", "手机B", "1.1.1.2", "A", 0);
        p.approve(0);
        assertNull(decide(p, "B", "手机B", "1.1.1.2", "A", 1 * S));
        // HELLO_ACK 没发出去：退还批准，手机重试不用再确认
        p.refund("B", "1.1.1.2", 2 * S);
        assertNull(decide(p, "B", "手机B", "1.1.1.2", "A", 3 * S));
        // 退还的批准仍在原来的 60 秒有效期内
        p.refund("B", "1.1.1.2", 4 * S);
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "B", "手机B", "1.1.1.2", "A", 61 * S));
    }

    // ---------------- UI 重设计第 1 轮：A6 / A15 / A26 / §1.3 ----------------

    private static TakeoverPolicy.Request req(String id, String ip, long waitMs, long waitLeftMs) {
        return new TakeoverPolicy.Request(id, "手机" + id, ip, waitMs, waitLeftMs).trusted(true);
    }

    private static TakeoverPolicy.Request req(String id, String ip) {
        return req(id, ip, -1, -1);
    }

    /** A6：没带 waitMs（老手机）时，起点是本请求周期里第一次看到它的时刻——busy 的请求也算。 */
    @Test
    public void promptStartCountsBusyRequestsForOldPhones() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2"), "A", 0);
        assertEquals(Protocol.REASON_BUSY, p.decide(req("C", "1.1.1.3"), "A", 2 * S).reason);
        assertEquals(Protocol.REASON_BUSY, p.decide(req("C", "1.1.1.3"), "A", 3 * S).reason);
        // B 停止请求，提示 5 秒后消失；C 下一次请求弹自己的提示，起点是它第一次（busy）请求的 2 秒
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(req("C", "1.1.1.3"), "A", 6 * S).reason);
        TakeoverPolicy.Prompt pr = p.prompt(6 * S);
        assertTrue(pr.visible);
        assertEquals("手机C", pr.name);
        assertEquals(2 * S, pr.startUs);
        assertEquals("电视上开始显示的时刻（A7 的 8 秒从这里算）", 6 * S, pr.shownAtUs);
        assertEquals("老手机不知道截止时刻", -1, pr.deadlineUs);
    }

    /** A6：带 waitMs 时用手机算的起点；差 ≥1 秒才修正（避免数字来回跳）。 */
    @Test
    public void promptStartFollowsPhoneWaitMs() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2", 14000, 100000), "A", 20 * S);
        assertEquals(6 * S, p.prompt(20 * S).startUs);
        // 一秒后手机说已等 15.5 秒（与已显示差 0.5 秒）：不修正
        p.decide(req("B", "1.1.1.2", 15500, 98500), "A", 21 * S);
        assertEquals(6 * S, p.prompt(21 * S).startUs);
        // 说已等 17 秒（差 2 秒）：修正
        p.decide(req("B", "1.1.1.2", 17000, 97000), "A", 22 * S);
        assertEquals(5 * S, p.prompt(22 * S).startUs);
        assertEquals("截止取最新一次", 22 * S + 97 * S, p.prompt(22 * S).deadlineUs);
    }

    /** A6：到了手机预算截止 + 1.5 秒就立即收起，不用再等 5 秒。 */
    @Test
    public void promptHidesAtDeadlinePlusGrace() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2", 0, 3000), "A", 0);
        assertTrue(p.promptVisible(4 * S));
        assertTrue(p.promptVisible(4500000L));
        assertFalse(p.promptVisible(4500001L));
    }

    /** A6：超范围的 waitMs / waitLeftMs 被钳住，负数当作没带。 */
    @Test
    public void waitFieldsClamped() {
        TakeoverPolicy.Request r = req("B", "1.1.1.2", 99999999L, 99999999L);
        assertEquals(Protocol.MAX_WAIT_MS, r.waitMs);
        assertEquals(Protocol.MAX_WAIT_LEFT_MS, r.waitLeftMs);
        TakeoverPolicy.Request old = req("B", "1.1.1.2", -5, -1);
        assertEquals(-1, old.waitMs);
        assertEquals(-1, old.waitLeftMs);
    }

    /** A6 / n8：waitLeftMs ≤ 1000 的请求照常回 need_confirm 但不弹提示；已显示的立即收起并结束请求周期。 */
    @Test
    public void almostOverBudgetDoesNotPromptAndEndsCycle() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(req("B", "1.1.1.2", 119500, 500), "A", 0).reason);
        assertFalse("不弹提示", p.promptVisible(0));

        TakeoverPolicy q = new TakeoverPolicy();
        q.decide(req("B", "1.1.1.2", 100000, 20000), "A", 0);
        assertEquals(Protocol.REASON_BUSY, q.decide(req("C", "1.1.1.3"), "A", 1 * S).reason);
        assertEquals(Protocol.REASON_NEED_CONFIRM, q.decide(req("B", "1.1.1.2", 119000, 1000), "A", 2 * S).reason);
        assertFalse("已显示的立即收起", q.promptVisible(2 * S));
        assertEquals("周期结束、promptKey 清掉：排队的手机下一次请求就弹自己的提示",
                Protocol.REASON_NEED_CONFIRM, q.decide(req("C", "1.1.1.3"), "A", 3 * S).reason);
        assertEquals("手机C", q.prompt(3 * S).name);
    }

    /** A26：每一个 denied 都带 denyScope + retryAfterMs（按返回拒绝 = busy + 60 秒窗口的剩余）。 */
    @Test
    public void deniedCarriesScopeAndRemaining() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2"), "A", 0);
        assertTrue(p.deny(1 * S));
        TakeoverPolicy.Decision d = p.decide(req("B", "1.1.1.2"), "A", 41 * S);
        assertTrue(d.denied());
        assertEquals(Protocol.DENY_SCOPE_BUSY, d.denyScope);
        assertEquals(20000, d.retryAfterMs);
        assertEquals("id:B", d.key);
        assertNull("接受和 need_confirm 不带 scope", p.decide(req("C", "1.1.1.3"), "A", 42 * S).denyScope);
        assertEquals(60000, TakeoverPolicy.clampRetryAfter(90000));
        assertEquals(0, TakeoverPolicy.clampRetryAfter(-5));
    }

    /** A15 对象 1：正在显示提示的手机；电视空闲时也拒绝（idle、0），送达一次即清，之后空闲时直接接受。 */
    @Test
    public void tvExitDeniesPromptedPhoneEvenWhenIdleUntilDelivered() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2"), "A", 0);
        assertEquals(1, p.onTvExit(1 * S).size());
        assertFalse("提示收起", p.promptVisible(1 * S));
        TakeoverPolicy.Decision d = p.decide(req("B", "1.1.1.2"), null, 2 * S);
        assertTrue("电视空闲也拒绝", d.denied());
        assertEquals(Protocol.DENY_SCOPE_IDLE, d.denyScope);
        assertEquals(0, d.retryAfterMs);
        // 没送达（写出失败）：标记还在，下一次仍拒
        assertTrue(p.decide(req("B", "1.1.1.2"), null, 3 * S).denied());
        p.onDenyDelivered(d.key);
        assertFalse(p.hasExitDenied("B", "1.1.1.2"));
        assertNull("送达后电视空闲时直接接受", p.decide(req("B", "1.1.1.2"), null, 4 * S).reason);
    }

    /** A15：电视又在投别的手机时，离开拒绝回 busy + 60 秒拒绝的剩余。 */
    @Test
    public void tvExitDenialWhileBusyCarriesRemaining() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2"), "A", 0);
        p.onTvExit(1 * S);
        TakeoverPolicy.Decision d = p.decide(req("B", "1.1.1.2"), "C", 11 * S);
        assertTrue(d.denied());
        assertEquals(Protocol.DENY_SCOPE_BUSY, d.denyScope);
        assertEquals(50000, d.retryAfterMs);
        p.onDenyDelivered(d.key);
        // 标记清了，60 秒拒绝窗口仍在：电视在投别的手机时继续 busy 拒绝，空闲时接受
        assertEquals(Protocol.DENY_SCOPE_BUSY, p.decide(req("B", "1.1.1.2"), "C", 12 * S).denyScope);
        assertNull(p.decide(req("B", "1.1.1.2"), null, 13 * S).reason);
    }

    /** A15 对象 2：最近 5 秒内收到 busy 的手机（排队中）；5 秒前的不算。 */
    @Test
    public void tvExitDeniesRecentlyBusyPhones() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2"), "A", 0);
        assertEquals(Protocol.REASON_BUSY, p.decide(req("C", "1.1.1.3"), "A", 1 * S).reason);
        assertEquals(Protocol.REASON_BUSY, p.decide(req("D", "1.1.1.4"), "A", 3 * S).reason);
        p.decide(req("B", "1.1.1.2"), "A", 6 * S);
        java.util.Set<String> keys = p.onTvExit(7 * S);
        assertTrue(keys.contains("id:B"));
        assertTrue("3 秒时 busy 的 D 在 5 秒内", keys.contains("id:D"));
        assertFalse("1 秒时 busy 的 C 已超过 5 秒", keys.contains("id:C"));
        assertTrue(p.decide(req("D", "1.1.1.4"), null, 8 * S).denied());
        assertNull(p.decide(req("C", "1.1.1.3"), null, 8 * S).reason);
    }

    /** A15 对象 3：已批准还没连上（approvedUntil）和正在接管（consumedUntil）的手机：批准作废，记为拒绝。 */
    @Test
    public void tvExitRevokesApprovals() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2"), "A", 0);
        assertTrue(p.approve(1 * S));
        p.decide(req("C", "1.1.1.3"), "A", 2 * S);
        assertTrue(p.approve(2 * S));
        assertNull("C 被接受（消费了批准，正在接管）", p.decide(req("C", "1.1.1.3"), "A", 3 * S).reason);
        java.util.Set<String> keys = p.onTvExit(4 * S);
        assertTrue(keys.contains("id:B"));
        assertTrue(keys.contains("id:C"));
        assertTrue(p.decide(req("B", "1.1.1.2"), null, 5 * S).denied());
        // 接管失败退还批准也不能复活
        p.refund("C", "1.1.1.3", 5 * S);
        assertTrue(p.decide(req("C", "1.1.1.3"), "X", 6 * S).denied());
    }

    /** A15 上限：送达不了时，带 waitLeftMs 的按「最近一次 waitLeftMs + 2 秒」，老手机 120 秒。 */
    @Test
    public void tvExitMarkCaps() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2", 30000, 20000), "A", 0);
        p.onTvExit(1 * S);
        assertTrue(p.decide(req("B", "1.1.1.2"), null, 22 * S).denied());
        assertNull("20 + 2 秒后标记过期", p.decide(req("B", "1.1.1.2"), null, 23 * S + 1).reason);

        TakeoverPolicy old = new TakeoverPolicy();
        old.decide(req("B", "1.1.1.2"), "A", 0);
        old.onTvExit(1 * S);
        assertTrue(old.decide(req("B", "1.1.1.2"), null, 120 * S).denied());
        assertNull(old.decide(req("B", "1.1.1.2"), null, 121 * S + 1).reason);
    }

    /** A15：按返回拒绝 / 按确认允许不触发离开拒绝；没有等待中的手机时 onTvExit 什么都不记。 */
    @Test
    public void tvExitWithNobodyWaitingDoesNothing() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertTrue(p.onTvExit(0).isEmpty());
        p.decide(req("B", "1.1.1.2"), "A", 0);
        assertTrue("提示已消失（5 秒没再请求）的不算", p.onTvExit(10 * S).isEmpty());
        assertNull(p.decide(req("B", "1.1.1.2"), null, 11 * S).reason);
    }

    /** §1.3：用户按过确认的提示清掉该来源 IP 的限频——NAT 后面的另一台手机立即能弹自己的提示。 */
    @Test
    public void handledPromptClearsIpLimit() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "10.0.0.2"), "A", 0);
        assertTrue(p.approve(1 * S));
        assertNull(p.decide(req("B", "10.0.0.2"), "A", 2 * S).reason);
        // 现在 B 在投；同一 NAT 后面的 A 想抢回来
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(req("A", "10.0.0.2"), "B", 5 * S).reason);
        assertTrue(p.promptVisible(5 * S));
        assertEquals("手机A", p.promptName());
        // 按返回拒绝同理
        assertTrue(p.deny(6 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(req("E", "10.0.0.2"), "B", 7 * S).reason);
    }

    /** §1.3：没人处理、超时消失的提示照旧限频 30 秒（防不停换 id 刷屏）。 */
    @Test
    public void unhandledPromptKeepsIpLimit() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "10.0.0.2"), "A", 0);
        assertFalse(p.promptVisible(6 * S));
        assertEquals(Protocol.REASON_BUSY, p.decide(req("X", "10.0.0.2"), "A", 6 * S).reason);
        assertFalse(p.promptVisible(6 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(req("X", "10.0.0.2"), "A", 31 * S).reason);
    }

    /** A7：同一台手机的新一轮请求（上一轮已消失）是新的提示周期，界面重新从居中开始。 */
    @Test
    public void newRoundIsNewCycle() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2"), "A", 0);
        int c1 = p.prompt(0).cycle;
        p.decide(req("B", "1.1.1.2"), "A", 2 * S);
        assertEquals("同一轮里重试不换周期", c1, p.prompt(2 * S).cycle);
        p.decide(req("B", "1.1.1.2"), "A", 20 * S);
        assertNotEquals(c1, p.prompt(20 * S).cycle);
        assertEquals(20 * S, p.prompt(20 * S).shownAtUs);
        assertEquals("新一轮从头算", 20 * S, p.prompt(20 * S).startUs);
    }

    // ---------------- 修改轮：Fable 检视 M1 / m1 / m2 / m5 / m6、观察 1 ----------------

    private static TakeoverPolicy.Request nat(String id, long waitLeftMs) {
        return new TakeoverPolicy.Request(id, "手机" + id, "10.0.0.2", waitLeftMs < 0 ? -1 : 5000, waitLeftMs).trusted(true);
    }

    /** M1（检视 m1a）：A 在投、B 的提示在显示；A 结束后电视空闲，B 被直接接受——提示收起。 */
    @Test
    public void promptClearedWhenPromptedPhoneAcceptedWhileIdle() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(nat("B", -1), "A", 10 * S).reason);
        assertTrue(p.promptVisible(10 * S));
        assertTrue(p.decide(nat("B", -1), null, 11 * S).accepted());
        assertFalse("B 已经是当前会话，它的换手机提示不应再显示", p.promptVisible(11 * S + 1));
    }

    /** M1（检视 m1b）：B 接上后 2 秒按返回是「取消这次投屏」，不是「拒绝换手机」。 */
    @Test
    public void backKeyOnNewSessionNotHijackedByStalePrompt() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(nat("B", -1), "A", 10 * S);
        assertTrue(p.decide(nat("B", -1), null, 11 * S).accepted());
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机B", false, false, 11000);
        PlayerKeys.Action a = PlayerKeys.decide(PlayerKeys.Key.BACK, m.keyState(p.promptVisible(13 * S)));
        assertEquals("首帧前按返回应是取消这次投屏", PlayerKeys.Action.CANCEL_SESSION, a);
    }

    /** M1（检视 m1c）：B 接上后 2 秒按主页键，没有人在等待，不记任何拒绝。 */
    @Test
    public void tvExitDoesNotMarkPhoneAcceptedThroughStalePrompt() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(nat("B", -1), "A", 10 * S);
        assertTrue(p.decide(nat("B", -1), null, 11 * S).accepted());
        java.util.Set<String> marked = p.onTvExit(13 * S);
        assertTrue("没有人在等待，不应记任何拒绝：" + marked, marked.isEmpty());
    }

    /** m1：已批准的 B 在电视空闲时接入（批准没被消费），之后按主页键，B 不被记成拒绝。 */
    @Test
    public void unconsumedApprovalDroppedWhenAcceptedWhileIdle() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(nat("B", -1), "A", 0);
        assertTrue(p.approve(1 * S));
        assertTrue(p.decide(nat("B", -1), null, 2 * S).accepted());
        p.onTvExit(40 * S);
        assertFalse("B 是当前会话，不是等待中的手机", p.hasExitDenied("B", "10.0.0.2"));
    }

    /** m1：排队（busy）的 C 在电视空闲时接入，5 秒内按主页键，C 不被记成拒绝。 */
    @Test
    public void busyRecordDroppedWhenAcceptedWhileIdle() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(new TakeoverPolicy.Request("B", "手机B", "10.0.0.2", -1, -1).trusted(true), "A", 0);
        assertEquals(Protocol.REASON_BUSY,
                p.decide(new TakeoverPolicy.Request("C", "手机C", "10.0.0.3", -1, -1).trusted(true), "A", 1 * S).reason);
        assertTrue(p.decide(new TakeoverPolicy.Request("C", "手机C", "10.0.0.3", -1, -1).trusted(true), null, 2 * S).accepted());
        p.onTvExit(4 * S);
        assertFalse("C 是当前会话", p.hasExitDenied("C", "10.0.0.3"));
    }

    /** m1 保险：onTvExit 收到当前会话的 key，三类对象里都排除它（即使它恰好还在 busy 记录里）。 */
    @Test
    public void tvExitExcludesCurrentKey() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2"), "A", 0);
        assertEquals(Protocol.REASON_BUSY, p.decide(req("C", "1.1.1.3"), "A", 1 * S).reason);
        java.util.Set<String> keys = p.onTvExit(2 * S, new TakeoverPolicy.Current("id:C", true, false));
        assertEquals(java.util.Collections.singleton("id:B"), keys);
        assertFalse(p.hasExitDenied("C", "1.1.1.3"));
    }

    /** m2（检视）：已批准还没连上的新手机，上限是最近一次 waitLeftMs + 2 秒，不是 120 秒。 */
    @Test
    public void approvedPhoneCapUsesWaitLeft() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(nat("B", 20000), "A", 0);
        assertTrue(p.approve(1 * S));
        p.onTvExit(2 * S);
        assertTrue(p.hasExitDenied("B", "10.0.0.2"));
        assertTrue("上限 waitLeftMs + 2 秒后应直接接受", p.decide(nat("B", 120000), null, 30 * S).accepted());
    }

    /** m2：正在接管（consumedUntil）的新手机同理。 */
    @Test
    public void consumedPhoneCapUsesWaitLeft() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(nat("B", 20000), "A", 0);
        assertTrue(p.approve(1 * S));
        assertTrue("消费批准，正在接管", p.decide(nat("B", 18000), "A", 2 * S).accepted());
        p.onTvExit(3 * S);
        assertTrue(p.decide(nat("B", 100000), null, 22 * S).denied());
        assertTrue("最近一次 waitLeftMs=18 秒 + 2 秒", p.decide(nat("B", 100000), null, 23 * S + 1).accepted());
    }

    /** m5-4：预算将尽的请求，提示属于另一台手机时回 busy，不动别人的提示。 */
    @Test
    public void almostOverWhilePromptBelongsToAnother() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2", 1000, 60000), "A", 0);
        assertEquals(Protocol.REASON_BUSY, p.decide(req("C", "1.1.1.3", 119500, 500), "A", 1 * S).reason);
        assertTrue("B 的提示照常显示", p.promptVisible(1 * S));
        assertEquals("手机B", p.promptName());
    }

    /** m5-5：带「空闲时也拒绝」标记的手机以同 id 连回当前会话（断线重连）直接接受。 */
    @Test
    public void exitDeniedKeyReconnectingAsCurrentIsAccepted() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(req("B", "1.1.1.2"), "A", 0);
        p.onTvExit(1 * S);
        assertTrue(p.hasExitDenied("B", "1.1.1.2"));
        assertTrue(p.decide(req("B", "1.1.1.9"), "B", 2 * S).accepted());
        assertTrue("标记仍在（没有送达过 denied）", p.hasExitDenied("B", "1.1.1.9"));
    }

    /** 观察 1：链路断着时主页键离开，当前手机记一次「空闲时也拒绝」（不记 60 秒拒绝），送达即清。 */
    @Test
    public void tvExitMarksStalledCurrentPhone() {
        TakeoverPolicy p = new TakeoverPolicy();
        java.util.Set<String> keys = p.onTvExit(0, new TakeoverPolicy.Current("id:A", true, true));
        assertEquals(java.util.Collections.singleton("id:A"), keys);
        TakeoverPolicy.Decision d = p.decide(req("A", "1.1.1.1"), null, 20 * S);
        assertTrue("重连预算内连回来被拒（不把播放页拉回桌面）", d.denied());
        assertEquals(Protocol.DENY_SCOPE_IDLE, d.denyScope);
        p.onDenyDelivered(d.key);
        assertTrue("送达后直接接受", p.decide(req("A", "1.1.1.1"), null, 21 * S).accepted());
        TakeoverPolicy.Decision busy = p.decide(req("Z", "1.1.1.5"), null, 22 * S);
        assertTrue(busy.accepted());
        assertEquals("没记 60 秒拒绝：电视在投别的手机时 A 照常走确认", Protocol.REASON_NEED_CONFIRM,
                p.decide(req("A", "1.1.1.1"), "Z", 23 * S).reason);
    }

    /** 观察 1 上限：新手机 30 + 10 + 2 = 42 秒，老手机 120 秒；链路正常（mark=false）不记。 */
    @Test
    public void tvExitCurrentPhoneCaps() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.onTvExit(0, new TakeoverPolicy.Current("id:A", true, true));
        assertTrue(p.decide(req("A", "1.1.1.1"), null, 42 * S - 1).denied());
        assertTrue(p.decide(req("A", "1.1.1.1"), null, 42 * S).accepted());

        TakeoverPolicy old = new TakeoverPolicy();
        old.onTvExit(0, new TakeoverPolicy.Current("id:A", false, true));
        assertTrue(old.decide(req("A", "1.1.1.1"), null, 119 * S).denied());
        assertTrue(old.decide(req("A", "1.1.1.1"), null, 120 * S).accepted());

        TakeoverPolicy healthy = new TakeoverPolicy();
        assertTrue(healthy.onTvExit(0, new TakeoverPolicy.Current("id:A", true, false)).isEmpty());
        assertTrue("链路正常时 BYE 一定送到，不记", healthy.decide(req("A", "1.1.1.1"), null, 1 * S).accepted());
    }

    /** m6：名字为空时用调用方给的兜底。 */
    @Test
    public void sanitizeNameFallback() {
        assertEquals("", TakeoverPolicy.sanitizeName(null, ""));
        assertEquals("", TakeoverPolicy.sanitizeName(" \n\t ", ""));
        assertEquals("另一台手机", TakeoverPolicy.sanitizeName(""));
        assertEquals("手机A", TakeoverPolicy.sanitizeName(" 手机A ", ""));
    }

    /** P8：正在提示的手机取消了请求：提示立即收起、不记拒绝，它和同 IP 的另一台都能马上重新请求。 */
    @Test
    public void cancelEndsPromptWithoutDeny() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "B", "手机B", "1.1.1.2", "A", 0));
        assertTrue(p.promptVisible(1 * S));
        assertTrue(p.cancel("B", "1.1.1.2", 1 * S));
        assertFalse("立即收起", p.promptVisible(1 * S));
        assertEquals("不记拒绝：再来还是要确认", Protocol.REASON_NEED_CONFIRM, decide(p, "B", "手机B", "1.1.1.2", "A", 2 * S));
        assertTrue("重新开一轮提示", p.promptVisible(2 * S));
        p.cancel("B", "1.1.1.2", 3 * S);
        assertEquals("同一 IP 的另一台手机不用等 30 秒限频", Protocol.REASON_NEED_CONFIRM,
                decide(p, "C", "手机C", "1.1.1.2", "A", 4 * S));
        assertEquals("手机C", p.promptName());
    }

    /** P8：不是请求中的手机发来的取消：什么都不变。 */
    @Test
    public void cancelFromOtherPhoneIgnored() {
        TakeoverPolicy p = new TakeoverPolicy();
        decide(p, "B", "手机B", "1.1.1.2", "A", 0);
        assertFalse(p.cancel("C", "1.1.1.3", 1 * S));
        assertTrue(p.promptVisible(1 * S));
        assertEquals("手机B", p.promptName());
    }

    /** P8：排队（busy）的手机取消后不再算「等待中的手机」，主页键离开时不会被记为拒绝。 */
    @Test
    public void cancelledBusyPhoneNotDeniedOnExit() {
        TakeoverPolicy p = new TakeoverPolicy();
        decide(p, "B", "手机B", "1.1.1.2", "A", 0);
        assertEquals(Protocol.REASON_BUSY, decide(p, "C", "手机C", "1.1.1.3", "A", 1 * S));
        assertTrue(p.cancel("C", "1.1.1.3", 2 * S));
        java.util.Set<String> denied = p.onTvExit(3 * S);
        assertTrue(denied.contains(TakeoverPolicy.key("B", "1.1.1.2")));
        assertFalse(denied.contains(TakeoverPolicy.key("C", "1.1.1.3")));
    }

    /** P8：老手机没有 id，按来源 IP 认。 */
    @Test
    public void cancelWithoutIdMatchesByIp() {
        TakeoverPolicy p = new TakeoverPolicy();
        decide(p, "", "testsender", "1.1.1.2", "A", 0);
        assertTrue(p.cancel("", "1.1.1.2", 1 * S));
        assertFalse(p.promptVisible(1 * S));
    }

    /** P8：批准了还没连上就取消：批准作废，下次再来要重新确认。 */
    @Test
    public void cancelDropsUnusedApproval() {
        TakeoverPolicy p = new TakeoverPolicy();
        decide(p, "B", "手机B", "1.1.1.2", "A", 0);
        assertTrue(p.approve(1 * S));
        assertTrue(p.cancel("B", "1.1.1.2", 2 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, decide(p, "B", "手机B", "1.1.1.2", "A", 3 * S));
    }

    /** 这里测的是换手机规则，手机都当作认识的；第一次来访见 {@link FirstVisitPolicyTest}。 */
    private static String decide(TakeoverPolicy p, String id, String name, String ip, String currentId, long nowUs) {
        return p.decide(new TakeoverPolicy.Request(id, name, ip, -1, -1).trusted(true), currentId, nowUs).reason;
    }

    private static final String OLD = "0123456789abcdef0123456789abcdef";
    private static final String NEW = "abcdef0123456789abcdef0123456789";

    private static TakeoverPolicy.Request round(String waitId) {
        return new TakeoverPolicy.Request("phone", "phone", "ip", 0, 120000, waitId);
    }

    @Test public void approvalBelongsToLatestPromptRefreshEvenAfterRefund() {
        for (boolean late : new boolean[]{false, true}) {
            TakeoverPolicy p = new TakeoverPolicy();
            assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(OLD), "another", S).reason);
            if (!late) assertTrue(p.cancel("phone", "ip", OLD, S + 1));
            assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(NEW), "another", S + 2).reason);
            assertTrue(p.approve(S + 3));
            if (late) assertFalse(p.cancel("phone", "ip", OLD, S + 4));
            assertFalse(p.cancel("phone", "ip", S + 5));
            assertTrue(p.decide(round(NEW), "another", 2 * S).accepted());
            p.refund("phone", "ip", 3 * S);
            assertFalse(p.cancel("phone", "ip", OLD, 4 * S));
            assertTrue(p.cancel("phone", "ip", NEW, 5 * S));
            assertFalse(p.decide(round(NEW), "another", 6 * S).accepted());
        }
    }

    @Test public void tagOnlyScopesCancellationNotPermissionOrTimeout() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertFalse(p.decide(round(OLD), "another", 0).accepted());
        assertTrue(p.approve(S));
        assertTrue("批准仍按设备判定", p.decide(round(NEW), "another", 2 * S).accepted());
        TakeoverPolicy q = new TakeoverPolicy();
        assertFalse(q.decide(round(NEW), "another", 0).accepted());
        assertTrue(q.approve(S));
        assertFalse(q.cancel("phone", "ip", OLD, 59 * S));
        assertFalse(q.decide(round(NEW), "another", 62 * S).accepted());
        assertTrue(q.deny(63 * S));
        assertFalse("换轮次也不能跳过拒绝", q.decide(round(OLD), "another", 64 * S).accepted());
    }

    @Test public void delayedCancellationDoesNotRemoveNewBusyEntry() {
        for (boolean cancelCurrent : new boolean[]{false, true}) {
            TakeoverPolicy p = new TakeoverPolicy();
            decide(p, "A", "A", "other", "current", 0);
            assertEquals(Protocol.REASON_BUSY, p.decide(round(OLD), "current", S).reason);
            assertEquals(Protocol.REASON_BUSY, p.decide(round(NEW), "current", 2 * S).reason);
            assertFalse(p.cancel("phone", "ip", OLD, 3 * S));
            if (cancelCurrent) assertTrue(p.cancel("phone", "ip", NEW, 3 * S));
            assertTrue(p.promptVisible(3 * S));
            assertEquals(!cancelCurrent, p.onTvExit(4 * S).contains("id:phone"));
        }
    }

    @Test public void knownRetryAfterNewRoundCannotAlterDeadlineOrExtendPrompt() {
        // 两种标签顺序都要成立。UUID、等待时长都不能当成序号。
        for (String old : new String[]{OLD, NEW}) {
            String fresh = OLD.equals(old) ? NEW : OLD;
            TakeoverPolicy p = new TakeoverPolicy();
            p.decide(round(old), "X", 0);
            p.decide(round(fresh), "X", S);
            p.decide(round(fresh), "X", 2 * S);
            TakeoverPolicy.Prompt before = p.prompt(2 * S);
            assertTrue(before.visible);
            p.decide(new TakeoverPolicy.Request("phone", "old", "ip", 70000, 9000, old), "X", 5 * S);
            TakeoverPolicy.Prompt after = p.prompt(5 * S);
            assertEquals(before.startUs, after.startUs);
            assertEquals(before.deadlineUs, after.deadlineUs);
            assertEquals(before.cycle, after.cycle);
            assertFalse(p.promptVisible(7 * S + 1));
            assertEquals(Protocol.REASON_BUSY, p.decide(round(old), "X", 8 * S).reason);
            assertFalse(p.promptVisible(8 * S));
            assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(fresh), "X", 9 * S).reason);
        }
    }

    @Test public void staleLastChanceCannotHideOrShortenNewPromptOrClearExitDenial() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(round(OLD), "X", 0);
        p.decide(round(NEW), "X", S);
        p.decide(new TakeoverPolicy.Request("phone", "", "ip", 0, 1, OLD), "X", 2 * S);
        assertTrue(p.promptVisible(2 * S));
        assertTrue(p.onTvExit(2 * S).contains("id:phone"));
        assertEquals(Protocol.REASON_BUSY, p.decide(round(OLD), null, 3 * S).reason);
        assertTrue(p.decide(round(NEW), null, 10 * S).denied());
    }

    @Test public void staleBusyRetryDoesNotRequeueOrDefeatMatchingCancellation() {
        for (boolean cancel : new boolean[]{false, true}) {
            TakeoverPolicy p = new TakeoverPolicy();
            decide(p, "other", "", "other", "X", 0);
            p.decide(round(OLD), "X", S);
            p.decide(round(NEW), "X", 2 * S);
            assertEquals(Protocol.REASON_BUSY, p.decide(round(OLD), "X", 4 * S).reason);
            if (cancel) assertTrue(p.cancel("phone", "ip", NEW, 4 * S));
            assertFalse(p.onTvExit(cancel ? 4 * S : 8 * S).contains("id:phone"));
        }
    }

    @Test public void cancellationCanArriveBeforeFirstHelloAndDoesNotRetireAnotherSource() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertFalse(p.cancel("phone", "ip", OLD, 0));
        assertEquals(Protocol.REASON_BUSY, p.decide(round(OLD), "X", S).reason);
        assertTrue(p.onTvExit(S).isEmpty());
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(
                new TakeoverPolicy.Request("other", "", "ip", 0, 120000, OLD), "X", 2 * S).reason);
        assertTrue(p.cancel("other", "ip", OLD, 3 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(NEW), "X", 4 * S).reason);
        assertTrue(p.cancel("phone", "ip", NEW, 5 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(null), "X", 6 * S).reason);
        assertTrue(p.cancel("phone", "ip", 7 * S));
    }

    @Test public void genuinelyUnseenTagAfterCurrentIsNewEvenWithSameWaitTimes() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(round(NEW), "X", 0);
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(OLD), "X", 1).reason);
        assertFalse(p.cancel("phone", "ip", NEW, 2));
        assertTrue(p.cancel("phone", "ip", OLD, 3));
    }

    @Test public void retiredTagsExpireWithoutRenewalAndResetClearsThem() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(round(OLD), "X", 0);
        assertTrue(p.cancel("phone", "ip", OLD, S));
        long expiry = S + TakeoverPolicy.ROUND_TTL_US;
        assertFalse(p.cancel("phone", "ip", OLD, expiry - 2));
        assertEquals(Protocol.REASON_BUSY, p.decide(round(OLD), "X", expiry - 1).reason);
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(OLD), "X", expiry).reason);
        assertTrue(p.cancel("phone", "ip", OLD, expiry + 1));
        p.reset();
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(OLD), "X", expiry + 2).reason);
    }

    @Test public void roundLimitIsGlobalAndStaleRetriesDoNotPinOldEntries() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.cancel("phone", "ip", OLD, 0);
        for (int i = 1; i < TakeoverPolicy.ROUND_LIMIT; ++i) {
            p.cancel("other" + i, "ip", OLD, i);
        }
        assertEquals(Protocol.REASON_BUSY, p.decide(round(OLD), "X", S).reason);
        p.cancel("other", "ip", NEW, S + 1);
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(OLD), "X", S + 2).reason);
        assertEquals(Protocol.REASON_BUSY, p.decide(
                new TakeoverPolicy.Request("other", "", "ip", 0, 120000, NEW).trusted(true), null, S + 3).reason);
    }

    @Test public void sourceIsolationIncludesAnonymousAndDisputedPhones() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.cancel("", "ip", OLD, 0);
        assertEquals(Protocol.REASON_BUSY, p.decide(
                new TakeoverPolicy.Request("", "", "ip", 0, 120000, OLD), "X", S).reason);
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(
                new TakeoverPolicy.Request("", "", "other", 0, 120000, OLD), "X", 2 * S).reason);
        assertTrue(p.cancel("", "other", OLD, 3 * S));
        p.decide(round(OLD), "X", 4 * S);
        assertEquals(Protocol.REASON_BUSY, p.decide(round(NEW).disputed(true), "X", 5 * S).reason);
        assertTrue(p.approve(6 * S));
        assertTrue("争议来源的新轮不能结束真手机的当前轮", p.decide(round(OLD), "X", 7 * S).accepted());
    }

    @Test public void retryWhoseProofIsNowDisputedStillCannotReappear() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(round(OLD), "X", 0);
        p.decide(round(NEW), "X", S);
        assertTrue(p.cancel("phone", "ip", NEW, 2 * S));
        assertEquals(Protocol.REASON_BUSY, p.decide(round(OLD).disputed(true), "X", 3 * S).reason);
        assertFalse(p.promptVisible(3 * S));
        assertTrue(p.onTvExit(3 * S).isEmpty());
    }

    @Test public void currentRetryDoesNotMoveFirstReadPastPendingNewRound() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(new TakeoverPolicy.Request("phone", "", "ip", 0, 120000, OLD, 1), "X", 0);
        p.decide(new TakeoverPolicy.Request("phone", "", "ip", 0, 120000, OLD, 3), "X", S);
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(
                new TakeoverPolicy.Request("phone", "", "ip", 0, 120000, NEW, 2), "X", 2 * S).reason);
        assertTrue(p.cancel("phone", "ip", NEW, 3 * S));
    }

    @Test public void disputedTaggedCancellationStillMatchesAfterApprovalAndInQueue() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(round(OLD).disputed(true), "X", 0);
        assertTrue(p.approve(S));
        assertFalse("共用 IP 的匿名请求不能撤回其他 id 的批准", p.cancel("", "ip", OLD, 2 * S));
        assertTrue(p.cancel("phone", "ip", OLD, 3 * S));
        decide(p, "other", "", "other", "X", 4 * S);
        assertEquals(Protocol.REASON_BUSY, p.decide(round(NEW).disputed(true), "X", 5 * S).reason);
        assertFalse(p.cancel("", "ip", NEW, 6 * S));
        assertTrue(p.cancel("phone", "ip", NEW, 7 * S));
        assertFalse(p.onTvExit(8 * S).contains("ip:ip"));
    }

    @Test public void olderReadCannotJoinQueueThroughDisputedFallback() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide(new TakeoverPolicy.Request("phone", "", "ip", 0, 120000, NEW, 2), "X", S);
        p.decide(new TakeoverPolicy.Request("phone", "", "ip", 0, 120000, OLD, 1).disputed(true), "X", 2 * S);
        assertTrue(p.cancel("phone", "ip", NEW, 3 * S));
        assertTrue(p.onTvExit(4 * S).isEmpty());
    }

    private static TakeoverPolicy.Decision useApproval(TakeoverPolicy p, String tag, boolean disputed) {
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(tag).disputed(disputed), "X", 0).reason);
        assertTrue(p.approve(S));
        TakeoverPolicy.Decision d = p.decide(round(tag).disputed(disputed), "X", 2 * S);
        assertTrue(d.accepted());
        return d;
    }

    @Test public void matchingWithdrawalDuringAdmissionExcludesExitAndLaterRefund() {
        for (String tag : new String[]{null, OLD}) {
            TakeoverPolicy p = new TakeoverPolicy();
            TakeoverPolicy.Decision d = useApproval(p, tag, false);
            assertTrue(p.cancel("phone", "ip", tag, 3 * S));
            assertFalse(p.cancel("phone", "ip", tag, 3 * S));
            assertTrue(p.onTvExit(4 * S).isEmpty());
            p.refund(d.key, 5 * S);
            assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(NEW), "X", 6 * S).reason);
        }
    }

    @Test public void matchingWithdrawalSurvivesHistoryEvictionAndAckSuccess() {
        TakeoverPolicy p = new TakeoverPolicy();
        TakeoverPolicy.Decision d = useApproval(p, OLD, false);
        p.cancel("phone", "ip", OLD, 3 * S);
        for (int i = 0; i <= TakeoverPolicy.ROUND_LIMIT; ++i) p.cancel("other" + i, "ip", OLD, 4 * S);
        p.settle(d.key);
        p.restoreApproval(d, 5 * S);
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(NEW), "X", 6 * S).reason);
    }

    @Test public void disputedApprovalWithdrawalRequiresBothIpAndClaimedId() {
        for (boolean started : new boolean[]{false, true}) {
            TakeoverPolicy p = new TakeoverPolicy();
            TakeoverPolicy.Decision d = useApproval(p, OLD, true);
            if (started) p.settle(d.key);
            assertFalse(p.cancel("phone", "other", OLD, 3 * S));
            assertFalse(p.cancel("", "ip", OLD, 3 * S));
            assertFalse(p.cancel("other", "ip", OLD, 3 * S));
            assertTrue(p.cancel("phone", "ip", OLD, 3 * S));
            if (started) p.restoreApproval(d, 4 * S);
            else p.refund(d.key, 4 * S);
            assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(round(NEW).disputed(true), "X", 5 * S).reason);
        }
    }

    @Test public void newRoundCanUseApprovalWithoutInheritingOldWithdrawal() {
        for (boolean cancelNew : new boolean[]{false, true}) {
            TakeoverPolicy p = new TakeoverPolicy();
            p.decide(round(OLD), "X", 0);
            assertTrue(p.approve(S));
            TakeoverPolicy.Decision next = p.decide(round(NEW), "X", 2 * S);
            assertTrue(next.accepted());
            assertFalse(p.cancel("phone", "ip", OLD, 3 * S));
            assertFalse(p.cancel("phone", "ip", null, 3 * S));
            if (cancelNew) assertTrue(p.cancel("phone", "ip", NEW, 3 * S));
            p.refund(next.key, 4 * S);
            assertEquals(!cancelNew, p.decide(round("cccccccccccccccccccccccccccccccc"), "X", 5 * S).accepted());
        }
    }

    @Test public void lateRecoveryCannotOverwriteANewerApprovalOrExtendItsOwnExpiry() {
        TakeoverPolicy p = new TakeoverPolicy();
        TakeoverPolicy.Decision old = useApproval(p, OLD, false);
        p.settle(old.key);
        p.decide(round(NEW), "X", 3 * S);
        assertTrue(p.approve(4 * S));
        p.restoreApproval(old, 5 * S);
        assertFalse(p.cancel("phone", "ip", OLD, 6 * S));
        assertTrue(p.decide(round(NEW), "X", 62 * S).accepted());
        TakeoverPolicy q = new TakeoverPolicy();
        TakeoverPolicy.Decision expired = useApproval(q, OLD, false);
        q.settle(expired.key);
        q.restoreApproval(expired, 61 * S);
        assertFalse(q.decide(round(NEW), "X", 61 * S).accepted());
    }

    @Test public void disputedRefundStillBelongsToTheSameSourceWithoutTag() {
        TakeoverPolicy p = new TakeoverPolicy();
        TakeoverPolicy.Decision d = useApproval(p, null, true);
        p.refund(d.key, 3 * S);
        assertFalse(p.cancel("", "ip", 4 * S));
        assertFalse(p.cancel("phone", "other", 4 * S));
        assertTrue(p.cancel("phone", "ip", 4 * S));
        assertFalse(p.decide(round(null).disputed(true), "X", 5 * S).accepted());
    }
}
