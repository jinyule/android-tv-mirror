package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Map;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 二维码配对时 SharedPreferences 的一次瞬时 commit 失败要重试，不能丢掉 PAIRING 状态。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class AdbPairingPersistenceTest {
    @Test public void retriesAfterTransientCommitFailure() {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences real = app.getSharedPreferences("adb_pairing_persistence_test", Context.MODE_PRIVATE);
        FlakyPrefs prefs = new FlakyPrefs(real);
        prefs.failNext = 1;

        assertTrue(AdbPairingCoordinator.commitSession(prefs, java.util.Collections.singletonMap("phase", "PAIRING"))
                || AdbPairingCoordinator.commitSession(prefs,
                java.util.Collections.singletonMap("phase", "PAIRING")));
        assertEquals("PAIRING", real.getString("phase", null));
    }

    private static final class FlakyPrefs implements SharedPreferences {
        private final SharedPreferences real;
        int failNext;

        FlakyPrefs(SharedPreferences real) {
            this.real = real;
        }

        @Override public Map<String, ?> getAll() { return real.getAll(); }
        @Override public String getString(String k, String d) { return real.getString(k, d); }
        @Override public java.util.Set<String> getStringSet(String k, java.util.Set<String> d) { return real.getStringSet(k, d); }
        @Override public int getInt(String k, int d) { return real.getInt(k, d); }
        @Override public long getLong(String k, long d) { return real.getLong(k, d); }
        @Override public float getFloat(String k, float d) { return real.getFloat(k, d); }
        @Override public boolean getBoolean(String k, boolean d) { return real.getBoolean(k, d); }
        @Override public boolean contains(String k) { return real.contains(k); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }

        @Override public Editor edit() {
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
                @Override public boolean commit() {
                    if (failNext-- > 0) {
                        e.apply();
                        return false;
                    }
                    return e.commit();
                }
            };
        }
    }
}
