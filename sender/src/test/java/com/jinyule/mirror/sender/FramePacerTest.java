package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.testing.Prop;
import java.math.BigInteger;
import org.junit.Test;

public class FramePacerTest {
    private static final int[] RATES = {24, 30, 60, 120};

    private static long gap(long interval) {
        return interval - Math.min(2_000_000L, interval / 12);
    }

    /** eab38fb6 cross_check.py 的 60fps 反例：恰好超前 100ms 的首帧是有效的。 */
    @Test public void normalFrameAfterMaximumDoesNotGoBackwards() {
        long now = Long.MAX_VALUE - 100_000_000L;
        long interval = 1_000_000_000L / 60;
        long first = FramePacer.presentationNs(Long.MAX_VALUE, now, 0, gap(interval));
        assertEquals(Long.MAX_VALUE, first);
        long next = now + interval;
        assertEquals(first, FramePacer.presentationNs(next, next, first, gap(interval)));
    }

    @Test public void ordinaryFramesAndSourceCutoff() {
        long now = 1_000_000_000L;
        for (int fps : RATES) {
            long interval = 1_000_000_000L / fps;
            long minGap = gap(interval);
            for (long src : new long[] {Long.MIN_VALUE, 0, 1, now - 200_000_001, now - 200_000_000,
                    now - 1, now, now + 1, now + 100_000_000, now + 100_000_001, now + 200_000_000,
                    now + 200_000_001, Long.MAX_VALUE}) {
                long expected = src > 0 && src <= now + 100_000_000 ? src : now;
                long first = FramePacer.presentationNs(src, now, 0, minGap);
                assertEquals(expected, first);
                long next = now + interval;
                assertEquals(Math.max(next, expected + minGap),
                        FramePacer.presentationNs(next, next, first, minGap));
            }
        }
    }

    /** 用不限精度的数学和核对间隔内、刚好到顶、超过上限三种情况。 */
    @Test public void presentationLimitProperty() {
        BigInteger max = BigInteger.valueOf(Long.MAX_VALUE);
        Prop.forAll("frame PTS limit", 200, r -> {
            for (int fps : RATES) {
                long minGap = gap(1_000_000_000L / fps);
                long now = Long.MAX_VALUE - 100_000_000L;
                for (long room : new long[] {0, 1, minGap - 1, minGap, minGap + 1, r.nextLong(0, 250_000_000)}) {
                    long previous = Long.MAX_VALUE - room;
                    long src = now + r.nextLong(-200_000_000, 100_000_000);
                    long actual = FramePacer.presentationNs(src, now, previous, minGap);
                    BigInteger floor = BigInteger.valueOf(previous).add(BigInteger.valueOf(minGap));
                    assertEquals(floor.max(BigInteger.valueOf(src)).min(max).longValueExact(), actual);
                    if (room > 0) assertTrue(actual > previous);
                }
            }
        });
    }
}
