package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;

import com.jinyule.mirror.sender.vd.builtin.HelperRound.Phase;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;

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

    /**
     * 夜间复检 Major 6：快照线程读到 A 的 FAILED 后暂停，新配对清掉 A、开始 B，再接着读。分开读会拼出「FAILED 带 B 的时刻」
     * （复现）；一次读出的视图仍全是 A 的。
     */
    @Test
    public void snapshotFieldsNeverMixTwoRounds() {
        HelperRound r = new HelperRound();
        int a = r.begin(true, 100);
        r.fail(a, FailCause.REVOKED);
        assertEquals(Phase.FAILED, r.phase());

        // 复现：分开读
        Phase ph = r.phase();
        HelperRound.View v = r.view();
        r.clearFailed();
        r.begin(true, 200);
        assertEquals("分开读会拼出两轮", 200, VdBuiltinEngine.roundStartedAt(ph, r.startedAt(), FailCause.NONE, 0));
        assertEquals(FailCause.NONE, r.cause());

        // 修后：同一份视图
        VdBuiltinSnapshot.Builder b = new VdBuiltinSnapshot.Builder();
        VdBuiltinEngine.helperFields(b, v, FailCause.NONE, 0, x -> x);
        VdBuiltinSnapshot s = b.build();
        assertEquals(VdBuiltinSnapshot.Helper.FAILED, s.helper);
        assertEquals(FailCause.REVOKED, s.failCause);
        assertEquals(100, s.roundStartedAt);
    }

    @Test
    public void viewOfANewRoundCarriesItsOwnStart() {
        HelperRound r = new HelperRound();
        r.begin(true, 300);
        VdBuiltinSnapshot.Builder b = new VdBuiltinSnapshot.Builder();
        VdBuiltinEngine.helperFields(b, r.view(), FailCause.NONE, 0, x -> x);
        VdBuiltinSnapshot s = b.build();
        assertEquals(VdBuiltinSnapshot.Helper.PREPARING, s.helper);
        assertEquals(300, s.roundStartedAt);
        assertEquals(1, s.attempt);
    }
}
