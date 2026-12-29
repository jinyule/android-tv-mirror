package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.testing.Prop;

import org.junit.Test;

public class AudioPropertiesTest {
    /** 4847356d、75e70e8d：采集断开不算晚到，静音头后只认同一次停顿。 */
    @Test
    public void arrivalAndCaptureAreIndependent() {
        Prop.forAll("late/silent head", 500, r -> {
            long gap = r.nextInt(149998, 150002);
            long delta = r.nextInt(29998, 30002) * (r.nextBoolean() ? 1 : -1);
            long age = r.nextInt(999998, 1000002);
            boolean continuous = -30000 <= delta && delta <= 30000;
            assertEquals(continuous && gap > 150000, AudioPipeline.isLate(gap, delta));
            assertEquals(continuous && gap > 150000, AudioPipeline.isMissed(gap, 150000, delta));
            assertEquals(continuous && gap > 150000 && age < 1000000,
                    AudioPipeline.stillHeldUp(age, gap, delta));
        });
    }

    /** 202b9dcd：乱序查询同一采集时刻，以不晚于它的最近音频块为准。环形窗口装满两次。 */
    @Test
    public void followUsesCaptureTimeAcrossWrapAndOffset() {
        Prop.forAll("playout history", 64, r -> {
            PlayoutClock clock = new PlayoutClock();
            long offset = r.nextInt(-1000000, 1000000);
            clock.addPong(1000001, 1000001 + offset, 1000001 + offset, 1000001);
            assertEquals(-1, clock.audioLatencyAtUs(0));
            long[] latency = new long[555];
            for (int i = 0; i < latency.length; i++) {
                latency[i] = r.nextInt(100000, 620000);
                long pts = i * 10000L + offset;
                assertEquals(i * 10000L, clock.senderToLocal(pts));
                clock.putAudioLatency(pts, latency[i]);
                int query = r.nextInt(-20, i + 20);
                int expected = Math.min(i, Math.max(Math.max(0, i - 255), query));
                assertEquals(latency[expected], clock.audioLatencyAtUs(query * 10000L + offset + r.nextInt(10000)));
                assertEquals(pts, clock.audioNewestPtsUs());
            }
            long map = r.nextInt(1, 620000) - offset;
            clock.setAudioMap(map, 1000000);
            assertEquals(1234 + map, clock.videoPlayoutLocalUs(1234, 1499999));
            assertEquals(clock.nominalPlayoutLocalUs(1234), clock.videoPlayoutLocalUs(1234, 1500000));
        });
    }

    /** 3af106fa：斜坡跨块仍是同一条斜坡，正反声道独立；用整数有理数位置作参照。 */
    @Test
    public void resampleAcrossBlocks() {
        Prop.forAll("phase", 100, r -> {
            PhaseResampler sampler = new PhaseResampler();
            int ch = r.nextInt(1, 2);
            int n = r.nextInt(64, 480);
            int plan = n + (r.nextBoolean() ? 1 : -1) * r.nextInt(1, Math.max(1, n / 50));
            short[] in = new short[n * ch];
            short[] out = new short[(plan + 2) * ch];
            int samples = 0;
            for (int block = 0; block < 12; block++) {
                for (int i = 0; i < n; i++) {
                    in[i * ch] = (short) ((block * n + i) * 5);
                    if (ch == 2) in[i * ch + 1] = (short) -in[i * ch];
                }
                int count = sampler.process(in, n, plan, ch, out);
                assertTrue(Math.abs(count - plan) <= 1);
                for (int i = 0; i < count; i++, samples++) {
                    double v = samples * n * 5.0 / plan;
                    assertEquals(v, out[i * ch], 0.500001);
                    if (ch == 2) assertEquals(-v, out[i * ch + 1], 0.500001);
                }
                assertEquals(1 + ((block + 1) * n - 1) * plan / n, samples);
            }
            sampler.reset();
            sampler.process(in, n, plan, ch, out);
            assertEquals(in[0], out[0]);
        });
    }

