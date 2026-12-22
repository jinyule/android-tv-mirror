package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;
import org.junit.Test;

/**
 * DESIGN-qr-pairing §7.4 + 用户 12-19 拍板 Q3-A：任何一台装了镜投的手机都能让电视显示二维码；同一时间只显示一个码；
 * 别的手机换不掉当前的码；限频；换手机提示在显示时拒绝；同时最多 2 条连接；显示期钳范围。
 */
public class QrPairPolicyTest {
    static final String QR = "WIFI:T:ADB;S:studio-abc;P:secret123456;;";

    static PairQr.Show show(String sid, String id, long ttl) {
        return new PairQr.Show(sid, id, "手机" + id, QR, ttl);
    }

    @Test
    public void anyPhoneCanShowWhenIdle() {
        QrPairPolicy p = new QrPairPolicy();
        // 从没投过屏的手机也行（Q3-A，不看投屏历史）
        QrPairPolicy.Decision d = p.onShow(show("sid00001", "never-cast", 300_000), 0, false);
        assertSame(QrPairPolicy.Kind.SHOW, d.kind);
        assertTrue(d.accepted());
        assertNull(d.replacedSid);
        assertEquals(300_000L, d.ttlMs);
        assertEquals("sid00001", p.currentSid());
        assertEquals("never-cast", p.currentId());
        assertTrue(p.isShowing(1));
        assertEquals(300_000L, p.deadlineMs());
    }

    @Test
    public void onlyOneCodeAndOthersCannotReplaceIt() {
        QrPairPolicy p = new QrPairPolicy();
        assertTrue(p.onShow(show("sid0000a", "A", 300_000), 0, false).accepted());
        // 别的手机：先到先得，一律 busy；当前的码不变
        QrPairPolicy.Decision d = p.onShow(show("sid0000b", "B", 300_000), 1000, false);
        assertSame(QrPairPolicy.Kind.REFUSE, d.kind);
        assertEquals(Protocol.PAIR_QR_WHY_BUSY, d.why);
        assertEquals("sid0000a", p.currentSid());
        // 冒用同一个 sid 也不行（看的是 id）
        assertEquals(Protocol.PAIR_QR_WHY_BUSY, p.onShow(show("sid0000a", "B", 300_000), 1000, false).why);
        assertEquals("A", p.currentId());
        // 同一台手机「再显示一次」：替换，旧 sid 交给调用方回 hidden replaced
        d = p.onShow(show("sid0000c", "A", 300_000), 2000, false);
        assertSame(QrPairPolicy.Kind.REPLACE, d.kind);
        assertEquals("sid0000a", d.replacedSid);
        assertEquals("sid0000c", p.currentSid());
        assertEquals(2000 + 300_000L, p.deadlineMs());
    }

    @Test
    public void otherPhoneCanShowAfterCurrentIsCleared() {
        QrPairPolicy p = new QrPairPolicy();
        p.onShow(show("sid0000a", "A", 300_000), 0, false);
        assertFalse("sid 对不上不撤", p.clear("sid0000x"));
        assertTrue(p.clear("sid0000a"));
        assertNull(p.currentSid());
        assertFalse(p.isShowing(1));
        assertSame(QrPairPolicy.Kind.SHOW, p.onShow(show("sid0000b", "B", 300_000), 10, false).kind);
    }

    @Test
    public void expiredCodeDoesNotBlockOthers() {
        QrPairPolicy p = new QrPairPolicy();
        p.onShow(show("sid0000a", "A", 30_000), 0, false);
        assertEquals(Protocol.PAIR_QR_WHY_BUSY, p.onShow(show("sid0000b", "B", 30_000), 29_999, false).why);
        // 到点了计时还没来得及撤：别的手机不再被挡
        QrPairPolicy.Decision d = p.onShow(show("sid0000b", "B", 30_000), 30_000, false);
        assertSame(QrPairPolicy.Kind.SHOW, d.kind);
        assertNull(d.replacedSid);
    }

    @Test
    public void takeoverPromptRefuses() {
        QrPairPolicy p = new QrPairPolicy();
        QrPairPolicy.Decision d = p.onShow(show("sid0000a", "A", 300_000), 0, true);
        assertEquals(Protocol.PAIR_QR_WHY_PROMPT, d.why);
        assertNull(p.currentSid());
        // 提示优先于 busy
        p.onShow(show("sid0000a", "A", 300_000), 0, false);
        assertEquals(Protocol.PAIR_QR_WHY_PROMPT, p.onShow(show("sid0000b", "B", 300_000), 1, true).why);
    }

