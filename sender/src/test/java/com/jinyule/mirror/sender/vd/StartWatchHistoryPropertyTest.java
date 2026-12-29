package com.jinyule.mirror.sender.vd;

import static com.jinyule.mirror.sender.vd.ShizukuStartWatch.Phase.*;
import static org.junit.Assert.*;

import com.jinyule.mirror.proto.testing.Prop;
import org.junit.Test;

public class StartWatchHistoryPropertyTest {
    // 11ff5c01 / 0c34ed98. Time alone cannot confirm the latest binder.
    @Test public void replacementRestartsProbeAndLateDeathExpiresWithoutPolling() {
        Prop.forAll("probe generations", 300, random -> {
            ShizukuStartWatch watch = new ShizukuStartWatch();
            long now = random.nextInt(10000);
            int attempts = random.nextInt(1, 6);
            for (int i = 0; i < attempts; i++) watch.tryStart(++now);
            int generations = random.nextInt(2, 8);
            for (int gen = 1; gen <= generations; gen++) {
                watch.received(now);
                assertEquals(gen, watch.receivedCount());
                long early = random.nextInt(0, 2499);
                assertFalse(watch.confirm(now + early));
                assertEquals(2500 - early, watch.confirmWait(now + early));
                now += random.pick(new Integer[]{2500, 2501, 10000, 599999});
                assertTrue(watch.confirmDue(now));
                assertEquals(CONFIRMING, watch.phase(now));
                assertTrue(watch.recheckIn(now) > 0);
                if (gen < generations && random.nextBoolean()) {
                    assertTrue(watch.confirm(now));
                    assertEquals(STABLE, watch.phase(now));
                    assertFalse(watch.confirm(now));
                }
            }
            watch.died(now);
            assertEquals(STOPPED_AGAIN, watch.phase(now));
            assertEquals(1, watch.recheckIn(now + 599999));
            // No phase() at expiry. The next event must retire the previous attempts.
            now += 600000 + random.nextInt(1000);
            watch.received(now);
            assertEquals(0, watch.tries());
            watch.tryStart(now);
            assertEquals(1, watch.tries());
            assertTrue(watch.confirm(now + 2500));
            watch.died(now + 2501);
            assertEquals(NONE, watch.phase(now + 2501));
        });
    }
}
