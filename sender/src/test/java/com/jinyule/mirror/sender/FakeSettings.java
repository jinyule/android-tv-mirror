package com.jinyule.mirror.sender;

import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.res.Resources;
import android.provider.Settings;

import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowPackageManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 假的系统设置（Robolectric）：包名自己定，资源里是荣耀 MagicOS 8 的叫法，记下是哪个线程来读的。 */
@SuppressWarnings("deprecation")
final class FakeSettings extends Resources {
    private static final List<String> NAMES = Arrays.asList("system_and_updates_settings", "development_settings_title",
            "enable_adb_wireless", "about_settings", "build_number");
    private static final String[] TEXTS = {"系统和更新", "开发人员选项", "无线调试", "关于手机", "版本号"};

    private final String pkg;
    final List<Thread> readers = new ArrayList<>();

    private FakeSettings(Resources base, String pkg) {
        super(base.getAssets(), base.getDisplayMetrics(), base.getConfiguration());
        this.pkg = pkg;
    }

    static FakeSettings install(String pkg) {
        Application app = RuntimeEnvironment.getApplication();
        ShadowPackageManager pm = shadowOf(app.getPackageManager());
        ComponentName home = new ComponentName(pkg, pkg + ".Settings");
        ActivityInfo ai = pm.addActivityIfNotPresent(home);
        ai.applicationInfo.flags |= ApplicationInfo.FLAG_SYSTEM;
        IntentFilter f = new IntentFilter(Settings.ACTION_SETTINGS);
        f.addCategory(Intent.CATEGORY_DEFAULT);
        pm.addIntentFilterForActivity(home, f);
        FakeSettings r = new FakeSettings(app.getResources(), pkg);
        ShadowPackageManager.resources.put(pkg, r);
        return r;
    }

    @Override public int getIdentifier(String name, String type, String defPackage) {
        synchronized (readers) { readers.add(Thread.currentThread()); }
        return pkg.equals(defPackage) ? NAMES.indexOf(name) + 1 : 0;
    }

    @Override public String getString(int id) { return TEXTS[id - 1]; }
}
