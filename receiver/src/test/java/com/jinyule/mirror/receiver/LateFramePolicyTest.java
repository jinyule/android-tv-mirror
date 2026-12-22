package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * quality 下迟到帧：转屏重建解码器后每帧都晚 60ms 左右，旧规则（晚于 40ms 一律丢）会把之后的帧全部丢光，
 * 画面冻住、声音照常。新规则只丢开头几帧，之后照常显示。
 */
public class LateFramePolicyTest {
    private static final long LIMIT = 40000L;

    @Test
    public void onTimeFramesAreShown() {
        LateFramePolicy p = new LateFramePolicy();
        for (int i = 0; i < 100; i++) assertFalse(p.shouldDrop(-5000L + i * 100, LIMIT));
        assertFalse(p.shouldDrop(LIMIT, LIMIT));
    }

    @Test
    public void occasionalLateFramesAreDropped() {
        LateFramePolicy p = new LateFramePolicy();
        for (int round = 0; round < 10; round++) {
            for (int i = 0; i < LateFramePolicy.GRACE_DROPS; i++) assertTrue(p.shouldDrop(60000L, LIMIT));
            assertFalse(p.shouldDrop(0, LIMIT));
            assertFalse(p.showingLate());
        }
    }

    @Test
    public void persistentLatenessStopsDroppingEveryFrame() {
        LateFramePolicy p = new LateFramePolicy();
        int shown = 0;
        for (int i = 0; i < 150; i++) {
            if (!p.shouldDrop(60000L, LIMIT)) shown++;
        }
        // 5 秒（150 帧）都晚 60ms：只丢开头几帧，不能像旧规则那样一帧都不显示
        assertTrue("显示了 " + shown + " 帧", shown >= 150 - LateFramePolicy.GRACE_DROPS);
        assertTrue(p.showingLate());
        // 有一帧准时就回到正常规则
        assertFalse(p.shouldDrop(0, LIMIT));
        assertFalse(p.showingLate());
        assertTrue("恢复后偶发迟到又按丢弃处理", p.shouldDrop(60000L, LIMIT));
    }

    @Test
    public void wayTooLateIsAlwaysDropped() {
        LateFramePolicy p = new LateFramePolicy();
        for (int i = 0; i < 20; i++) assertTrue(p.shouldDrop(LateFramePolicy.HARD_LATE_US + 1000L, LIMIT));
        // 积压追上后，仍略晚的帧（已连续迟到）照常显示
        assertFalse(p.shouldDrop(60000L, LIMIT));
    }
}
