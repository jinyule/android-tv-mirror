package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.testing.Prop;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.junit.Test;

public class ReceiverBoundaryTest {
    @Test
    public void cutProgressAndWaveform() throws Exception {
        Stats stats = new Stats();
        AudioPipeline p = new AudioPipeline(null, stats, new PlayoutClock(), null, null);
        Method cut = AudioPipeline.class.getDeclaredMethod("cut", int.class, int.class);
        Field pending = AudioPipeline.class.getDeclaredField("pendingCutFrames");
        Field work = AudioPipeline.class.getDeclaredField("work");
        cut.setAccessible(true);
        pending.setAccessible(true);
        work.setAccessible(true);
        for (int ch = 1; ch <= 2; ch++) {
            for (int n = 1; n <= 512; n++) {
                for (int debt : new int[]{1, n / 2 + 1, 1234}) {
                    short[] src = new short[n * ch];
                    for (int i = 0; i < src.length; i++) src[i] = (short) (i * 7919);
                    short[] samples = src.clone();
                    work.set(p, samples);
                    pending.setLong(p, debt);
                    long before = stats.audioFramesDropped.get();
                    int left = (int) cut.invoke(p, n, ch);
                    int drop = n - left;
                    assertTrue("没有进度 " + n, drop > 0 && drop <= Math.min(n, debt));
                    if (n > 240) assertEquals(Math.min(n - 240, debt), drop);
                    assertEquals(debt - drop, pending.getLong(p));
                    assertEquals(drop, stats.audioFramesDropped.get() - before);
                    for (int i = 0; i < left * ch; i++) {
                        double gain = Math.min(1, (double) (i / ch) / Math.min(240, left));
                        assertEquals(Math.round(src[i] * (1 - gain) + src[i + drop * ch] * gain), samples[i]);
                    }
                }
            }
        }
    }

    @Test
    public void noHoldingWithoutExtra() {
        AudioCushion c = new AudioCushion();
        for (long t : new long[]{1, 3000001}) c.late(t, 90000, 90000, 200000, 200000);
        assertEquals(0, c.extraUs());
        assertEquals(AudioCushion.STEADY, c.phase());
    }

    @Test
    public void needTracksTheNewBase() {
        AudioCushion c = new AudioCushion();
        c.needAtLeast(55000);
        for (long t : new long[]{1, 3000001}) c.late(t, 300000, 170000, 200000, 200000);
        c.switchMode(200000, 220000, 620000, 170000);
        c.tick(30000001, 0, 0);
        assertEquals(255000, 220000 + c.extraUs());
    }

    @Test
    public void switchingModesClampsRelease() {
        AudioCushion c = new AudioCushion(620000);
        for (long t : new long[]{1, 3000001}) c.late(t, 500000, 170000, 220000, 220000);
        c.needAtLeast(350000);
        c.tick(30000001, 0, 0);
        assertEquals(AudioCushion.RELEASING, c.phase());
        assertEquals(70000, c.switchMode(220000, 200000, 500000, 170000));
        assertEquals(300000, c.extraUs());
    }

    @Test
    public void busyDenialUsesRemainingWindowWhenAnotherPhoneConnects() {
        Prop.forAll("A15/A26", 200, r -> {
            TakeoverPolicy p = new TakeoverPolicy();
            TakeoverPolicy.Request a = new TakeoverPolicy.Request("A", "A", "ip1", 0, 120000);
            assertEquals(Protocol.REASON_NEED_CONFIRM, p.decide(a, null, 1).reason);
            if (r.nextBoolean()) p.onTvExit(2);
            else assertTrue(p.deny(2));
            assertTrue(p.decide(new TakeoverPolicy.Request("B", "B", "ip2", 0, 120000)
                    .trusted(true), null, 3).accepted());
            long elapsed = r.nextLong(2, 59999999);
            TakeoverPolicy.Decision d = p.decide(a, "B", 2 + elapsed);
            assertTrue(d.denied());
            assertEquals(Protocol.DENY_SCOPE_BUSY, d.denyScope);
            assertEquals(60000 - elapsed / 1000, d.retryAfterMs);
            p.onDenyDelivered(d.key);
            assertFalse(p.decide(a, "B", 60000002).denied());
        });
    }

    @Test
    public void switchingWhileReleasingKeepsTheMeasuredFloor() {
        AudioCushion c = new AudioCushion(620000);
        for (long t : new long[]{1, 3000001}) c.late(t, 500000, 170000, 220000, 220000);
        c.needAtLeast(55000);
        c.tick(30000001, 0, 0);
        assertEquals(55000, c.extraUs());
        assertEquals(0, c.switchMode(220000, 200000, 500000, 170000));
        assertEquals(275000, 200000 + c.extraUs());
    }

    @Test
    public void stuckReleaseMayNotExceedNextModesCap() {
        AudioCushion c = new AudioCushion(620000);
        for (long t : new long[]{1, 3000001}) c.late(t, 500000, 170000, 220000, 220000);
        c.tick(30000001, 0, 0);
        c.tick(30000002, 390000, 0);
        c.tick(32000002, 390000, 40000);
        assertEquals(AudioCushion.STEADY, c.phase());
        assertEquals(400000, c.extraUs());
        assertEquals(0, c.switchMode(220000, 200000, 500000, 170000));
        assertEquals(300000, c.extraUs());
        for (long t : new long[]{35000000, 38000000}) c.late(t, 600000, 170000, 200000, 500000);
        c.switchMode(200000, 220000, 620000, 170000);
        c.switchMode(220000, 200000, 500000, 170000);
        c.reset();
        assertEquals(300000, c.extraUs());
    }

    @Test
    public void switchingToHigherBaseMayFinishHolding() {
        AudioCushion c = new AudioCushion();
        for (long t : new long[]{1, 3000001}) c.late(t, 100000, 90000, 200000, 200000);
        assertEquals(10000, c.extraUs());
        assertEquals(-10000, c.switchMode(200000, 220000, 620000, 90000));
        assertEquals(0, c.extraUs());
        assertFalse(c.deepened());
    }


    @Test
    public void slowRuleNeedsThreeConsecutiveQuietWindowsAndStopsAt100ms() {
        AudioCushion c = new AudioCushion();
        long t = 1;
        for (int i = 0; i < 6; i++) {
            c.tick(t, 0, 30000);
            t += 20000000;
        }
        for (int net : new int[]{0, 0, 12000, 0, 0}) {
            c.tick(t, 0, net);
            t += 20000000;
            assertEquals(100000, c.extraUs());
        }
        c.tick(t, 0, 0);
        assertEquals(90000, c.extraUs());
        c.tick(t + 20000000, 0, 30000);
        assertEquals(100000, c.extraUs());
    }

}
