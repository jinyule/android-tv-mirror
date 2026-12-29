package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.robolectric.RuntimeEnvironment;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 复检 M4：引擎记录的落盘（真的 SharedPreferences）。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class VdBuiltinPrefsTest {
    private final Context app = RuntimeEnvironment.getApplication();

    /** 旧版单独预写 by_us=true，早于写 ON 待办和改系统，不能证明写入归属。 */
    @Test public void legacyIntentDoesNotOwnUserZero() {
        android.content.SharedPreferences disk = app.getSharedPreferences("legacy_timeout", Context.MODE_PRIVATE);
        for (String step : new String[]{null, "ON", "OFF"}) {
            for (boolean reopen : new boolean[]{false, true}) {
                assertTrue(disk.edit().clear().putBoolean("no_expiry_by_us", true)
                        .putString("no_expiry_original", "604800000").putString("no_expiry_pending", step).commit());
                VdCompensationTest.FakeSystem h = new VdCompensationTest.FakeSystem();
                h.timeout = "0";
                VdBuiltinEngine.Prefs prefs = new VdBuiltinEngine.Prefs(disk);
                prefs.setNoExpiry(VdBuiltinSnapshot.NoExpiry.ON_BY_MIRROR, 1);
                assertEquals(VdBuiltinSnapshot.NoExpiry.ON_UNVERIFIED, prefs.noExpiry());
                VdCompensation comp = new VdCompensation(prefs);
                if (reopen) assertFalse(comp.resumeNoExpiry(h));
                assertTrue(comp.beginUnpair());
                assertFalse(comp.resumeNoExpiry(h));
                assertEquals("604800000", prefs.noExpiryOriginal());
                assertEquals("旧版 " + step, "0", h.timeout);
            }
        }
    }

    @Test
    public void unpairKeepsAnUnfinishedRevokeButResetsTheSwitch() {
        VdBuiltinEngine.Prefs p = new VdBuiltinEngine.Prefs(app);
        // 用户拨关了、还没撤完；随后解除配对也没收回
        assertTrue(p.beginAuto(false));
        p.clearAfterUnpair(false, true);
        assertEquals(Boolean.FALSE, p.autoPending());
        // 开关本身回默认（开）
        assertTrue(p.autoPrepare());
        // 都收回了才清
        p.clearAfterUnpair(false, false);
        assertNull(p.autoPending());
    }

    @Test
    public void refusalWritesAllThreeTogether() {
        VdBuiltinEngine.Prefs p = new VdBuiltinEngine.Prefs(app);
        p.beginAuto(true);
        assertTrue(p.refuseAuto());
        assertTrue(p.grantRefused());
        assertFalse(p.autoPrepare());
        assertNull(p.autoPending());
    }

    /**
     * 夜间复检 M4：上一次 commit 失败、内存里已是新值时，同值再写不能跳过 commit 当成已落盘。
     * 假 SharedPreferences 模拟 Android：commit 失败时内存照样改了。
     */
    @Test
    public void sameValueAfterAFailedCommitIsCommittedAgain() {
        FlakyPrefs fp = new FlakyPrefs(app.getSharedPreferences("vd_builtin_flaky", Context.MODE_PRIVATE));
        VdBuiltinEngine.Prefs p = new VdBuiltinEngine.Prefs(fp);
        fp.failNext = 1;
        assertFalse(p.setAutoPending(false));
        assertEquals("内存已经是新值", Boolean.FALSE, p.autoPending());
        fp.failNext = 1;
        assertFalse("同值也要真的写一次，写不进去就是失败", p.setAutoPending(false));
        assertTrue(p.setAutoPending(false));
        fp.failNext = 1;
        assertFalse(p.recordNoExpiry("604800000", true, "OFF"));
        fp.failNext = 1;
        assertFalse(p.recordNoExpiry("604800000", true, "OFF"));
        fp.failNext = 1;
        assertFalse(p.setAutoPending(null));
        fp.failNext = 1;
        assertFalse("清待办也一样", p.setAutoPending(null));
    }

    /** 解除配对的撤销待办预写没落盘：后面那一步自己的预写也真的写一次，写不进去就不动系统、不按成功报（夜间复检 M4）。 */
    @Test
    public void unpairWithAnUnwrittenPendingDoesNotTouchTheSystem() {
        FlakyPrefs fp = new FlakyPrefs(app.getSharedPreferences("vd_builtin_flaky2", Context.MODE_PRIVATE));
        VdCompensation comp = new VdCompensation(new VdBuiltinEngine.Prefs(fp));
        VdCompensationTest.FakeSystem sys = new VdCompensationTest.FakeSystem();
        sys.grant = true;
        sys.idle = true;
        fp.failNext = 2;
        assertFalse(comp.beginUnpair());
        assertEquals(VdBuiltinActions.Result.FAILED, comp.setAuto(sys, false));
        assertTrue("没落盘就不撤", sys.grant);
        assertTrue(sys.idle);
    }

    /** 包一层真的 SharedPreferences：前 failNext 次 commit 只改内存（apply）并返回 false。 */
    static final class FlakyPrefs implements android.content.SharedPreferences {
        private final android.content.SharedPreferences real;
        int failNext;

        FlakyPrefs(android.content.SharedPreferences real) {
            this.real = real;
        }

        @Override public java.util.Map<String, ?> getAll() { return real.getAll(); }
        @Override public String getString(String k, String d) { return real.getString(k, d); }
        @Override public java.util.Set<String> getStringSet(String k, java.util.Set<String> d) { return real.getStringSet(k, d); }
        @Override public int getInt(String k, int d) { return real.getInt(k, d); }
        @Override public long getLong(String k, long d) { return real.getLong(k, d); }
        @Override public float getFloat(String k, float d) { return real.getFloat(k, d); }
        @Override public boolean getBoolean(String k, boolean d) { return real.getBoolean(k, d); }
        @Override public boolean contains(String k) { return real.contains(k); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }

        @Override
        public Editor edit() {
            Editor e = real.edit();
            return new Editor() {
                @Override public Editor putString(String k, String v) { e.putString(k, v); return this; }
                @Override public Editor putStringSet(String k, java.util.Set<String> v) { e.putStringSet(k, v); return this; }
                @Override public Editor putInt(String k, int v) { e.putInt(k, v); return this; }
                @Override public Editor putLong(String k, long v) { e.putLong(k, v); return this; }
                @Override public Editor putFloat(String k, float v) { e.putFloat(k, v); return this; }
                @Override public Editor putBoolean(String k, boolean v) { e.putBoolean(k, v); return this; }
                @Override public Editor remove(String k) { e.remove(k); return this; }
                @Override public Editor clear() { e.clear(); return this; }
                @Override public void apply() { e.apply(); }

                @Override
                public boolean commit() {
                    if (failNext > 0) {
                        failNext--;
                        e.apply();
                        return false;
                    }
                    return e.commit();
                }
            };
        }
    }

    @Test public void confirmedWriteSurvivesReloadAndUnpairWithoutHelper() throws Exception {
        android.content.SharedPreferences disk = app.getSharedPreferences("expiry", Context.MODE_PRIVATE);
        for (String original : new String[]{null, "604800000"}) {
            assertTrue(disk.edit().clear().putBoolean("no_expiry_by_us", true).commit());
            VdCompensationTest.FakeSystem h = new VdCompensationTest.FakeSystem();
            h.timeout = original;
            assertEquals(VdBuiltinActions.Result.OK,
                    new VdCompensation(new VdBuiltinEngine.Prefs(disk)).noExpiryOn(h));
            assertFalse(disk.contains("no_expiry_by_us"));
            VdBuiltinEngine.Prefs prefs = new VdBuiltinEngine.Prefs(disk);
            assertTrue(prefs.noExpiryByUs());
            assertEquals(original, prefs.noExpiryOriginal());
            VdCompensation comp = new VdCompensation(prefs);
            assertTrue(comp.beginUnpair());
            prefs.clearAfterUnpair(comp.noExpiryPending(), comp.autoPending());
            assertTrue(new VdCompensation(new VdBuiltinEngine.Prefs(disk)).resumeNoExpiry(h));
            assertEquals(original, h.timeout);
            assertFalse(prefs.noExpiryByUs());
            assertNull(prefs.noExpiryPending());
            prefs.clearAfterUnpair(false, false);
            assertFalse(disk.contains("no_expiry_confirmed"));
        }
    }

    @Test public void failedPrewriteCannotLeaveAnExecutableIntentInMemory() throws Exception {
        FlakyPrefs fp = new FlakyPrefs(app.getSharedPreferences("expiry_flaky", Context.MODE_PRIVATE));
        VdCompensation comp = new VdCompensation(new VdBuiltinEngine.Prefs(fp));
        VdCompensationTest.FakeSystem h = new VdCompensationTest.FakeSystem();
        fp.failNext = 2;
        assertEquals(VdBuiltinActions.Result.SAVE_FAILED, comp.noExpiryOn(h));
        assertTrue(comp.resumeNoExpiry(h));
        assertEquals("604800000", h.timeout);
    }
}
