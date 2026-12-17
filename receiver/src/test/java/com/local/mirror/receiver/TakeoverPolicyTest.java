package com.local.mirror.receiver;

import static org.junit.Assert.*;

import com.local.mirror.proto.Protocol;
import org.junit.Test;

/** 换手机要在电视上确认（DESIGN 第 4 节，用户决定 2026-12-17）。 */
public class TakeoverPolicyTest {
    private static final long S = 1000000L;

    @Test
    public void idleTvAcceptsAnyone() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertNull(p.decide("A", "手机A", "1.1.1.1", null, 0));
        assertNull("缺 id 也直接接受", p.decide("", "testsender", "1.1.1.1", null, 0));
    }

    @Test
    public void sameIdReconnectAccepted() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertNull(p.decide("A", "手机A", "1.1.1.1", "A", 0));
        assertNull("IP 变了也按 id 认", p.decide("A", "手机A", "1.1.1.9", "A", 0));
        assertFalse(p.promptVisible(0));
    }

    @Test
    public void otherPhoneNeedsConfirmAndShowsPrompt() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("B", "手机B", "1.1.1.2", "A", 10 * S));
        assertTrue(p.promptVisible(10 * S));
        assertEquals("手机B", p.promptName());
        // 手机每秒重试，提示一直显示；最后一次请求 5 秒后消失
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("B", "手机B", "1.1.1.2", "A", 13 * S));
        assertTrue(p.promptVisible(17 * S));
        assertFalse(p.promptVisible(18 * S + 1));
    }

    @Test
    public void missingIdIsAlwaysADifferentDevice() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertEquals("当前会话缺 id、新连接也缺 id：仍按不同设备", Protocol.REASON_NEED_CONFIRM,
                p.decide("", "testsender", "1.1.1.2", "", 0));
    }

    @Test
    public void approveAcceptsNextRequestWithin60s() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide("B", "手机B", "1.1.1.2", "A", 0);
        assertTrue(p.approve(1 * S));
        assertFalse("批准后提示消失", p.promptVisible(1 * S));
        assertNull(p.decide("B", "手机B", "1.1.1.2", "A", 2 * S));
        assertFalse("没有提示时确认键不算", p.approve(3 * S));
    }

    @Test
    public void approvalExpiresAfter60s() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide("B", "手机B", "1.1.1.2", "A", 0);
        p.approve(0);
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("B", "手机B", "1.1.1.2", "A", 61 * S));
    }

    @Test
    public void approvalIsForThatIdOnly() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide("B", "手机B", "1.1.1.2", "A", 0);
        p.approve(0);
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("C", "手机C", "1.1.1.3", "A", 1 * S));
    }

    @Test
    public void denyRejectsFor60s() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide("B", "手机B", "1.1.1.2", "A", 0);
        assertTrue(p.deny(1 * S));
        assertFalse(p.promptVisible(1 * S));
        assertEquals(Protocol.REASON_DENIED, p.decide("B", "手机B", "1.1.1.2", "A", 30 * S));
        assertFalse("被拒期间的请求不再弹提示", p.promptVisible(30 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("B", "手机B", "1.1.1.2", "A", 62 * S));
    }

    @Test
    public void idLessDevicesKeyedByAddress() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide("", "testsender", "1.1.1.2", "A", 0);
        p.approve(0);
        assertEquals("另一台没有 id 的设备不沾光", Protocol.REASON_NEED_CONFIRM,
                p.decide("", "testsender", "1.1.1.3", "A", 1 * S));
        p.approve(1 * S);
        assertNull(p.decide("", "testsender", "1.1.1.3", "A", 2 * S));
    }

    // ---------------- 第七轮：Fable 复检 N3/N4/N5 ----------------

    @Test
    public void promptNameIsSanitizedAndTruncated() {
        TakeoverPolicy p = new TakeoverPolicy();
        StringBuilder longName = new StringBuilder("恶意\n设备\r\t");
        for (int i = 0; i < 200; i++) longName.append('长');
        p.decide("B", longName.toString(), "1.1.1.2", "A", 0);
        String n = p.promptName();
        assertFalse("不能有换行", n.contains("\n") || n.contains("\r") || n.contains("\t"));
        assertTrue("截到 30 字以内（加省略号），实际 " + n.length(), n.codePointCount(0, n.length()) <= 31);
        assertTrue(n.startsWith("恶意 设备"));
    }

    @Test
    public void sameIpCannotSpawnNewPromptsRapidly() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("X1", "x", "1.1.1.9", "A", 0));
        assertTrue(p.promptVisible(0));
        // 提示过期后，同一 IP 换一个新 id 再来：30 秒内不弹新提示，回 busy（R2：手机不能以为电视上有它的提示）
        assertEquals(Protocol.REASON_BUSY, p.decide("X2", "x", "1.1.1.9", "A", 10 * S));
        assertFalse("同一 IP 30 秒内不能换 id 刷新提示", p.promptVisible(10 * S));
        // 同一设备（同 id）继续请求可以重新弹
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("X1", "x", "1.1.1.9", "A", 12 * S));
        assertTrue(p.promptVisible(12 * S));
        // 别的 IP 不受影响（提示过期后）
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("Y", "y", "1.1.1.8", "A", 20 * S));
        assertTrue(p.promptVisible(20 * S));
        assertEquals("y", p.promptName());
        // 30 秒后同一 IP 的新 id 可以再弹
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("X3", "x3", "1.1.1.9", "A", 41 * S));
        assertTrue(p.promptVisible(41 * S));
        assertEquals("x3", p.promptName());
    }

    @Test
    public void promptKeepsFirstRequesterWhileVisible() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide("B", "手机B", "1.1.1.2", "A", 0);
        // 另一台设备冒用同样的名字来抢
        assertEquals(Protocol.REASON_BUSY, p.decide("C", "手机B", "1.1.1.3", "A", 1 * S));
        assertTrue(p.approve(2 * S));
        assertNull("批准的是第一个请求者", p.decide("B", "手机B", "1.1.1.2", "A", 3 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("C", "手机B", "1.1.1.3", "A", 3 * S));
    }

    /** R2：提示显示的是别的设备时回 busy；提示的主人继续回 need_confirm；提示结束后 busy 的设备再来弹自己的提示。 */
    @Test
    public void otherDeviceGetsBusyWhilePromptShowsSomeoneElse() {
        TakeoverPolicy p = new TakeoverPolicy();
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("B", "手机B", "1.1.1.2", "A", 0));
        assertEquals(Protocol.REASON_BUSY, p.decide("C", "手机C", "1.1.1.3", "A", 1 * S));
        assertEquals("busy 不换提示", "手机B", p.promptName());
        assertEquals("提示的主人重试仍是 need_confirm",
                Protocol.REASON_NEED_CONFIRM, p.decide("B", "手机B", "1.1.1.2", "A", 2 * S));
        assertEquals(Protocol.REASON_BUSY, p.decide("C", "手机C", "1.1.1.3", "A", 3 * S));
        // B 停止请求，5 秒后提示消失；C 的下一次请求弹自己的提示
        assertFalse(p.promptVisible(8 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("C", "手机C", "1.1.1.3", "A", 8 * S));
        assertTrue(p.promptVisible(8 * S));
        assertEquals("手机C", p.promptName());
        // 拒绝优先于 busy：被拒的设备在别人的提示期间仍回 denied
        assertTrue(p.deny(9 * S));
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("B", "手机B", "1.1.1.2", "A", 10 * S));
        assertEquals(Protocol.REASON_DENIED, p.decide("C", "手机C", "1.1.1.3", "A", 11 * S));
    }

    /** 风格 3：reset 之后 promptName 也不能是 null（界面直接拿来拼字符串）。 */
    @Test
    public void resetKeepsPromptNameNonNull() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide("B", "手机B", "1.1.1.2", "A", 0);
        p.reset();
        assertNotNull(p.promptName());
        assertFalse(p.promptVisible(0));
        assertEquals("reset 后限频也清掉", Protocol.REASON_NEED_CONFIRM, p.decide("X", "x", "1.1.1.2", "A", 1 * S));
    }

    @Test
    public void refundRestoresConsumedApproval() {
        TakeoverPolicy p = new TakeoverPolicy();
        p.decide("B", "手机B", "1.1.1.2", "A", 0);
        p.approve(0);
        assertNull(p.decide("B", "手机B", "1.1.1.2", "A", 1 * S));
        // HELLO_ACK 没发出去：退还批准，手机重试不用再确认
        p.refund("B", "1.1.1.2", 2 * S);
        assertNull(p.decide("B", "手机B", "1.1.1.2", "A", 3 * S));
        // 退还的批准仍在原来的 60 秒有效期内
        p.refund("B", "1.1.1.2", 4 * S);
        assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide("B", "手机B", "1.1.1.2", "A", 61 * S));
    }
}
