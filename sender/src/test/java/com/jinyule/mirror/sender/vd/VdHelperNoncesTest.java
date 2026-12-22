package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class VdHelperNoncesTest {
    private static final class MemStore implements VdHelperNonces.Store {
        VdHelperNonces.Slots slots = new VdHelperNonces.Slots(null, null, 0);

        @Override
        public VdHelperNonces.Slots load() {
            return slots;
        }

        @Override
        public void save(VdHelperNonces.Slots s) {
            slots = s;
        }
    }

    private final MemStore store = new MemStore();
    private final AtomicLong now = new AtomicLong(1_000_000);
    private final AtomicInteger seq = new AtomicInteger();
    private final VdHelperNonces nonces = new VdHelperNonces(store, now::get, () -> "n" + seq.incrementAndGet());

    @Test
    public void launchNonceValidWithinTtl() {
        String n = nonces.issueLaunch();
        assertTrue(nonces.matches(n));
        now.addAndGet(VdHelperNonces.LAUNCH_TTL_MS);
        assertTrue(nonces.matches(n));
        now.addAndGet(1);
        assertFalse(nonces.matches(n));
        assertNull(nonces.accept(n));
    }

    @Test
    public void launchNonceRejectedWhenClockGoesBack() {
        String n = nonces.issueLaunch();
        now.addAndGet(-1);
        assertFalse(nonces.matches(n));
    }

    @Test
    public void wrongOrNullNonceRejected() {
        nonces.issueLaunch();
        assertFalse(nonces.matches(null));
        assertFalse(nonces.matches("bogus"));
        assertFalse(nonces.matches(""));
        assertNull(nonces.accept("bogus"));
    }

    @Test
    public void acceptIsOneShotAndIssuesResume() {
        String launch = nonces.issueLaunch();
        String next = nonces.accept(launch);
        assertNotNull(next);
        assertFalse(nonces.matches(launch));
        assertNull(nonces.accept(launch));
        // resume 不过期
        now.addAndGet(10 * VdHelperNonces.LAUNCH_TTL_MS);
        assertTrue(nonces.matches(next));
        String next2 = nonces.accept(next);
        assertNotNull(next2);
        assertFalse(next2.equals(next));
        assertFalse(nonces.matches(next));
        assertTrue(nonces.matches(next2));
    }

    @Test
    public void acceptingAnyVoidsAll() {
        String resume = nonces.accept(nonces.issueLaunch());
        String launch = nonces.issueLaunch();
        // 新的启动口令签发后 resume 仍然有效（还活着的旧助手可以重新交接）
        assertTrue(nonces.matches(resume));
        assertTrue(nonces.matches(launch));
        String next = nonces.accept(launch);
        assertNotNull(next);
        assertFalse(nonces.matches(resume));
        assertFalse(nonces.matches(launch));
        assertTrue(nonces.matches(next));
    }

    @Test
    public void issuingAgainReplacesUnusedLaunch() {
        String a = nonces.issueLaunch();
        String b = nonces.issueLaunch();
        assertFalse(nonces.matches(a));
        assertTrue(nonces.matches(b));
    }

    @Test
    public void clearVoidsEverything() {
        String resume = nonces.accept(nonces.issueLaunch());
        String launch = nonces.issueLaunch();
        nonces.clear();
        assertFalse(nonces.matches(resume));
        assertFalse(nonces.matches(launch));
        assertNull(store.slots.resume);
        assertNull(store.slots.launch);
    }

    @Test
    public void survivesNewInstanceOverSameStore() {
        String resume = nonces.accept(nonces.issueLaunch());
        // 镜投进程被杀重启：新实例读同一份存储
        VdHelperNonces again = new VdHelperNonces(store, now::get, () -> "m");
        assertEquals("m", again.accept(resume));
    }

    @Test
    public void randomNonceIs64Hex() {
        String n = VdHelperNonces.randomNonce();
        assertEquals(64, n.length());
        assertTrue(n.matches("[0-9a-f]{64}"));
        assertFalse(n.equals(VdHelperNonces.randomNonce()));
    }
}
