package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * O7：MediaCodec quality 定时显示时报告的采集→显示延迟。4.4 海思 V500（API 19，自己定时）上解码约在采集后 250ms 才出帧，
 * 比音频主时钟定的显示时刻（约 221ms）晚 30ms 左右、在 40ms 容忍内照常显示；原来按定的时刻算，quality 一直报约 221ms，
 * 看起来比 low_latency（按交出时刻算，约 231–249ms）还快。迟到帧要按实际交给 Surface 的时刻算。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21})
public class TimedShownLatencyTest {
    private static final long CAPTURE = 10_000_000L;

    @Test
    public void lateFrameCountsFromWhenItWasShown() {
        long target = CAPTURE + 221_000L;
        long now = CAPTURE + 250_000L;
        assertEquals(250_000L, VideoPipeline.timedShownLatencyUs(target, now, CAPTURE));
    }

    @Test
    public void earlyFrameCountsFromItsTarget() {
        // 21+ 提前不超过 30ms 交给 Surface 定时；19/20 提前 4ms 交出
        long target = CAPTURE + 221_000L;
        assertEquals(221_000L, VideoPipeline.timedShownLatencyUs(target, target - 30_000L, CAPTURE));
        assertEquals(221_000L, VideoPipeline.timedShownLatencyUs(target, target - 4_000L, CAPTURE));
        assertEquals(221_000L, VideoPipeline.timedShownLatencyUs(target, target, CAPTURE));
    }
}
