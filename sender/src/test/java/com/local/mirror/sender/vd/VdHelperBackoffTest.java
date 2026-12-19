package com.local.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class VdHelperBackoffTest {
    @Test
    public void defaultSequenceIs2To32SecondsThenStops() {
        VdHelperConnector.Backoff b = VdHelperConnector.Backoff.DEFAULT;
        assertNull(b.delayAfter(0));
        assertEquals(Long.valueOf(2_000), b.delayAfter(1));
        assertEquals(Long.valueOf(4_000), b.delayAfter(2));
        assertEquals(Long.valueOf(8_000), b.delayAfter(3));
        assertEquals(Long.valueOf(16_000), b.delayAfter(4));
        assertEquals(Long.valueOf(32_000), b.delayAfter(5));
        assertNull(b.delayAfter(6));
    }

    @Test
    public void cappedAtMax() {
        VdHelperConnector.Backoff b = new VdHelperConnector.Backoff(2_000, 60_000, 100);
        assertEquals(Long.valueOf(32_000), b.delayAfter(5));
        assertEquals(Long.valueOf(60_000), b.delayAfter(6));
        assertEquals(Long.valueOf(60_000), b.delayAfter(50));
    }
}