    @Test
    public void rateLimitFivePerMinuteForTheWholeTv() {
        QrPairPolicy p = new QrPairPolicy();
        for (int i = 0; i < QrPairPolicy.MAX_SHOWS_PER_WINDOW; i++) {
            assertTrue("第 " + (i + 1) + " 次", p.onShow(show("sid0000" + i, "A", 300_000), i * 1000L, false).accepted());
        }
        assertEquals(Protocol.PAIR_QR_WHY_RATE, p.onShow(show("sid00009", "A", 300_000), 5000, false).why);
        // 限频是整台电视的，换一台手机也一样（当前的码撤了以后）
        p.clear(p.currentSid());
        assertEquals(Protocol.PAIR_QR_WHY_RATE, p.onShow(show("sid0000b", "B", 300_000), 6000, false).why);
        // 第一次的 60 秒过去，空出一个名额
        assertTrue(p.onShow(show("sid0000b", "B", 300_000), 60_000, false).accepted());
        assertEquals(Protocol.PAIR_QR_WHY_BUSY, p.onShow(show("sid0000c", "C", 300_000), 60_001, false).why);
    }

    @Test
    public void refusedRequestsDoNotUseUpTheBudget() {
        QrPairPolicy p = new QrPairPolicy();
        p.onShow(show("sid0000a", "A", 300_000), 0, false);
        // 别的设备一直发：都是 busy，不占名额
        for (int i = 0; i < 50; i++) p.onShow(show("sid0000b", "B", 300_000), i, false);
        for (int i = 0; i < 10; i++) p.onShow(show("sid0000b", "B", 300_000), i, true);
        // 真主人还能「再显示一次」4 次
        for (int i = 0; i < 4; i++) assertTrue(p.onShow(show("sid0001" + i, "A", 300_000), 100 + i, false).accepted());
        assertEquals(Protocol.PAIR_QR_WHY_RATE, p.onShow(show("sid00020", "A", 300_000), 200, false).why);
    }

    @Test
    public void ttlIsClamped() {
        QrPairPolicy p = new QrPairPolicy();
        assertEquals(Protocol.PAIR_QR_TTL_MIN_MS, p.onShow(show("sid0000a", "A", 1), 0, false).ttlMs);
        assertEquals(Protocol.PAIR_QR_TTL_MAX_MS, p.onShow(show("sid0000b", "A", 9_999_999), 1, false).ttlMs);
        assertEquals("5 分钟（用户拍板 Q2-B）不被钳", 300_000L,
                p.onShow(show("sid0000c", "A", Protocol.PAIR_QR_TTL_MS), 2, false).ttlMs);
    }

    @Test
    public void restartTtlFromShownMoment() {
        QrPairPolicy p = new QrPairPolicy();
        p.onShow(show("sid0000a", "A", 300_000), 0, false);
        p.restartTtl("sid0000x", 300_000, 900);
        assertEquals("sid 对不上不动", 300_000L, p.deadlineMs());
        p.restartTtl("sid0000a", 300_000, 900);
        assertEquals(300_900L, p.deadlineMs());
    }

    @Test
    public void hideMatchesSidAndId() {
        QrPairPolicy p = new QrPairPolicy();
        assertFalse(p.matches("sid0000a", "A"));
        p.onShow(show("sid0000a", "A", 300_000), 0, false);
        assertTrue(p.matches("sid0000a", "A"));
        assertFalse("别人猜不到 sid", p.matches("sid0000b", "A"));
        assertFalse("sid 对上了但不是这台手机", p.matches("sid0000a", "B"));
    }

    @Test
    public void atMostTwoChannels() {
        QrPairPolicy p = new QrPairPolicy();
        assertTrue(p.openChannel());
        assertTrue(p.openChannel());
        assertFalse(p.openChannel());
        assertEquals(2, p.channels());
        p.closeChannel();
        assertTrue(p.openChannel());
        p.closeChannel();
        p.closeChannel();
        p.closeChannel();
        assertEquals("不会减成负数", 0, p.channels());
    }
}
