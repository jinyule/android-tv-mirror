package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Protocol;

import org.junit.Test;

/** 网络慢的判断（BEHAVIOR-SPEC 第 53 节）。 */
public class SlowNetJudgeTest {
    static SlowNetJudge.Sample sample(String mode, int kbps, int maxKbps, int sendKbps, long delayMs, boolean congested) {
        return new SlowNetJudge.Sample(mode, kbps * 1000, maxKbps * 1000, sendKbps * 1000L, true, delayMs, 5, congested, 0, 0);
    }

    static final SlowNetJudge.Sample GOOD = sample(Protocol.MODE_QUALITY, 18000, 18000, 19000, 5, false);
    static final SlowNetJudge.Sample BAD = sample(Protocol.MODE_QUALITY, 4000, 18000, 5000, 5, false);
    /** 压到四成：吃力，但不厉害。 */
    static final SlowNetJudge.Sample MILD = sample(Protocol.MODE_QUALITY, 7200, 18000, 9000, 5, false);

    private static boolean half(SlowNetJudge.Sample s) {
        return SlowNetJudge.struggling(s, SlowNetJudge.RATE_FRACTION);
    }

    @Test
    public void whatCountsAsStruggling() {
        assertFalse(SlowNetJudge.struggling(GOOD, SlowNetJudge.RATE_FRACTION));
        assertTrue(SlowNetJudge.struggling(BAD, SlowNetJudge.RATE_FRACTION));
        assertTrue("一半算", half(sample(Protocol.MODE_QUALITY, 9000, 18000, 10000, 5, false)));
        assertFalse("一半以上不算", half(sample(Protocol.MODE_QUALITY, 9100, 18000, 10000, 5, false)));
        assertFalse("画面不动，发得少：不卡", half(sample(Protocol.MODE_QUALITY, 4000, 18000, 1700, 5, false)));
        assertTrue("正在拥塞", half(sample(Protocol.MODE_QUALITY, 18000, 18000, 100, 5, true)));
        // 积压门槛跟着模式走，和拥塞控制的下调门槛一样
        assertFalse(half(sample(Protocol.MODE_QUALITY, 18000, 18000, 19000, 200, false)));
        assertTrue(half(sample(Protocol.MODE_QUALITY, 18000, 18000, 19000, 260, false)));
        assertTrue(half(sample(Protocol.MODE_LOW_LATENCY, 12000, 12000, 13000, 200, false)));
    }

    /** 四分之一以下才算吃力得厉害；拥塞、积压两边都算。 */
    @Test
    public void whatCountsAsStrugglingBadly() {
        double q = SlowNetJudge.HEAVY_FRACTION;
        assertTrue(SlowNetJudge.struggling(sample(Protocol.MODE_QUALITY, 4500, 18000, 6000, 5, false), q));
        assertFalse(SlowNetJudge.struggling(MILD, q));
        assertTrue(SlowNetJudge.struggling(sample(Protocol.MODE_QUALITY, 18000, 18000, 100, 5, true), q));
        assertTrue(SlowNetJudge.struggling(sample(Protocol.MODE_QUALITY, 18000, 18000, 19000, 260, false), q));
    }

    /** 从第一秒就是 s，第几秒起算慢。 */
    private static int secondsUntilSlow(SlowNetJudge j, long fromMs, SlowNetJudge.Sample s) {
        for (int i = 1; i <= 100; i++) {
            j.tick(fromMs + (i - 1) * 1000L, s);
            if (j.slow()) return i;
        }
        return -1;
    }

    @Test
    public void nineOfTwelveSecondsOrSixOfEightWhenBad() {
        SlowNetJudge j = new SlowNetJudge();
        assertEquals("有点吃力", 9, secondsUntilSlow(j, 0, MILD));
        assertEquals("吃力得厉害", 6, secondsUntilSlow(new SlowNetJudge(), 0, BAD));
        for (int i = 9; i < 21; i++) j.tick(i * 1000L, GOOD);
        assertFalse("好起来以后不再算慢", j.slow());
        // 断断续续：每 3 秒坏 2 秒，凑不够
        SlowNetJudge k = new SlowNetJudge();
        for (int i = 0; i < 100; i++) {
            k.tick(i * 1000L, i % 3 != 0 ? MILD : GOOD);
            assertFalse(k.slow());
        }
    }

    private static SlowNetJudge.Sample late(String mode, long times) {
        return new SlowNetJudge.Sample(mode, 18_000_000, 18_000_000, 19_000_000, true, 5, 5, false, 0, times);
    }

    /** 15 秒里晚发 3 次就算，码率、积压都好好的也算，两种模式一样。 */
    @Test
    public void threeLateSendsInFifteenSeconds() {
        for (String mode : new String[] {Protocol.MODE_QUALITY, Protocol.MODE_LOW_LATENCY}) {
            SlowNetJudge j = new SlowNetJudge();
            j.tick(0, late(mode, 40)); // 开始看之前就有的不算
            j.tick(1000, late(mode, 41));
            for (int i = 2; i <= 14; i++) j.tick(i * 1000L, late(mode, 42));
            assertFalse(j.slow());
            j.tick(15_000, late(mode, 43));
            assertTrue("第 1、2、15 秒", j.slow());
            j.tick(16_000, late(mode, 43));
            assertFalse("第一次出了 15 秒", j.slow());
        }
    }

    @Test
    public void lateSendsDuringWarmupAreIgnored() {
        SlowNetJudge j = new SlowNetJudge();
        j.reset(0, SlowNetJudge.WARMUP_MS);
        for (int i = 0; i < 8; i++) j.tick(i * 1000L, late(Protocol.MODE_QUALITY, i));
        for (int i = 8; i < 40; i++) {
            j.tick(i * 1000L, late(Protocol.MODE_QUALITY, 7));
            assertFalse(j.slow());
        }
        // 换了连接：次数从头数，不会算成负的
        j.tick(40_000, late(Protocol.MODE_QUALITY, 0));
        j.tick(41_000, late(Protocol.MODE_QUALITY, 3));
        assertTrue(j.slow());
    }

    @Test
    public void warmupIsIgnored() {
        SlowNetJudge j = new SlowNetJudge();
        j.reset(0, SlowNetJudge.WARMUP_MS);
        assertEquals("刚连上：8 秒不算，再数 6 秒", 14, secondsUntilSlow(j, 0, BAD));
        j.reset(20_000, SlowNetJudge.MODE_WARMUP_MS);
        assertFalse("重新算", j.slow());
        assertEquals("换模式：15 秒不算", 21, secondsUntilSlow(j, 20_000, BAD));
    }

    /** 换了模式，2 秒后又换清晰度：还是等到换模式那 15 秒过完。 */
    @Test
    public void laterShortWarmupDoesNotCutTheLongOne() {
        SlowNetJudge j = new SlowNetJudge();
        j.reset(0, SlowNetJudge.MODE_WARMUP_MS);
        j.reset(2_000, SlowNetJudge.WARMUP_MS);
        assertEquals(21 - 2, secondsUntilSlow(j, 2_000, BAD));
    }

    /** 两次取样之间拥塞过又解除了，也算这一秒吃力。 */
    @Test
    public void congestionBetweenSamplesCounts() {
        SlowNetJudge j = new SlowNetJudge();
        for (int i = 0; i <= SlowNetJudge.HEAVY_BAD; i++) {
            assertFalse(j.slow());
            j.tick(i * 1000L, new SlowNetJudge.Sample(Protocol.MODE_QUALITY, 18_000_000, 18_000_000, 1_000_000, true, 5, 5,
                    false, i, 0));
        }
        assertTrue(j.slow());
    }
}
