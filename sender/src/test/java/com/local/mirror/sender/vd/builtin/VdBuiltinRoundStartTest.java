package com.local.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;

import com.local.mirror.sender.vd.builtin.HelperRound.Phase;
import com.local.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;

import org.junit.Test;

/** 复检 M7：快照的 roundStartedAt 由引擎按当前状态现算。 */
public class VdBuiltinRoundStartTest {

    @Test
    public void preflightFailureCountsAsANewRound() {
        // 上一轮在 100 开始、失败后被清掉；200 时预检不过：快照说的是 200 这一轮，不是旧的 100
        assertEquals(200, VdBuiltinEngine.roundStartedAt(Phase.IDLE, 0, FailCause.NO_WIFI, 200));
    }

    @Test
    public void idleWithoutFailureHasNoRound() {
        assertEquals(0, VdBuiltinEngine.roundStartedAt(Phase.IDLE, 0, FailCause.NONE, 200));
    }

    @Test
    public void roundPhasesUseTheRoundsOwnStart() {
        for (Phase ph : new Phase[] {Phase.CONNECTING, Phase.CONFIRMING, Phase.READY, Phase.FAILED}) {
            // FAILED 时快照显示的是这一轮的失败原因，时刻也是这一轮的（不拿上次预检的）
            assertEquals(ph.name(), 300, VdBuiltinEngine.roundStartedAt(ph, 300, FailCause.NO_WIFI, 200));
        }
    }

    @Test
    public void snapshotCopyKeepsTheValue() {
        VdBuiltinSnapshot s = new VdBuiltinSnapshot.Builder().roundStartedAt(123).build();
        assertEquals(123, s.toBuilder().build().roundStartedAt);
        assertEquals(456, s.toBuilder().roundStartedAt(456).build().roundStartedAt);
    }
}
