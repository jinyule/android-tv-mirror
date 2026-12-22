package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.jinyule.mirror.sender.adb.AdbPairingException;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 集成检视 A2：配对握手和启动、续期共用一个闸门。单测里 SystemClock.elapsedRealtime() 恒为 0（returnDefaultValues），
 * 所以退避都按时刻 0 设。
 */
public class VdBuiltinHandshakeTest {
    @Before
    @After
    public void reset() {
        VdBuiltinLocks.GATE.onConnected(0);
    }

    @Test
    public void longBackoffRefusesPairingHandshakeWithoutRunningIt() throws Exception {
        for (int i = 0; i < 8; i++) VdBuiltinLocks.GATE.onHandshakeFailed(0);
        AtomicInteger ran = new AtomicInteger();
        try {
            VdBuiltin.withAdbdHandshake(() -> ran.incrementAndGet());
            fail();
        } catch (AdbPairingException e) {
            assertEquals(AdbPairingException.Reason.CONNECT_FAILED, e.reason);
        }
        assertEquals(0, ran.get());
        assertFalse(VdBuiltinLocks.HANDSHAKE.isHeldByCurrentThread());
    }

    @Test
    public void shortBackoffIsWaitedOut() throws Exception {
        VdBuiltinLocks.GATE.onHandshakeFailed(0);
        long t0 = System.nanoTime();
        assertEquals(Integer.valueOf(7), VdBuiltin.withAdbdHandshake(() -> 7));
        assertTrue((System.nanoTime() - t0) / 1_000_000 >= 900);
    }

    @Test
    public void tlsAndProtocolFailuresCountWrongCodeDoesNot() throws Exception {
        for (AdbPairingException.Reason r : AdbPairingException.Reason.values()) {
            reset();
            try {
                VdBuiltin.withAdbdHandshake(() -> {
                    throw new AdbPairingException(r, "x");
                });
                fail();
            } catch (AdbPairingException e) {
                assertEquals(r, e.reason);
            }
            boolean counted = VdBuiltinLocks.GATE.handshakeFailures() == 1;
            assertEquals(r.name(), r == AdbPairingException.Reason.TLS_FAILED || r == AdbPairingException.Reason.PROTOCOL,
                    counted);
        }
    }
}
