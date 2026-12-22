package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** 集成检视 A6：解除配对先封住配对结果，再收回、停助手，最后清钥匙和记录。 */
public class VdBuiltinUnpairTest {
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

            @Override public void stop() { order.add("stop"); }
            @Override
            public void forget() {
                order.add("forget");
                if (forgetThrows) throw new IllegalStateException("写盘出错");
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
        try {
            VdBuiltinEngine.unpairSteps(steps(false, true));
        } catch (IllegalStateException expected) {
        }
        // 复检 F9：「解除中」一定会结束
        assertEquals(List.of("seal", "revoke", "stop", "forget", "release"), order);
    }

    @Test
    public void asyncDeleteConfirmationUsesShortOneSecondWindow() {
        assertTrue(VdBuiltinEngine.UNPAIR_CONFIRM_ATTEMPTS > 1);
        assertTrue(VdBuiltinEngine.UNPAIR_CONFIRM_ATTEMPTS * VdBuiltinEngine.UNPAIR_CONFIRM_INTERVAL_MS <= 1_000);
    }
}