    private static final class Cap {
        final Stats stats = new Stats();
        final AvFollowCap cap;
        final long max;
        long t, start, elapsed, enters;

        Cap(long max) {
            this.max = max;
            cap = new AvFollowCap(stats, "test", max);
        }

        void step(int delta) {
            t += 12345;
            if (delta > 0 && start == 0) {
                enters++;
                start = t;
            } else if (delta < -30000 && start != 0) {
                elapsed += (t - start) / 1000;
                start = 0;
            }
            assertEquals(Math.max(0, Math.min(max, max + delta)), cap.apply(max + delta, t));
            assertEquals(start != 0, cap.capped());
            assertEquals(start != 0, stats.avCapped);
            assertEquals(enters, stats.avCapEnters.get());
            assertEquals(elapsed, stats.avCapMs.get());
        }
    }

    @Test
    public void hysteresisCountsEachStayOnce() {
        Integer[] edges = {-600000, -30001, -30000, -29999, -1, 0, 1, 600000};
        for (long max : new long[]{400000, 540000}) {
            Prop.stateMachine("AvFollowCap/" + max, 80, 80, () -> new Cap(max), r -> r.pick(edges), Cap::step);
        }
    }

    /** b0ded967：异常帧仍计帧、首帧只通知一次，两个来源的无效延迟不污染平滑值。 */
    @Test
    public void invalidLatencyNeverChangesEstimate() {
        Prop.forAll("stats", 100, r -> {
            Stats s = new Stats();
            int[] calls = {0};
            s.setFirstShownListener(() -> calls[0]++);
            int ms = r.nextInt(1, 10000);
            s.onLatencySample(ms * 1000L);
            int frames = 0;
            for (int i = 1; i <= 60; i++) {
                long invalid = r.nextLong(10000001, 1000000000);
                if (r.nextBoolean()) {
                    s.onRendered(i, invalid);
                    frames++;
                    assertEquals(i, s.lastRenderedPts);
                } else {
                    s.onLatencySample(r.nextBoolean() ? invalid : -invalid);
                }
                assertEquals(ms, s.latencyMs);
                assertEquals(i, s.latencyRejected.get());
                assertEquals(frames, s.rendered.get());
                assertEquals(frames == 0 ? 0 : 1, calls[0]);
            }
        });
    }

    private enum Event { LATE, MILD, SWITCH, HOLD_END, NEED, STUCK, QUIET, RESET }

    private static final class Cushion {
        final AudioCushion c = new AudioCushion();
        long now = 1, base = 200000, cap = 500000;

        void step(Event event) {
            now += 2000000;
            switch (event) {
                case LATE:
                case MILD:
                    c.late(now, event == Event.LATE ? 600000 : 10000, 170000, base, base + c.extraUs());
                    break;
                case SWITCH:
                    long old = base;
                    long total = old + c.extraUs();
                    boolean deep = c.deepened();
                    base = old == 200000 ? 220000 : 200000;
                    cap = base == 200000 ? 500000 : 620000;
                    long change = c.switchMode(old, base, cap, 170000);
                    assertEquals(deep ? total - base - c.extraUs() : 0, change);
                    break;
                case HOLD_END: c.tick(now += 25000000, 0, 0); break;
                case NEED: c.needAtLeast(570000 - base); break;
                case STUCK: c.tick(now, 500000, 40000); break;
                case QUIET: c.needAtLeast(0); c.tick(now, 0, 0); break;
                case RESET: c.reset(); break;
            }
            assertTrue(c.extraUs() >= 0 && base + c.extraUs() <= cap);
            if (c.phase() == AudioCushion.HOLDING) assertTrue(c.extraUs() > 0);
            assertEquals(700000 - (c.phase() == AudioCushion.HOLDING ? cap : base + c.extraUs()),
                    c.skipOnResume(700000, base + c.extraUs()));
        }
    }

    @Test
    public void holdReleaseAndSwitchRespectBothCaps() {
        Prop.stateMachine("5568a5a5/202b9dcd", 300, 90, Cushion::new, r -> r.pick(Event.values()), Cushion::step);
    }
}
