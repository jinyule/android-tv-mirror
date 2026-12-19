package com.local.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;

import com.local.mirror.sender.vd.builtin.AdbdGate.Verdict;

import org.junit.Test;

/** 连 adbd 的把关：握手失败退避（R1b）、只在不会被冻的窗口里连（OriginOS 冻结）。 */
public class AdbdGateTest {
    private final AdbdGate g = new AdbdGate();

    @Test
    public void foregroundOrCastAlwaysHasWindow() {
        assertEquals(Verdict.GO, g.check(0, true, false, AdbdGate.LAUNCH_WINDOW_MS));
        assertEquals(Verdict.GO, g.check(0, false, true, AdbdGate.LAUNCH_WINDOW_MS));
        assertEquals(Verdict.NO_WINDOW, g.check(0, false, false, AdbdGate.LAUNCH_WINDOW_MS));
    }

    @Test
    public void explicitWindowMustHaveEnoughTimeLeft() {
        g.openWindow(50_000);
        assertEquals(Verdict.GO, g.check(10_000, false, false, AdbdGate.LAUNCH_WINDOW_MS));
        assertEquals(Verdict.GO, g.check(38_000, false, false, AdbdGate.LAUNCH_WINDOW_MS));
        assertEquals(Verdict.NO_WINDOW, g.check(38_001, false, false, AdbdGate.LAUNCH_WINDOW_MS));
        assertEquals(Verdict.GO, g.check(44_000, false, false, AdbdGate.TOUCH_WINDOW_MS));
        // 窗口只会延长，不会被短的覆盖
        g.openWindow(20_000);
        assertEquals(Verdict.GO, g.check(38_000, false, false, AdbdGate.LAUNCH_WINDOW_MS));
        g.closeWindow();
        assertEquals(Verdict.NO_WINDOW, g.check(10_000, false, false, AdbdGate.TOUCH_WINDOW_MS));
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
}
