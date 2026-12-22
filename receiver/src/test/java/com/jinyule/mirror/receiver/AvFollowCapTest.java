package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * DAY2-review2 m2：视频层管线的视频延后（vo_pace）按 {@link Session#nextAvPaceUs} 每秒调整、套 {@link AvFollowCap} 的 400ms 上限，
 * 到顶 / 回落进统计。MediaCodec 管线那条见 AudioRealClockTest#mediaCodecAudioMasterFollowIsCappedAndRecovers。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 21)
public class AvFollowCapTest {
    /** 控制线程每秒一次：err = 音频延迟 − 视频延迟（视频延迟已含延后量）。 */
    private static long tick(AvFollowCap cap, long paceUs, long audioUs, long videoBaseUs, long nowUs) {
        long err = audioUs - (videoBaseUs + paceUs);
        if (err > 10000L || (err < -10000L && paceUs > 0)) {
            return cap.apply(Session.nextAvPaceUs(paceUs, err, true), nowUs);
        }
        return paceUs;
    }

    @Test
    public void hiVoPaceIsCappedAndRecoversWithinTwoSeconds() {
        Stats stats = new Stats();
        AvFollowCap cap = new AvFollowCap(stats, "视频层延后");
        long video = 100_000L;
        long pace = 0;
        long now = 0;
        // 平常：音频 220ms、视频 100ms → 延后 120ms
        for (int i = 0; i < 5; i++) pace = tick(cap, pace, 220_000L, video, now += 1_000_000L);
        assertEquals(120_000L, pace, 10_000L);
        // 晚到：音频延迟一下高到 900ms → 延后到顶 400ms，不再往上
        for (int i = 0; i < 4; i++) {
            pace = tick(cap, pace, 900_000L, video, now += 1_000_000L);
            assertTrue("不超过上限：" + pace, pace <= AvFollowCap.MAX_US);
        }
        assertEquals(AvFollowCap.MAX_US, pace);
        assertEquals("进入上限计一次", 1, stats.avCapEnters.get());
        assertTrue(stats.avCapped);
        // 音频追回到 300ms：偏差超过 100ms 一步跟上，1 秒内离开上限、2 秒内回到 ±10ms
        pace = tick(cap, pace, 300_000L, video, now += 1_000_000L);
        assertFalse("离开上限", stats.avCapped);
        assertEquals("在上限待了 4 秒", 4000, stats.avCapMs.get());
        pace = tick(cap, pace, 300_000L, video, now += 1_000_000L);
        assertEquals(200_000L, pace, 10_000L);
        assertEquals(1, stats.avCapEnters.get());
    }

    @Test
    public void capCountsEachEntryOnce() {
        Stats stats = new Stats();
        AvFollowCap cap = new AvFollowCap(stats, "x");
        assertEquals(300_000L, cap.apply(300_000L, 0));
        assertEquals(AvFollowCap.MAX_US, cap.apply(500_000L, 1_000_000L));
        assertEquals(AvFollowCap.MAX_US, cap.apply(700_000L, 2_000_000L));
        assertEquals(1, stats.avCapEnters.get());
        assertEquals(0L, cap.apply(-50_000L, 3_500_000L));
        assertEquals(2500, stats.avCapMs.get());
        cap.apply(450_000L, 4_000_000L);
        assertEquals(2, stats.avCapEnters.get());
    }
}
