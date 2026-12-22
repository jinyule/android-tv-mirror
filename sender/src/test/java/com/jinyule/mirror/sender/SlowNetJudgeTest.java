package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Protocol;

import org.junit.Test;

/** 网络慢的判断（BEHAVIOR-SPEC 第 53 节）。 */
public class SlowNetJudgeTest {
    static SlowNetJudge.Sample sample(String mode, int kbps, int maxKbps, int sendKbps, long delayMs, boolean congested) {
        return new SlowNetJudge.Sample(mode, kbps * 1000, maxKbps * 1000, sendKbps * 1000L, true, delayMs, 5, congested, 0);
    }

    static final SlowNetJudge.Sample GOOD = sample(Protocol.MODE_QUALITY, 18000, 18000, 19000, 5, false);
    static final SlowNetJudge.Sample BAD = sample(Protocol.MODE_QUALITY, 4000, 18000, 5000, 5, false);

    @Test
    public void whatCountsAsStruggling() {
        assertFalse(SlowNetJudge.struggling(GOOD));
        assertTrue(SlowNetJudge.struggling(BAD));
        assertTrue("一半算", SlowNetJudge.struggling(sample(Protocol.MODE_QUALITY, 9000, 18000, 10000, 5, false)));
        assertFalse("一半以上不算", SlowNetJudge.struggling(sample(Protocol.MODE_QUALITY, 9100, 18000, 10000, 5, false)));
        assertFalse("画面不动，发得少：不卡", SlowNetJudge.struggling(sample(Protocol.MODE_QUALITY, 4000, 18000, 1700, 5, false)));
        assertTrue("正在拥塞", SlowNetJudge.struggling(sample(Protocol.MODE_QUALITY, 18000, 18000, 100, 5, true)));
        // 积压门槛跟着模式走，和拥塞控制的下调门槛一样
        assertFalse(SlowNetJudge.struggling(sample(Protocol.MODE_QUALITY, 18000, 18000, 19000, 200, false)));
        assertTrue(SlowNetJudge.struggling(sample(Protocol.MODE_QUALITY, 18000, 18000, 19000, 260, false)));
        assertTrue(SlowNetJudge.struggling(sample(Protocol.MODE_LOW_LATENCY, 12000, 12000, 13000, 200, false)));
    }

    @Test
    public void needsTwelveOfTwentySeconds() {
        SlowNetJudge j = new SlowNetJudge();
        for (int i = 0; i < 11; i++) j.tick(i * 1000L, BAD);
        assertFalse(j.slow());
        j.tick(11_000, BAD);
        assertTrue(j.slow());
        for (int i = 12; i < 21; i++) j.tick(i * 1000L, GOOD);
        assertFalse("好起来以后不再算慢", j.slow());
        // 断断续续：每 2 秒坏 1 秒，凑不够
        SlowNetJudge k = new SlowNetJudge();
        for (int i = 0; i < 100; i++) {
            k.tick(i * 1000L, i % 2 == 0 ? BAD : GOOD);
            assertFalse(k.slow());
        }
    }

    @Test
    public void warmupAfterConnectIsIgnored() {
        SlowNetJudge j = new SlowNetJudge();
        j.reset(0);
        for (int i = 0; i < 15; i++) j.tick(i * 1000L, BAD);
        assertFalse(j.slow());
        int at = 15;
        while (!j.slow()) j.tick(at++ * 1000L, BAD);
        assertEquals("最早第 27 秒", 27, at);
        j.reset(at * 1000L);
        assertFalse("重连后重新算", j.slow());
    }

    /** 两次取样之间拥塞过又解除了，也算这一秒吃力。 */
    @Test
    public void congestionBetweenSamplesCounts() {
        SlowNetJudge j = new SlowNetJudge();
        for (int i = 0; i <= 12; i++) {
            j.tick(i * 1000L, new SlowNetJudge.Sample(Protocol.MODE_QUALITY, 18_000_000, 18_000_000, 1_000_000, true, 5, 5,
                    false, i));
        }
        assertTrue(j.slow());
    }
}
