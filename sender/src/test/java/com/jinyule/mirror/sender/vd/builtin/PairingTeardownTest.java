package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.Handler;

import com.jinyule.mirror.sender.adb.AdbPairingCoordinator;
import com.jinyule.mirror.sender.adb.AdbPairingSession;
import com.jinyule.mirror.sender.adb.AdbSeamAccess;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class PairingTeardownTest {
    @Test public void endAfterSnapshotLooperWasIdledFinishesBeforeReset() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        VdBuiltinActions engine = VdBuiltin.get(app);
        AdbPairingCoordinator c = AdbSeamAccess.freshCoordinator(app);
        Handler timer = ReflectionHelpers.getField(c, "timer");
        ShadowLooper pairing = Shadows.shadowOf(timer.getLooper());
        ShadowLooper snapshots = AdbSeamAccess.snapshotLooper();
        snapshots.pause();
        try {
            pairing.pause();
            try {
                c.submit("12", null, null, true); // 格式错误，停在 WAITING，不握手
                pairing.idle();
                snapshots.idle();
                assertEquals(VdBuiltinSnapshot.PairSession.WAITING, engine.snapshot().pairSession);
                c.end();
                // 固定旧 idleAll 的合法顺序：先扫快照，再扫配对。后者又发来一份快照。
                snapshots.idle();
                pairing.idle();
                assertEquals(AdbPairingSession.Phase.IDLE, c.session().phase);
                assertFalse(snapshots.isIdle());
            } finally {
                pairing.unPause();
                AdbSeamAccess.finishCoordinator(c);
            }
            assertFalse(timer.getLooper().getThread().isAlive());
            assertEquals(VdBuiltinSnapshot.PairSession.NONE, engine.snapshot().pairSession);
            assertTrue(snapshots.isIdle());
        } finally {
            snapshots.unPause();
        }
    }
}
