package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.vd.builtin.RecoveryPolicy.Renew;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.NoExpiry;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Pairing;

import org.junit.Test;

/** #28 开机恢复、#29 静默续期、#25 不让配对过期（设计决策 8）。 */
public class RecoveryPolicyTest {
    private static final long DAY = 24 * 3600_000L;
    private static final long NOW = 1_000 * DAY;

    @Test
    public void bootRecoveryConditions() {
        assertNull(RecoveryPolicy.bootSkipReason(true, Pairing.PAIRED, true, true));
        assertNotNull(RecoveryPolicy.bootSkipReason(false, Pairing.PAIRED, true, true));
        assertNotNull(RecoveryPolicy.bootSkipReason(true, Pairing.UNPAIRED, true, true));
        assertNotNull(RecoveryPolicy.bootSkipReason(true, Pairing.REVOKED, true, true));
        assertNotNull(RecoveryPolicy.bootSkipReason(true, Pairing.KEY_BAD, true, true));
        assertNotNull(RecoveryPolicy.bootSkipReason(true, Pairing.PAIRED, false, true));
        assertNotNull(RecoveryPolicy.bootSkipReason(true, Pairing.PAIRED, true, false));
        assertEquals(50_000, RecoveryPolicy.BOOT_BUDGET_MS);
    }

    private static Renew renew(long lastConnect, long lastTry, boolean lastFailed) {
        return RecoveryPolicy.renew(true, Pairing.PAIRED, false, Boolean.TRUE, NOW, lastConnect, lastTry, lastFailed);
    }

    @Test
    public void renewAfterFiveDaysOnly() {
        assertEquals(Renew.NOT_DUE, renew(NOW - 5 * DAY + 1, 0, false));
        assertEquals(Renew.GO, renew(NOW - 5 * DAY, 0, false));
        assertEquals(Renew.GO, renew(NOW - 6 * DAY, 0, false));
        // 没有记录：续一次
        assertEquals(Renew.GO, renew(0, 0, false));
        // 时钟往回拨过：上次连接在「将来」→ 不续
        assertEquals(Renew.NOT_DUE, renew(NOW + DAY, 0, false));
    }

    @Test
    public void renewThrottledAfterRecentFailure() {
        long old = NOW - 6 * DAY;
        assertEquals(Renew.THROTTLED, renew(old, NOW - RecoveryPolicy.RENEW_RETRY_MS + 1, true));
        assertEquals(Renew.GO, renew(old, NOW - RecoveryPolicy.RENEW_RETRY_MS, true));
        // 上次是成功的尝试不节流（成功会更新 lastConnect，这里只验证判定本身）
        assertEquals(Renew.GO, renew(old, NOW - 1, false));
        // 上次尝试在「将来」（时钟回拨）不节流
        assertEquals(Renew.GO, renew(old, NOW + 1, true));
    }

    @Test
    public void renewSkippedWhenNotApplicable() {
        long old = NOW - 6 * DAY;
        assertEquals(Renew.DISABLED, RecoveryPolicy.renew(false, Pairing.PAIRED, false, true, NOW, old, 0, false));
        assertEquals(Renew.NOT_PAIRED, RecoveryPolicy.renew(true, Pairing.UNPAIRED, false, true, NOW, old, 0, false));
        assertEquals(Renew.NOT_PAIRED, RecoveryPolicy.renew(true, Pairing.REVOKED, false, true, NOW, old, 0, false));
        assertEquals(Renew.NO_EXPIRY, RecoveryPolicy.renew(true, Pairing.PAIRED, true, true, NOW, old, 0, false));
        assertEquals(Renew.WIRELESS_OFF, RecoveryPolicy.renew(true, Pairing.PAIRED, false, false, NOW, old, 0, false));
        // 读不到无线调试：按开着处理
        assertEquals(Renew.GO, RecoveryPolicy.renew(true, Pairing.PAIRED, false, null, NOW, old, 0, false));
        assertEquals(5 * DAY, RecoveryPolicy.RENEW_AFTER_MS);
    }

