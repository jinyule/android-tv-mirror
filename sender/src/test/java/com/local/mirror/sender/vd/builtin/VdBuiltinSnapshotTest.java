package com.local.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.local.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;
import com.local.mirror.sender.vd.builtin.VdBuiltinSnapshot.Helper;

import org.junit.Test;

public class VdBuiltinSnapshotTest {
    @Test
    public void initialDefaults() {
        VdBuiltinSnapshot s = VdBuiltinSnapshot.initial();
        assertFalse(s.paired());
        assertEquals(Helper.IDLE, s.helper);
        assertTrue("Q1：重启后自动准备默认开", s.autoPrepare);
        assertTrue("Q5：静默续期默认开", s.silentRenew);
        assertEquals(VdBuiltinSnapshot.NoExpiry.UNKNOWN, s.noExpiry);
        assertFalse(s.canAutoEnableWireless());
    }

    @Test
    public void helperFieldsResetTogether() {
        VdBuiltinSnapshot s = VdBuiltinSnapshot.initial().toBuilder()
                .helper(Helper.PREPARING, 3, true, false, FailCause.NONE).build();
        assertTrue(s.launching());
        assertEquals(3, s.attempt);
        assertTrue(s.confirming);
        VdBuiltinSnapshot f = s.toBuilder().helper(Helper.FAILED, 9, true, true, FailCause.STOPPED_AGAIN).build();
        assertEquals(0, f.attempt);
        assertFalse(f.confirming);
        assertFalse(f.retryWaiting);
        assertTrue(f.failedMostlyStopped());
    }
}
