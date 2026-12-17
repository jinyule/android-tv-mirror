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
}