    @Test
    public void noExpiryFollowsActualValue() {
        assertEquals(NoExpiry.OFF, RecoveryPolicy.noExpiry(null, false));
        assertEquals(NoExpiry.OFF, RecoveryPolicy.noExpiry(null, true));
        assertEquals(NoExpiry.OFF, RecoveryPolicy.noExpiry("604800000", true));
        assertEquals(NoExpiry.ON_BY_MIRROR, RecoveryPolicy.noExpiry("0", true));
        assertEquals(NoExpiry.ON_BY_SYSTEM, RecoveryPolicy.noExpiry("0", false));
        assertEquals(NoExpiry.ON_BY_SYSTEM, RecoveryPolicy.noExpiry(" 0 ", false));
        assertFalse(RecoveryPolicy.isZero("abc"));
        assertFalse(RecoveryPolicy.isZero(""));
        assertTrue(RecoveryPolicy.isZero("00"));
    }

    @Test
    public void restoreWritesBackOriginalOrDeletes() {
        assertEquals("86400000", RecoveryPolicy.restoreValue(true, "86400000"));
        assertEquals("86400000", RecoveryPolicy.restoreValue(true, " 86400000 "));
        assertNull(RecoveryPolicy.restoreValue(true, null));
        assertNull(RecoveryPolicy.restoreValue(true, "0"));
        // 不是镜投改的：恢复「系统默认」
        assertNull(RecoveryPolicy.restoreValue(false, "86400000"));
    }

    @Test
    public void noWirelessDebuggingDetection() {
        // 集成检视 M1：只有「设置页解析不到」并且「键不存在」才算没有
        assertTrue(RecoveryPolicy.noWirelessDebugging(null, false, false));
        // 键在（不管 0 还是 1）= 有，只是关着 / 开着
        assertFalse(RecoveryPolicy.noWirelessDebugging("0", false, false));
        assertFalse(RecoveryPolicy.noWirelessDebugging("1", false, false));
        // 设置页解析得到 = 有
        assertFalse(RecoveryPolicy.noWirelessDebugging(null, false, true));
        // 读取抛异常 = 不知道，不算没有
        assertFalse(RecoveryPolicy.noWirelessDebugging(null, true, false));
        assertFalse(RecoveryPolicy.romBlocked("vivo", "V2229A", 34));
    }
    /**
     * 走查 WALK-P1 #21（第 25 轮）：OriginOS 强行停止后补发的 BOOT_COMPLETED 不当开机。真机两次（Shizuku 撤销授权杀进程、
     * am force-stop 后重开）都在同一次开机里，开机计数早已记过；修之前每次都当开机，清掉「用户停了」再起助手。
     */
    @Test
    public void replayedBootIsNotABoot() {
        // 这次开机（计数 57）已记过：补发
        assertTrue(RecoveryPolicy.bootReplay(57, 57, 3 * 3600_000L));
        assertTrue("刚开机不久被强停后补发的也认得出", RecoveryPolicy.bootReplay(57, 57, 90_000));
        // 新的一次开机：上次记的是 56
        assertFalse(RecoveryPolicy.bootReplay(57, 56, 40_000));
        assertFalse("慢 ROM 开机后十几分钟才送到，计数没记过照样当开机", RecoveryPolicy.bootReplay(57, 56, 15 * 60_000L));
        // 从没记过（新装、清过数据）
        assertFalse(RecoveryPolicy.bootReplay(57, -2, 40_000));
        // 读不到开机计数：按开机时长
        assertFalse(RecoveryPolicy.bootReplay(-1, -1, 60_000));
        assertTrue(RecoveryPolicy.bootReplay(-1, -1, RecoveryPolicy.BOOT_REPLAY_AFTER_MS + 1));
    }
}
