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
                // 1 帧允许切完，240 帧最多切 120，241 帧恢复完整 240 帧淡化。
                int limit = n <= 240 ? (n + 1) / 2 : n - 240;
                for (long debt : new long[]{0, 1, limit - 1, limit, limit + 1, n / 2 + 1, n, 1234, Long.MAX_VALUE}) {
                    short[] src = new short[n * ch];
                    for (int i = 0; i < src.length; i++) src[i] = (short) (i * 7919);
                    short[] samples = src.clone();
                    work.set(p, samples);
                    pending.setLong(p, debt);
                    long before = stats.audioFramesDropped.get();
                    int left = (int) cut.invoke(p, n, ch);
                    int drop = (int) Math.min(limit, debt);
                    assertEquals("块长 " + n + " 积欠 " + debt, n - drop, left);
                    if (debt > 0) assertTrue("没有进度 " + n, left < n);
                    else assertArrayEquals(src, samples);
                    assertEquals(debt - drop, pending.getLong(p));
                    assertEquals(drop, stats.audioFramesDropped.get() - before);
                    for (int i = 0; i < left * ch; i++) {
                        // 同时覆盖首帧、淡化末帧和越过淡化窗口后的纯移位样本。
                        double gain = Math.min(1, (double) (i / ch) / Math.min(240, n - drop));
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
    public void recoveryBoundaryFollowsPhaseAndRebasedNeed() {
        // 对照独立的总延迟预期：10ms 以下的毛刺忽略，切回跟手后按新基准重新判。
        long[][] cases = {
                // 观影原始需求、收回后的总量、切换到跟手后的总量
                {Long.MIN_VALUE, 220000, 200000},
                {-10001, 220000, 200000}, {-10000, 220000, 210000},
                {9999, 220000, 220000}, {10000, 230000, 230000},
                {55000, 275000, 275000}, {280000, 500000, 500000},
                {280001, 500001, 500000}, {390000, 610000, 500000}
        };
        for (long[] row : cases) {
            AudioCushion c = new AudioCushion(620000);
            for (long t : new long[]{1, 3000001}) c.late(t, 500000, 170000, 220000, 220000);
            c.needAtLeast(row[0]);
            c.tick(28000000, 0, 0);
            assertEquals(AudioCushion.HOLDING, c.phase());
            checkResume(c, 620000, 620000);
            c.tick(28000001, 0, 0); // 最后一次晚到恰好过去 25 秒
            assertEquals(AudioCushion.RELEASING, c.phase());
            assertEquals(row[1], 220000 + c.extraUs());
            checkResume(c, row[1], row[1]);
            assertEquals(row[1] - row[2], c.switchMode(220000, 200000, 500000, 170000));
            assertEquals(row[2], 200000 + c.extraUs());
            checkResume(c, row[2], row[2]);
        }
    }

    @Test
    public void holdingResumesAtCapAndRefillsOnUpgrade() {
        AudioCushion c = new AudioCushion();
        for (long t : new long[]{1, 3000001}) c.late(t, 370000, 170000, 200000, 200000);
        assertEquals(500000, 200000 + c.extraUs());
        assertEquals(-60000, c.switchMode(200000, 220000, 620000, 170000));
        assertEquals(560000, 220000 + c.extraUs());
        checkResume(c, 560000, 620000); // HOLDING 允许超过当前目标，直到新上限
        c.needAtLeast(330001);
        c.tick(28000001, 0, 0);
        assertEquals(AudioCushion.HOLDING, c.phase()); // 只差 9999us，继续观察
        c.needAtLeast(330000);
        c.tick(53000001, 0, 0);
        assertEquals(AudioCushion.RELEASING, c.phase());
        checkResume(c, 550000, 550000);
    }

    private static void checkResume(AudioCushion c, long target, long bound) {
        assertEquals(0, c.skipOnResume(bound - 1, target));
        assertEquals(0, c.skipOnResume(bound, target));
        assertEquals(1, c.skipOnResume(bound + 1, target));
        assertEquals(800000 - bound, c.skipOnResume(800000, target));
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
