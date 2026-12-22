package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.provider.Settings;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowPackageManager;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 接缝（WP-P1-int 检视修复合并；流程检视 M1）：引擎读 {@code adb_wifi_enabled} 的那一层接到 UI-A 的三参数
 * {@link RecoveryPolicy#noWirelessDebugging(String, boolean, boolean)} 上——读取抛异常记为「不知道」，不判成没有无线调试。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class VdBuiltinWirelessReadTest {
    @Test public void readFailureIsUnknownNotMissing() {
        // 读取被拒：即使解析不到设置页，也不算没有
        assertFalse(VdBuiltinEngine.noWirelessDebugging(true, () -> {
            throw new SecurityException("隐藏键不让读");
        }, () -> false));
        // 键不存在 + 解析不到设置页：没有
        assertTrue(VdBuiltinEngine.noWirelessDebugging(true, () -> null, () -> false));
        // 键不存在，但设置页解析得到：有
        assertFalse(VdBuiltinEngine.noWirelessDebugging(true, () -> null, () -> true));
        // 键是 0：只是关着
        assertFalse(VdBuiltinEngine.noWirelessDebugging(true, () -> "0", () -> false));
        // Android 11 及以下不走这条（选路另有「系统太旧」）
        AtomicInteger reads = new AtomicInteger();
        assertFalse(VdBuiltinEngine.noWirelessDebugging(false, () -> {
            reads.incrementAndGet();
            return null;
        }, () -> false));
        assertTrue(reads.get() == 0);
    }

    @Test public void resolvesWirelessDebuggingPageOrDeveloperOptions() {
        PackageManager pm = RuntimeEnvironment.getApplication().getPackageManager();
        ShadowPackageManager spm = Shadows.shadowOf(pm);
        assertFalse(VdBuiltinEngine.resolvesWdPage(pm));
        assertFalse(VdBuiltinEngine.resolvesWdPage(null));

        ComponentName dev = new ComponentName("com.android.settings", "com.android.settings.DevelopmentSettings");
        spm.addActivityIfNotPresent(dev);
        IntentFilter f = new IntentFilter(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        f.addCategory(Intent.CATEGORY_DEFAULT);
        spm.addIntentFilterForActivity(dev, f);
        assertTrue(VdBuiltinEngine.resolvesWdPage(pm));

        spm.removeActivity(dev);
        assertFalse(VdBuiltinEngine.resolvesWdPage(pm));
        spm.addActivityIfNotPresent(new ComponentName("com.android.settings",
                "com.android.settings.Settings$WirelessDebuggingActivity"));
        assertTrue(VdBuiltinEngine.resolvesWdPage(pm));
    }
}
