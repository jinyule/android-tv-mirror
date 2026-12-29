package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.adb.AdbKeyStore.ClearResult;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.UnpairIssue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.EnumSet;

/** 集成检视 A6：解除配对先封住配对结果，再收回、停助手，最后清钥匙和记录。 */
public class VdBuiltinUnpairTest {
    private ClearResult local = ClearResult.CLEARED;
    private boolean stopThrows;
    private final List<String> order = new ArrayList<>();

    private VdBuiltinEngine.UnpairSteps steps(boolean revokeThrows) {
        return steps(revokeThrows, false);
    }

    private VdBuiltinEngine.UnpairSteps steps(boolean revokeThrows, boolean forgetThrows) {
        return new VdBuiltinEngine.UnpairSteps() {
            @Override public void seal() { order.add("seal"); }

            @Override
            public boolean revoke() {
                order.add("revoke");
                if (revokeThrows) throw new IllegalStateException("助手出错");
                return false;
            }

            @Override public void stop() {
                order.add("stop");
                if (stopThrows) throw new IllegalStateException();
            }
            @Override
            public ClearResult forget() {
                order.add("forget");
                if (forgetThrows) throw new IllegalStateException("写盘出错");
                return local;
            }

            @Override public void release() { order.add("release"); }
        };
    }

    @Test
    public void sealsFirstAndForgetsLast() {
        VdBuiltinEngine.unpairSteps(steps(false));
        assertEquals(List.of("seal", "revoke", "stop", "forget", "release"), order);
    }

    @Test
    public void revokeFailureStillStopsAndForgets() {
        assertTrue(VdBuiltinEngine.unpairSteps(steps(true)));
        assertEquals(List.of("seal", "revoke", "stop", "forget", "release"), order);
    }

    @Test
    public void unpairingHoldIsReleasedEvenWhenForgetThrows() {
        EnumSet<UnpairIssue> issues = EnumSet.noneOf(UnpairIssue.class);
        assertTrue(VdBuiltinEngine.unpairSteps(steps(false, true), issues));
        assertEquals(EnumSet.of(UnpairIssue.LOCAL_UNKNOWN), issues);
        // 复检 F9：「解除中」一定会结束
        assertEquals(List.of("seal", "revoke", "stop", "forget", "release"), order);
    }

    @Test
    public void localFailuresAccumulateWithExpiryAndNeverSkipCleanup() {
        EnumSet<UnpairIssue> issues = EnumSet.of(UnpairIssue.EXPIRY);
        local = ClearResult.FAILED;
        stopThrows = true;
        assertTrue(VdBuiltinEngine.unpairSteps(steps(false), issues));
        assertEquals(EnumSet.of(UnpairIssue.EXPIRY, UnpairIssue.LOCAL_FAILED, UnpairIssue.STOP), issues);
        assertEquals(List.of("seal", "revoke", "stop", "forget", "release"), order);
    }

    @Test
    public void onlyConfirmedLocalResultsAllowSuccess() {
        for (ClearResult result : new ClearResult[]{null, ClearResult.UNKNOWN, ClearResult.FAILED,
                ClearResult.ABSENT, ClearResult.CLEARED}) {
            local = result;
            assertEquals(result != ClearResult.CLEARED && result != ClearResult.ABSENT,
                    VdBuiltinEngine.unpairSteps(steps(false)));
        }
    }

    @Test
    public void asyncDeleteConfirmationUsesShortOneSecondWindow() {
        assertTrue(VdBuiltinEngine.UNPAIR_CONFIRM_ATTEMPTS > 1);
        assertTrue(VdBuiltinEngine.UNPAIR_CONFIRM_ATTEMPTS * VdBuiltinEngine.UNPAIR_CONFIRM_INTERVAL_MS <= 1_000);
    }
}
