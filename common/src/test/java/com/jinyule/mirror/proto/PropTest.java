package com.jinyule.mirror.proto;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.testing.Prop;
import org.junit.Test;

public class PropTest {
    @Test public void wideInclusiveRangesStayInBounds() {
        Prop.Rng rng = new Prop.Rng(1);
        for (int i = 0; i < 1000; i++) {
            assertTrue(rng.nextLong(0, Long.MAX_VALUE) >= 0);
            assertTrue(rng.nextLong(Long.MIN_VALUE, 0) <= 0);
            assertEquals(Long.MAX_VALUE, rng.nextLong(Long.MAX_VALUE, Long.MAX_VALUE));
        }
    }

    @Test public void trialsAndReplayReachTheTestJvm() {
        String seed = System.getProperty("prop.seed");
        int[] calls = {0};
        Prop.forAll("count", 3, rng -> {
            calls[0]++;
            if (seed != null) assertEquals(new Prop.Rng(Long.parseLong(seed.trim())).nextLong(), rng.nextLong());
        });
        assertEquals(seed == null ? Prop.resolveTrials(3) : 1, calls[0]);
    }

    @Test public void replayAndShrinkKeepTheOriginalFailure() {
        String before = System.getProperty("prop.seed");
        try {
            System.setProperty("prop.seed", "-42");
            AssertionError first = failure();
            assertTrue(first.getMessage(), first.getMessage().contains("-Dprop.seed=-42"));
            assertTrue(first.getMessage(), first.getMessage().contains("1. arm\n  2. fire\n"));
            assertEquals("target", first.getCause().getCause().getMessage());
            assertEquals(first.getMessage(), failure().getMessage());
        } finally {
            if (before == null) System.clearProperty("prop.seed");
            else System.setProperty("prop.seed", before);
        }
    }

    private static AssertionError failure() {
        String[] trace = {"noise", "arm", "noise", "fire"};
        int[] n = {0};
        return assertThrows(AssertionError.class, () ->
                Prop.stateMachine("demo", 1, 100, () -> new boolean[1], rng -> trace[n[0]++ % 4],
                        (state, cmd) -> {
                            if ("arm".equals(cmd)) state[0] = true;
                            if ("fire".equals(cmd)) {
                                if (!state[0]) fail("different failure");
                                fail("target");
                            }
                        }));
    }
}
