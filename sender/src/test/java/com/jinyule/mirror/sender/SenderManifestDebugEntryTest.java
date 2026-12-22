package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 真机走查 #38（WALK-P1-device §2.1）：debug 的 adb 自动化入口 {@code .AdbPairDebugAuto} 对外开放但要 DUMP 权限
 * （shell 有，普通 App 没有），而且只在 debug 源码集里——release 合并的是 main（加上 release 源码集，如果有），里面都不能出现它。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class SenderManifestDebugEntryTest {
    private static final String ALIAS = "AdbPairDebugAuto";

    /** debug 合并后的清单（单测跑的就是它）：别名在，对外开放，要 DUMP，指向调试页。 */
    @Test public void debugAliasNeedsDump() throws Exception {
        Context ctx = RuntimeEnvironment.getApplication();
        ActivityInfo ai = ctx.getPackageManager().getActivityInfo(
                new ComponentName(ctx.getPackageName(), "com.jinyule.mirror.sender." + ALIAS), PackageManager.GET_META_DATA);
        assertTrue(ai.exported);
        assertEquals("android.permission.DUMP", ai.permission);
        assertEquals("com.jinyule.mirror.sender.AdbPairDebugActivity", ai.targetActivity);
    }

    /** 源码集：只有 debug 的清单里有这个别名；main 和其他源码集（release 会合并进去的）都没有。 */
    @Test public void aliasOnlyInDebugSourceSet() throws Exception {
        File src = new File("src");
        if (!new File(src, "main/AndroidManifest.xml").isFile()) src = new File("sender/src");
        assertTrue("找不到 sender/src：" + src.getAbsolutePath(), new File(src, "main/AndroidManifest.xml").isFile());
        File[] sets = src.listFiles(File::isDirectory);
        assertTrue(sets != null && sets.length > 0);
        boolean debugHasIt = false;
        for (File set : sets) {
            File m = new File(set, "AndroidManifest.xml");
            if (!m.isFile()) continue;
            String xml = new String(Files.readAllBytes(m.toPath()), StandardCharsets.UTF_8);
            if (set.getName().equals("debug")) {
                debugHasIt = xml.contains("." + ALIAS);
            } else {
                assertFalse(set.getName() + " 清单里不能有 " + ALIAS, xml.contains(ALIAS));
            }
        }
        assertTrue(debugHasIt);
    }
}
