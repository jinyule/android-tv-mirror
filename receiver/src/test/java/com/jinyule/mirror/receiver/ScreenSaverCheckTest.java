package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.ActivityManager.RunningAppProcessInfo;

import org.junit.Test;

/** 屏保识别：酷开示例电视原来的包名判断不变，新加创维 / 新版酷开的进程名判断。 */
public class ScreenSaverCheckTest {
    private static final int FG = RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
    private static final int BG = RunningAppProcessInfo.IMPORTANCE_BACKGROUND;

    /** 酷开示例电视（Android 5.0）：屏保是单独的包 com.coocaa.screensaver，照旧认得出来，返回包名。 */
    @Test
    public void coocaaPackageStillRecognized() {
        assertEquals("com.coocaa.screensaver",
                ScreenSaverCheck.screenSaverOf(FG, "com.coocaa.screensaver", new String[] {"com.coocaa.screensaver"}));
        assertTrue(ScreenSaverCheck.isScreenSaver(ScreenSaverCheck.COOCAA_SCREENSAVER));
        // 进程名不规范、甚至为空时，包名判断照样生效
        assertEquals("com.coocaa.screensaver",
                ScreenSaverCheck.screenSaverOf(FG, null, new String[] {"com.coocaa.screensaver"}));
        assertEquals("包名里含 .dreams 的也算（原规则）", "com.android.dreams.basic",
                ScreenSaverCheck.screenSaverOf(FG, "com.android.dreams.basic", new String[] {"com.android.dreams.basic"}));
    }

    /** 创维 4.4 和新版酷开 5.0：屏保是 com.tianci.ad 包里的 Activity，跑在 com.tianci.ad:screensaver 进程。 */
    @Test
    public void tianciScreensaverProcessRecognized() {
        assertEquals("com.tianci.ad:screensaver",
                ScreenSaverCheck.screenSaverOf(FG, "com.tianci.ad:screensaver", new String[] {"com.tianci.ad"}));
        assertEquals("pkgList 为空也能按进程名认", "com.tianci.ad:screensaver",
                ScreenSaverCheck.screenSaverOf(FG, "com.tianci.ad:screensaver", null));
        assertTrue(ScreenSaverCheck.isScreenSaverProcess("com.tianci.ad:ScreenSaver"));
        assertTrue(ScreenSaverCheck.isScreenSaverProcess("com.example:dream"));
        // .98（10.8.0）清单里系统屏保 AdCustomDreamService 跑在 :AdDreamService
        assertTrue(ScreenSaverCheck.isScreenSaverProcess("com.tianci.ad:AdDreamService"));
    }

    /** com.tianci.ad 的主进程负责开屏广告和下载，不是屏保；包名本身也不算屏保。 */
    @Test
    public void tianciMainProcessIsNotScreensaver() {
        assertNull(ScreenSaverCheck.screenSaverOf(FG, "com.tianci.ad", new String[] {"com.tianci.ad"}));
        assertFalse(ScreenSaverCheck.isScreenSaver("com.tianci.ad"));
        assertFalse("只看冒号后面的子进程名", ScreenSaverCheck.isScreenSaverProcess("com.screensaverfan.app"));
        assertFalse(ScreenSaverCheck.isScreenSaverProcess("com.tianci.ad:push"));
        // 同一个包里的其他子进程（.98 的 com.tianci.ad 10.8.0 清单）：开机画面、网页、升级、极光推送
        assertFalse(ScreenSaverCheck.isScreenSaverProcess("com.tianci.ad:bootview"));
        assertFalse(ScreenSaverCheck.isScreenSaverProcess("com.tianci.ad:webview"));
        assertFalse(ScreenSaverCheck.isScreenSaverProcess("com.tianci.ad:adUpgrade"));
        assertFalse(ScreenSaverCheck.isScreenSaverProcess("jpush.ad.tianci.com"));
        assertFalse(ScreenSaverCheck.isScreenSaverProcess(null));
    }

    /** 不在前台的进程两种判断都不算（和原来一样只看前台）。 */
    @Test
    public void backgroundIgnored() {
        assertNull(ScreenSaverCheck.screenSaverOf(BG, "com.tianci.ad:screensaver", new String[] {"com.tianci.ad"}));
        assertNull(ScreenSaverCheck.screenSaverOf(BG, "com.coocaa.screensaver", new String[] {"com.coocaa.screensaver"}));
    }

    /** 普通前台应用（含镜投自己）不算。 */
    @Test
    public void ordinaryAppsIgnored() {
        assertNull(ScreenSaverCheck.screenSaverOf(FG, "com.jinyule.mirror.receiver",
                new String[] {"com.jinyule.mirror.receiver"}));
        assertNull(ScreenSaverCheck.screenSaverOf(FG, "com.tianci.movieplatform", null));
    }
}
