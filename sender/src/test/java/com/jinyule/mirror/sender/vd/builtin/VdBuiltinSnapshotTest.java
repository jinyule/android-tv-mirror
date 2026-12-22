package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Helper;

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

    @Test
    public void qrFieldsDefaultAndCopy() {
        VdBuiltinSnapshot s = VdBuiltinSnapshot.initial();
        assertEquals(VdBuiltinSnapshot.PairMode.CODE, s.pairMode);
        assertEquals("", s.qrTvName);
        assertEquals(0, s.qrDeadline);
        assertFalse(s.qrSessionOpen());
        VdBuiltinSnapshot q = s.toBuilder().pairMode(VdBuiltinSnapshot.PairMode.QR)
                .pairSession(VdBuiltinSnapshot.PairSession.TV_PENDING, VdBuiltinSnapshot.PairError.NONE)
                .qr("示例电视", 123_000L, 2, true, true, false).build();
        assertTrue(q.qrSessionOpen());
        VdBuiltinSnapshot c = q.toBuilder().build();
        assertEquals("示例电视", c.qrTvName);
        assertEquals(123_000L, c.qrDeadline);
        assertEquals(2, c.qrKicks);
        assertTrue(c.qrPip);
        assertTrue(c.qrForeign);
        assertFalse(c.qrLocked);
        VdBuiltinSnapshot e = c.toBuilder().pairSession(VdBuiltinSnapshot.PairSession.ERROR,
                VdBuiltinSnapshot.PairError.QR_TV_CLOSED).clearQr().build();
        assertFalse(e.qrSessionOpen());
        assertEquals(VdBuiltinSnapshot.PairMode.QR, e.pairMode);
        assertEquals(0, e.qrKicks);
        assertFalse(e.qrPip);
    }

    @Test(expected = IllegalArgumentException.class)
    public void qrTargetNeedsPhoneId() {
        new VdBuiltinActions.QrTarget("10.0.0.96", 27183, "示例电视", "", "手机", "");
    }
}
