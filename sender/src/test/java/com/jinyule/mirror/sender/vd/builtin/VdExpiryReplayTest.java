package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

import com.jinyule.mirror.sender.vd.ShellOps;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.Result;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.UnpairIssue;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinEngine.Prefs;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.NoExpiry;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.EnumSet;

/** 从实际键重建旧安装、重启和解除。系统全在内存，直读和助手读取走引擎的正式处理路径。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class VdExpiryReplayTest {
    private static final String A = "3600000";
    private static final String B = "7200000";
    private static final String DEFAULT = "\u0000default";
    private final SharedPreferences disk = RuntimeEnvironment.getApplication()
            .getSharedPreferences("expiry_replay", Context.MODE_PRIVATE);

    private static class SystemState extends VdCompensationTest.FakeSystem {
        int attempts;
        boolean unreadable;
        boolean failAfterPut;

        SystemState(String value) { timeout = value; }

        @Override public String getConnectionTimeout() {
            if (unreadable) throw new IllegalStateException("模拟读取失败");
            return timeout;
        }

        @Override public boolean putConnectionTimeout(String value) {
            attempts++;
            unreadable = failAfterPut;
            return super.putConnectionTimeout(value);
        }
    }

    private EnumSet<UnpairIssue> unpair(SystemState h) {
        Prefs prefs = new Prefs(disk);
        VdCompensation c = new VdCompensation(prefs);
        EnumSet<UnpairIssue> issues = c.planUnpair();
        if (h != null) c.revokeForUnpair(h, issues);
        assertTrue(prefs.clearAfterUnpair(c.noExpiryPending(), c.autoPending()));
        return issues;
    }

    @Test public void legacyOffOnlyWithoutBothKeysRestoresDefaultOnReadyOrDirectUnpair() {
        for (boolean readyFirst : new boolean[]{false, true}) {
            for (String value : new String[]{"0", B, null}) {
                assertTrue(disk.edit().clear().putString("no_expiry_pending", "OFF").commit());
                SystemState h = new SystemState(value);
                if (readyFirst) new VdCompensation(new Prefs(disk)).afterReady(h, () -> false);
                assertTrue(unpair(h).isEmpty());
                assertEquals("0".equals(value) ? 1 : 0, h.attempts);
                assertEquals("0".equals(value) ? null : value, h.timeout);
            }
        }
    }

    @Test public void legacyOffSurvivesMigrationFailureNoHelperAndFailedRetry() {
        assertTrue(disk.edit().putString("no_expiry_pending", "OFF").commit());
        VdBuiltinPrefsTest.FlakyPrefs fp = new VdBuiltinPrefsTest.FlakyPrefs(disk);
        fp.failNext = 1;
        SystemState h = new SystemState("0");
        assertFalse(new VdCompensation(new Prefs(fp)).resumeNoExpiry(h));
        assertEquals(0, h.attempts);
        assertTrue(unpair(null).contains(UnpairIssue.EXPIRY));
        assertTrue(disk.contains("no_expiry_confirmed"));
        assertFalse(disk.getBoolean("no_expiry_confirmed", true));
        h.putFails = true;
        assertEquals(EnumSet.of(UnpairIssue.EXPIRY), unpair(h));
        h.putFails = false;
        assertTrue(new VdCompensation(new Prefs(disk)).resumeNoExpiry(h));
        assertNull(h.timeout);
        assertEquals(2, h.attempts);
    }

    @Test public void presenceOfFalseFlagOrDefaultMarkerDisqualifiesOldOff() {
        for (Boolean flag : new Boolean[]{null, false, true}) {
            for (String original : new String[]{null, DEFAULT, A}) {
                if (flag == null && original == null) continue;
                SharedPreferences.Editor e = disk.edit().clear().putString("no_expiry_pending", "OFF")
                        .putString("no_expiry_original", original);
                if (flag != null) e.putBoolean("no_expiry_by_us", flag);
                assertTrue(e.commit());
                SystemState h = new SystemState("0");
                assertEquals(EnumSet.of(UnpairIssue.EXPIRY), unpair(h));
                assertEquals(0, h.attempts);
                assertEquals(original, disk.getString("no_expiry_original", null));
                assertFalse(new Prefs(disk).noExpiryByUs());
            }
        }
    }

    @Test public void corruptOrIncompleteRecordsCannotAuthorizeEitherDirection() {
        for (String step : new String[]{"ON", "OFF", "garbage"}) {
            for (String value : new String[]{null, "0"}) {
                for (int shape = 0; shape < 5; shape++) {
                    SharedPreferences.Editor e = disk.edit().clear().putString("no_expiry_pending", step);
                    switch (shape) {
                        case 0: e.putBoolean("no_expiry_confirmed", false); break;
                        case 1: e.putBoolean("no_expiry_confirmed", true); break;
                        case 2: e.putInt("no_expiry_original", 0); break;
                        case 3: e.putString("no_expiry_confirmed", "true").putString("no_expiry_original", A); break;
                        case 4: e.putBoolean("no_expiry_confirmed", true).putString("no_expiry_original", "0"); break;
                        default: throw new AssertionError();
                    }
                    assertTrue(e.commit());
                    SystemState h = new SystemState(value);
                    new VdCompensation(new Prefs(disk)).afterReady(h, () -> false);
                    assertEquals(value != null, unpair(h).contains(UnpairIssue.EXPIRY));
                    assertEquals(0, h.attempts);
                }
            }
        }
    }

    @Test public void legacyOnIsNeverReplayedAndAmbiguousZeroIsPreservedUntilExplicitOff() {
        for (String step : new String[]{null, "ON", "OFF"}) {
            for (String original : new String[]{A, DEFAULT}) {
                assertTrue(disk.edit().clear().putBoolean("no_expiry_by_us", true)
                        .putString("no_expiry_original", original).putString("no_expiry_pending", step)
                        .putString("no_expiry", "ON_BY_MIRROR").commit());
                SystemState h = new SystemState("0");
                Prefs p = new Prefs(disk);
                assertEquals(NoExpiry.ON_UNVERIFIED, p.noExpiry());
                assertEquals(EnumSet.of(UnpairIssue.EXPIRY), unpair(h));
                assertEquals(original, disk.getString("no_expiry_original", null));
                VdCompensation c = new VdCompensation(p);
                assertEquals(Result.OK, VdBuiltinEngine.refreshExpiry(p, c, h));
                assertEquals(NoExpiry.ON_UNVERIFIED, p.noExpiry());
                assertEquals(0, h.attempts);
                h.putFails = true;
                assertEquals(Result.FAILED, VdBuiltinEngine.changeExpiry(p, c, h, false));
                assertEquals(original, disk.getString("no_expiry_original", null));
                h.putFails = false;
                assertTrue(unpair(h).isEmpty());
                assertNull(h.timeout);
            }
        }
        assertTrue(disk.edit().clear().putBoolean("no_expiry_by_us", true)
                .putString("no_expiry_original", A).putString("no_expiry_pending", "ON").commit());
        SystemState h = new SystemState(A);
        new VdCompensation(new Prefs(disk)).afterReady(h, () -> false);
        assertEquals(0, h.attempts);
    }

    @Test public void readbackFailureAndFailedRefreshNeverProveSourceOrSuccessfulUnpair() {
        for (boolean failRefresh : new boolean[]{false, true}) {
            assertTrue(disk.edit().clear().commit());
            SystemState h = new SystemState(A);
            h.putLies = true;
            h.failAfterPut = failRefresh;
            Prefs p = new Prefs(disk);
            VdCompensation c = new VdCompensation(p);
            assertEquals(failRefresh ? Result.READ_FAILED : Result.UNVERIFIED, VdBuiltinEngine.changeExpiry(p, c, h, true));
            VdBuiltinSnapshot.Builder snapshot = new VdBuiltinSnapshot.Builder();
            p.expirySnapshot(snapshot);
            assertEquals(failRefresh, snapshot.build().noExpiryReadFailed);
            if (!failRefresh) assertEquals(NoExpiry.ON_UNVERIFIED, p.noExpiry());
            assertEquals(EnumSet.of(UnpairIssue.EXPIRY), unpair(h));
            assertEquals(A, p.noExpiryOriginal());
            assertFalse(p.noExpiryByUs());
            h.unreadable = false;
            h.putLies = false;
            assertEquals(EnumSet.of(UnpairIssue.EXPIRY), unpair(h));
            assertEquals("0", h.timeout);
            assertEquals(1, h.attempts);
            h.timeout = B;
            assertTrue(unpair(h).isEmpty());
            assertEquals(B, h.timeout);
        }
    }

    @Test public void directReadInvalidatesOwnershipAndPendingRestoreBeforeReselection() {
        for (String step : new String[]{null, "OFF", "ON", "DEFAULT_OFF"}) {
            for (String external : new String[]{B, "00"}) {
                Prefs p = new Prefs(disk);
                boolean ours = step == null || "OFF".equals(step);
                assertTrue(p.recordNoExpiry(A, ours, step));
                VdCompensation c = new VdCompensation(p);
                assertEquals("00".equals(external), VdBuiltinEngine.renewalExpiry(p, c, external));
                assertFalse(p.noExpiryByUs());
                assertNull(p.noExpiryPending());
                SystemState h = new SystemState("ON".equals(step) ? A : "0");
                new VdCompensation(new Prefs(disk)).afterReady(h, () -> false);
                assertTrue(unpair(h).isEmpty());
                assertEquals(0, h.attempts);
            }
        }
    }

    @Test public void unknownDirectReadIsNotHelperConfirmedAbsence() {
        for (String direct : new String[]{null, "", "null", "-1", "invalid", "0"}) {
            for (String original : new String[]{A, null}) {
                Prefs p = new Prefs(disk);
                VdCompensation c = new VdCompensation(p);
                SystemState h = new SystemState(original);
                assertEquals(Result.OK, VdBuiltinEngine.changeExpiry(p, c, h, true));
                assertTrue(VdBuiltinEngine.renewalExpiry(p, c, direct));
                assertTrue(p.noExpiryByUs());
                assertTrue(unpair(h).isEmpty());
                assertEquals(original, h.timeout);
            }
        }
        Prefs p = new Prefs(disk);
        assertTrue(p.recordNoExpiry(A, true, null));
        SystemState h = new SystemState(null);
        assertEquals(Result.OK, VdBuiltinEngine.refreshExpiry(p, new VdCompensation(p), h));
        h.timeout = "0";
        assertTrue(unpair(h).isEmpty());
        assertEquals(0, h.attempts);
    }

    @Test public void noHistoryLeavesSystemZeroAloneAndExplicitOffUsesDefault() {
        Prefs p = new Prefs(disk);
        SystemState h = new SystemState("0");
        VdCompensation c = new VdCompensation(p);
        assertEquals(Result.OK, VdBuiltinEngine.refreshExpiry(p, c, h));
        assertEquals(NoExpiry.ON_BY_SYSTEM, p.noExpiry());
        assertTrue(unpair(h).isEmpty());
        assertEquals(0, h.attempts);
        assertEquals(Result.DEFAULTED, VdBuiltinEngine.changeExpiry(p, c, h, false));
        assertNull(h.timeout);
    }

    @Test public void unpairReportsOnlyItemsStillUnconfirmedEvenWhenPrewriteFails() {
        assertTrue(new Prefs(disk).recordNoExpiry(A, true, null));
        VdBuiltinPrefsTest.FlakyPrefs fp = new VdBuiltinPrefsTest.FlakyPrefs(disk);
        fp.failNext = 1;
        VdCompensation c = new VdCompensation(new Prefs(fp));
        EnumSet<UnpairIssue> issues = c.planUnpair();
        SystemState h = new SystemState("0");
        h.idleFails = true;
        c.revokeForUnpair(h, issues);
        assertEquals(EnumSet.of(UnpairIssue.EXPIRY, UnpairIssue.STORAGE, UnpairIssue.BATTERY), issues);
        assertEquals(0, h.attempts);
        h.idleFails = false;
        h.grantFails = true;
        assertEquals(EnumSet.of(UnpairIssue.SECURE_SETTINGS), unpair(h));
        assertEquals(A, h.timeout);
    }

    @Test public void furtherChangeBetweenRestoreAndRefreshIsNotReportedAsRestored() {
        for (boolean ours : new boolean[]{false, true}) {
            assertTrue(disk.edit().clear().commit());
            Prefs p = new Prefs(disk);
            if (ours) assertTrue(p.recordNoExpiry(A, true, null));
            SystemState h = new SystemState("0") {
                @Override public boolean putConnectionTimeout(String value) {
                    assertEquals(ours ? A : null, value);
                    boolean result = super.putConnectionTimeout(value);
                    timeout = B;
                    return result;
                }
            };
            assertEquals(Result.UNVERIFIED, VdBuiltinEngine.changeExpiry(p, new VdCompensation(p), h, false));
            assertEquals(NoExpiry.OFF, p.noExpiry());
            assertTrue(unpair(h).isEmpty());
            assertEquals(B, h.timeout);
        }
    }

    @Test public void failedConfirmationCannotUseTheInMemoryConfirmedFlag() {
        VdBuiltinPrefsTest.FlakyPrefs fp = new VdBuiltinPrefsTest.FlakyPrefs(disk);
        Prefs p = new Prefs(fp);
        SystemState h = new SystemState(A) {
            @Override public boolean putConnectionTimeout(String value) {
                fp.failNext = 1;
                return super.putConnectionTimeout(value);
            }
        };
        assertEquals(Result.SAVE_FAILED, VdBuiltinEngine.changeExpiry(p, new VdCompensation(p), h, true));
        assertFalse(p.noExpiryByUs());
        assertEquals(NoExpiry.ON_UNVERIFIED, p.noExpiry());
        assertEquals(EnumSet.of(UnpairIssue.EXPIRY), unpair(h));
        assertEquals(A, p.noExpiryOriginal());
        assertEquals("0", h.timeout);
    }

    @Test public void verifiedWriteThenRefreshFailureKeepsLastVerifiedReadAndNeedsRevoke() {
        Prefs p = new Prefs(disk);
        SystemState h = new SystemState(A);
        h.failAfterPut = true;
        assertEquals(Result.READ_FAILED, VdBuiltinEngine.changeExpiry(p, new VdCompensation(p), h, true));
        VdBuiltinSnapshot.Builder snapshot = new VdBuiltinSnapshot.Builder();
        p.expirySnapshot(snapshot);
        assertTrue(snapshot.build().noExpiryReadFailed);
        assertEquals(NoExpiry.ON_BY_MIRROR, snapshot.build().noExpiry);
        assertEquals(EnumSet.of(UnpairIssue.EXPIRY), unpair(h));
        assertEquals(A, p.noExpiryOriginal());
        h.unreadable = false;
        assertTrue(unpair(h).isEmpty());
        assertEquals(A, h.timeout);
    }

    @Test public void cacheAloneCannotAuthorizeWritingOrBeLostOnCleanup() {
        assertTrue(disk.edit().putString("no_expiry", "ON_BY_MIRROR").commit());
        Prefs p = new Prefs(disk);
        assertEquals(NoExpiry.ON_UNVERIFIED, p.noExpiry());
        SystemState h = new SystemState("0");
        assertEquals(EnumSet.of(UnpairIssue.EXPIRY), unpair(h));
        assertEquals(EnumSet.of(UnpairIssue.EXPIRY), unpair(h));
        assertEquals(0, h.attempts);
    }

    /** 写后助手已看到异值，随后用户立即重选写前值。普通刷新再也看不到中间值。 */
    @Test public void shellReadbackInvalidatesPlansBeforeRefreshAndRestart() {
        for (String path : new String[]{"on", "off", "unpair"}) {
            for (String observed : new String[]{B, "00", "null"}) {
                boolean on = "on".equals(path);
                String before = on ? A : "0";
                assertTrue(disk.edit().clear().commit());
                Prefs prefs = new Prefs(disk);
                if (!on) assertTrue(prefs.recordNoExpiry(A, true, null));
                VdCompensation c = new VdCompensation(prefs);
                SystemState h = new SystemState(before) {
                    final ShellOps ops = new ShellOps(argv -> {
                        if ("get".equals(argv.get(1))) return new ShellOps.Result(0, observed);
                        attempts++;
                        return new ShellOps.Result(0, "");
                    }, "com.example.fake");

                    @Override public String putConnectionTimeoutReadback(String target) {
                        try {
                            return ops.putConnectionTimeoutReadback(target);
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                    }

                    @Override public String getConnectionTimeout() {
                        if (attempts > 0) assertNull("刷新之前就应提交", new Prefs(disk).noExpiryPending());
                        return before;
                    }
                };
                if ("unpair".equals(path)) {
                    assertEquals(EnumSet.of(UnpairIssue.EXPIRY), unpair(h));
                } else {
                    assertEquals(Result.FAILED, VdBuiltinEngine.changeExpiry(prefs, c, h, on));
                }
                assertNull(new Prefs(disk).noExpiryPending());
                assertFalse(prefs.noExpiryByUs());
                new VdCompensation(new Prefs(disk)).afterReady(h, () -> false);
                assertEquals(1, h.attempts);
            }
        }
    }
}
