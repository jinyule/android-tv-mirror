package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.vd.builtin.AdbdGate.Verdict;

import org.junit.Test;

/** 连 adbd 的把关：握手失败退避（R1b）、每次唤醒一份带绝对截止时间的凭据（OriginOS 冻结；集成检视 A3）。 */
public class AdbdGateTest {
    private final AdbdGate g = new AdbdGate();

    @Test
    public void foregroundOrCastAlwaysHasWindow() {
        assertEquals(Verdict.GO, g.check(0, true, false, AdbdGate.LAUNCH_NEED_MS));
        assertEquals(Verdict.GO, g.check(0, false, true, AdbdGate.LAUNCH_NEED_MS));
        assertEquals(Verdict.NO_WINDOW, g.check(0, false, false, AdbdGate.LAUNCH_NEED_MS));
        assertEquals(Long.MAX_VALUE, g.budget(0, true, false));
        assertEquals(0, g.budget(0, false, false));
    }

    @Test
    public void ticketMustHaveEnoughTimeLeft() {
        AdbdGate.Ticket t = g.open("开机恢复", 50_000);
        assertEquals(Verdict.GO, g.check(10_000, false, false, AdbdGate.LAUNCH_NEED_MS));
        assertEquals(Verdict.GO, g.check(44_000, false, false, AdbdGate.LAUNCH_NEED_MS));
        assertEquals(Verdict.NO_WINDOW, g.check(44_001, false, false, AdbdGate.LAUNCH_NEED_MS));
        assertEquals(Verdict.GO, g.check(47_000, false, false, AdbdGate.TOUCH_NEED_MS));
        assertEquals(Verdict.NO_WINDOW, g.check(50_000, false, false, 1));
        assertFalse(t.valid(50_000));
        assertEquals(1_000, t.left(49_000));
    }

    /** A3：不同调用方各自一份，关掉一份不影响另一份；撤销后立即失效。 */
    @Test
    public void ticketsAreIndependentAndRevocable() {
        AdbdGate.Ticket boot = g.open("开机恢复", 50_000);
        AdbdGate.Ticket job = g.open("续期任务", 20_000);
        assertEquals(40_000, g.budget(10_000, false, false));
        g.close(boot);
        assertTrue(boot.revoked());
        assertEquals(0, boot.left(10_000));
        assertEquals(10_000, g.budget(10_000, false, false));
        assertTrue(job.valid(10_000));
        g.close(job);
        assertEquals(0, g.budget(10_000, false, false));
        g.close(null);
    }

    @Test
    public void handshakeFailuresBackOffExponentiallyAndCap() {
        long[] want = {1_000, 2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000};
        long now = 0;
        for (int i = 0; i < want.length; i++) {
            g.onHandshakeFailed(now);
            assertEquals(i + 1, g.handshakeFailures());
            assertEquals(want[i], g.backoffLeft(now));
            assertEquals(Verdict.BACKOFF, g.check(now + want[i] - 1, true, false, 0));
            assertEquals(Verdict.GO, g.check(now + want[i], true, false, 0));
            now += want[i];
        }
        for (int i = 0; i < 40; i++) g.onHandshakeFailed(now);
        assertEquals(AdbdGate.MAX_HANDSHAKE_BACKOFF_MS, g.backoffLeft(now));
    }

    /** A2：一次连接里先后两次握手失败，后一次（时间更早的时钟读数）不会缩短退避。 */
    @Test
    public void laterFailureNeverShortensBackoff() {
        g.onHandshakeFailed(10_000);
        g.onHandshakeFailed(5_000);
        assertTrue(g.backoffLeft(10_000) >= 1_000);
    }

    @Test
    public void connectedClearsBackoffAndRecordsTime() {
        g.onHandshakeFailed(0);
        g.onHandshakeFailed(0);
        g.onConnected(123_456L);
        assertEquals(0, g.handshakeFailures());
        assertEquals(0, g.backoffLeft(0));
        assertEquals(Verdict.GO, g.check(0, true, false, 0));
        assertEquals(123_456L, g.lastOkAt());
    }

    @Test
    public void noWindowWinsOverBackoff() {
        g.onHandshakeFailed(0);
        assertEquals(Verdict.NO_WINDOW, g.check(0, false, false, 1));
    }

    @Test
    public void launchNeedFitsInsidePairingReceiverWindow() {
        // 填码广播 goAsync 最多 9 秒、配对用掉几秒后常剩 4～6 秒；原来 12 秒的门槛让后台入口一律推迟
        assertTrue(AdbdGate.LAUNCH_NEED_MS <= 6_000);
        assertTrue(AdbdGate.CONFIRM_NEED_MS >= HelperRound.CONFIRM_MS + HelperRound.POST_CLOSE_MS);
    }

    /** 复检 F4：失败的端口和退避一起记，连上之后清掉；最多记 16 个。 */
    @Test
    public void failedPortsAreRememberedUntilConnected() {
        AdbdGate g = new AdbdGate();
        g.onHandshakeFailed(0, 5555);
        assertTrue(g.recentlyFailed(5555));
        assertFalse(g.recentlyFailed(5556));
        assertEquals(1, g.handshakeFailures());
        for (int p = 1; p <= 20; p++) g.onHandshakeFailed(0, 40000 + p);
        assertFalse(g.recentlyFailed(5555));
        assertTrue(g.recentlyFailed(40020));
        g.onConnected(1);
        assertFalse(g.recentlyFailed(40020));
        assertEquals(0, g.handshakeFailures());
    }
}
