package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.NotificationManager;

import com.jinyule.mirror.sender.adb.AdbPairingNotifCheck.Facts;
import com.jinyule.mirror.sender.adb.AdbPairingNotifCheck.Result;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** 通知能不能用（#26，P5a/b/c）和「配对码」频道 id 的选择。 */
public class AdbPairingNotifCheckTest {
    private static final int HIGH = NotificationManager.IMPORTANCE_HIGH;
    private static final int DEFAULT = NotificationManager.IMPORTANCE_DEFAULT;
    private static final int NONE = NotificationManager.IMPORTANCE_NONE;

    @Test public void decideOrder() {
        assertEquals(Result.OK, AdbPairingNotifCheck.decide(new Facts(true, true, HIGH, false)));
        assertEquals(Result.OK, AdbPairingNotifCheck.decide(new Facts(true, true, NotificationManager.IMPORTANCE_MAX, false)));
        // 频道还没建：建的时候就是 HIGH
        assertEquals(Result.OK, AdbPairingNotifCheck.decide(new Facts(true, true, null, false)));
        assertEquals(Result.NO_PERMISSION, AdbPairingNotifCheck.decide(new Facts(false, false, NONE, true)));
        assertEquals(Result.PERMISSION_BLOCKED, AdbPairingNotifCheck.decide(new Facts(false, true, true, HIGH, false)));
        assertEquals(Result.OFF, AdbPairingNotifCheck.decide(new Facts(true, false, HIGH, false)));
        assertEquals(Result.OFF, AdbPairingNotifCheck.decide(new Facts(true, true, NONE, true)));
        assertEquals(Result.LOW, AdbPairingNotifCheck.decide(new Facts(true, true, DEFAULT, true)));
        assertEquals(Result.LOW, AdbPairingNotifCheck.decide(new Facts(true, true, NotificationManager.IMPORTANCE_LOW, false)));
        // 有权限时不会是「永久拒绝」
        assertFalse(new Facts(true, true, true, HIGH, false).permissionBlocked);
    }

    @Test public void permanentlyDeniedNeedsAskedAndNoRationale() {
        assertTrue(AdbPairingNotifCheck.blocked(false, true, false));
        assertFalse(AdbPairingNotifCheck.blocked(false, false, false)); // 从没问过
        assertFalse(AdbPairingNotifCheck.blocked(false, true, true));   // 还能解释后再问
        assertFalse(AdbPairingNotifCheck.blocked(true, true, false));
    }

    private static Map<String, AdbPairingChannelPlan.Existing> existing(Object... kv) {
        Map<String, AdbPairingChannelPlan.Existing> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 3) {
            m.put((String) kv[i], new AdbPairingChannelPlan.Existing((Integer) kv[i + 1], (Boolean) kv[i + 2]));
        }
        return m;
    }

    @Test public void freshInstallCreatesPairingCode() {
        AdbPairingChannelPlan.Plan p = AdbPairingChannelPlan.plan(Collections.emptyMap());
        assertEquals("pairing_code", p.id);
        assertTrue(p.create);
        assertTrue(p.delete.isEmpty());
    }

    @Test public void pocChannelIsDeleted() {
        AdbPairingChannelPlan.Plan p = AdbPairingChannelPlan.plan(existing(AdbPairingChannelPlan.LEGACY, HIGH, false));
        assertEquals("pairing_code", p.id);
        assertTrue(p.create);
        assertEquals(Collections.singletonList(AdbPairingChannelPlan.LEGACY), p.delete);
    }

    @Test public void keepsHighOrUserChangedChannel() {
        AdbPairingChannelPlan.Plan ok = AdbPairingChannelPlan.plan(existing("pairing_code", HIGH, false));
        assertEquals("pairing_code", ok.id);
        assertFalse(ok.create);
        // 用户自己调低、关掉的不改回去
        AdbPairingChannelPlan.Plan low = AdbPairingChannelPlan.plan(existing("pairing_code", DEFAULT, true));
        assertEquals("pairing_code", low.id);
        assertFalse(low.create);
        AdbPairingChannelPlan.Plan off = AdbPairingChannelPlan.plan(existing("pairing_code", NONE, false));
        assertEquals("pairing_code", off.id);
        assertFalse(off.create);
    }

    @Test public void lowButUntouchedIsRebuiltOnceUnderNewId() {
        AdbPairingChannelPlan.Plan p = AdbPairingChannelPlan.plan(existing("pairing_code", DEFAULT, false));
        assertEquals("pairing_code_2", p.id);
        assertTrue(p.create);
        assertEquals(Collections.singletonList("pairing_code"), p.delete);
        // 新的也被调低：没有更新的 id 了，就用它
        AdbPairingChannelPlan.Plan again = AdbPairingChannelPlan.plan(existing("pairing_code_2", DEFAULT, false));
        assertEquals("pairing_code_2", again.id);
        assertFalse(again.create);
        // 新旧都在：用新的，删旧的
        AdbPairingChannelPlan.Plan both = AdbPairingChannelPlan.plan(existing("pairing_code", HIGH, false, "pairing_code_2", HIGH, false));
        assertEquals("pairing_code_2", both.id);
        assertEquals(Arrays.asList("pairing_code"), both.delete);
    }
}
