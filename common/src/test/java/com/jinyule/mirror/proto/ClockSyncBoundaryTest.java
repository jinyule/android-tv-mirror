package com.jinyule.mirror.proto;

import static java.lang.Long.MAX_VALUE;
import static java.lang.Long.MIN_VALUE;
import static org.junit.Assert.*;

import com.jinyule.mirror.proto.testing.Prop;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.Deque;
import org.junit.Test;

public class ClockSyncBoundaryTest {
    private static final long[] EDGES = {MIN_VALUE, MIN_VALUE + 1, -2, -1, 0, 1, 2, MAX_VALUE - 1, MAX_VALUE};

    @Test public void fullSampleAgainstWideArithmetic() {
        for (long a : EDGES) for (long b : EDGES) {
            assertEquals(wide(a).add(wide(b)).divide(wide(2)).longValueExact(), ClockSync.safeMidpoint(a, b));
            for (long c : EDGES) for (long d : EDGES) checkSample(a, b, c, d, c);
        }
        Prop.forAll("fourTimestamps", 3000, rng ->
                checkSample(rng.nextLong(), rng.nextLong(), rng.nextLong(), rng.nextLong(), rng.nextLong()));
    }

    private static BigInteger wide(long value) {
        return BigInteger.valueOf(value);
    }

    private static long clamp(BigInteger n) {
        return n.min(wide(MAX_VALUE)).max(wide(MIN_VALUE)).longValueExact();
    }

    private static void checkSample(long t1, long t2, long t3, long t4, long time) {
        BigInteger elapsed = wide(t4).subtract(wide(t1));
        BigInteger processing = wide(t3).subtract(wide(t2));
        BigInteger a = wide(t2).subtract(wide(t1));
        BigInteger b = wide(t3).subtract(wide(t4));
        BigInteger rtt = elapsed.subtract(processing);
        boolean valid = processing.signum() >= 0 && rtt.signum() >= 0
                && elapsed.bitLength() <= 63 && a.bitLength() <= 63 && b.bitLength() <= 63;
        ClockSync clock = new ClockSync();
        long expected = valid ? rtt.longValueExact() : -1;
        assertEquals(expected, clock.addSample(t1, t2, t3, t4));
        assertEquals(expected, clock.bestRttUs());
        assertEquals(valid, clock.hasEstimate());
        BigInteger offset = valid ? a.add(b).divide(wide(2)) : BigInteger.ZERO;
        assertEquals(offset.longValueExact(), clock.offsetUs());
        assertEquals(clamp(wide(time).add(offset)), clock.localToRemote(time));
        assertEquals(clamp(wide(time).subtract(offset)), clock.remoteToLocal(time));
    }

    @Test public void invalidSamplesDoNotConsumeOrResetRejectBudgetOrEnterWindow() {
        ClockSync clock = new ClockSync();
        assertEquals(0, clock.addSample(0, -7, -7, 0));
        for (int i = 0; i <= 8; ++i) {
            assertEquals(-1, clock.addSample(0, 10, 9, 1)); // 对端倒走
            assertEquals(-1, clock.addSample(MAX_VALUE, 0, 0, MIN_VALUE)); // 本方倒走，回绕后为 1
            assertEquals(-1, clock.addSample(MIN_VALUE, 0, 0, MIN_VALUE)); // 两个跨钟差都超界
            assertEquals(i == 8 ? 10_001 : -1, clock.addSample(0, 0, 0, 10_001));
            assertEquals(-7, clock.offsetUs());
        }
        for (int i = 1; i < 16; i++) assertEquals(10_000, clock.addSample(0, 0, 0, 10_000));
        assertEquals(10_000, clock.bestRttUs());
        assertEquals(-5_000, clock.offsetUs());
        clock.reset();
        assertFalse(clock.hasEstimate());
        assertEquals(-1, clock.bestRttUs());
        assertEquals(0, clock.offsetUs());
    }

    @Test public void acceptsThroughExactSaturatedLimit() {
        for (long best : new long[] {0, 4999, 5000, 5001, MAX_VALUE / 3, MAX_VALUE / 3 + 1,
                MAX_VALUE - 10000, MAX_VALUE - 9999, MAX_VALUE}) {
            ClockSync clock = new ClockSync();
            long limit = clamp(wide(best).multiply(wide(3)).max(wide(best).add(wide(10000))));
            assertEquals(best, clock.addSample(0, 0, 0, best));
            assertEquals(limit, clock.addSample(0, 0, 0, limit));
            if (limit < MAX_VALUE) assertEquals(-1, clock.addSample(0, 0, 0, limit + 1));
        }
    }

    // 参考模型按接收顺序排队，不复用实现的环形下标。相同最小 RTT 允许取任一并列样本。
    private static final class Window {
        final ClockSync clock = new ClockSync();
        final Deque<Sample> accepted = new ArrayDeque<>();
        int rejected;

        long best() {
            return accepted.stream().mapToLong(s -> s.rtt).min().orElse(-1);
        }

        void step(Sample s) {
            if (s.rtt == -1) {
                clock.reset();
                accepted.clear();
                rejected = 0;
            } else if (s.rtt == -2) {
                assertEquals(-1, clock.addSample(MIN_VALUE, 0, 0, 1));
            } else {
                long best = best();
                boolean reject = best >= 0 && rejected < 8 && s.rtt > Math.max(3 * best, best + 10000);
                long remote = s.offset + s.rtt / 2;
                long result = clock.addSample(0, remote, remote, s.rtt);
                assertEquals(reject ? -1 : s.rtt, result);
                if (reject) rejected++;
                else {
                    if (accepted.size() == 16) accepted.remove();
                    accepted.add(s);
                    rejected = 0;
                }
            }
            long best = best();
            assertEquals(best, clock.bestRttUs());
            assertEquals(!accepted.isEmpty(), clock.hasEstimate());
            if (accepted.isEmpty()) assertEquals(0, clock.offsetUs());
            else assertTrue(accepted.stream().anyMatch(a -> a.rtt == best && a.offset == clock.offsetUs()));
        }
    }

    private static final class Sample {
        final long rtt, offset;

        Sample(Prop.Rng rng) {
            int kind = rng.nextInt(80);
            rtt = kind < 2 ? kind - 2 : kind < 8 ? 0 : 2L * rng.nextInt(0, 50000);
            offset = rng.nextLong(-1000000, 1000000);
        }

        @Override public String toString() {
            return rtt == -1 ? "reset" : rtt == -2 ? "invalid" : "rtt=" + rtt + " offset=" + offset;
        }
    }

    @Test public void windowTracksLastSixteenAcceptedSamples() {
        Prop.stateMachine("clockWindow", 250, 200, Window::new, Sample::new, Window::step);
    }
}
