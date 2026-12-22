package com.jinyule.mirror.receiver;

import android.app.ActivityManager;
import android.content.Context;

import java.util.List;
import java.util.Locale;

/**
 * 播放页 onStop 时判断是不是屏保盖上来了（DESIGN 第 7 节：屏保不能让投屏断开）。
 * 播放页开着 FLAG_KEEP_SCREEN_ON，正常不该出现屏保；这里是兜底豁免，是否需要要真机确认。
 * API 19/21 上 getRunningAppProcesses 还能看到其他应用的进程（API 22 起只返回自己），电视正是 API 19/21。
 *
 * 两种认法（任一成立即算屏保）：
 * 1. 前台进程的包名是屏保（原来的判断，示例电视的 com.coocaa.screensaver）；
 * 2. 前台进程的进程名是屏保：创维 / 新版酷开的屏保是 com.tianci.ad 包里的 ScreensaverActivity，
 *    包名本身不像屏保（这个包还负责开屏广告和下载），但跑在单独的进程 com.tianci.ad:screensaver 里。
 */
final class ScreenSaverCheck {
    /** 已知的屏保包名（酷开）；另外包名里含 screensaver / dreams 的也算。 */
    static final String COOCAA_SCREENSAVER = "com.coocaa.screensaver";

    private ScreenSaverCheck() {}

    /** 前台进程里有屏保时返回它的包名，否则 null。 */
    static String foregroundScreenSaver(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningAppProcessInfo> procs = am == null ? null : am.getRunningAppProcesses();
            if (procs == null) return null;
            for (ActivityManager.RunningAppProcessInfo p : procs) {
                String saver = screenSaverOf(p.importance, p.processName, p.pkgList);
                if (saver != null) return saver;
            }
        } catch (RuntimeException ignored) {
            // 拿不到就当不是屏保
        }
        return null;
    }

    /**
     * 一个进程是不是前台屏保：是的话返回屏保的名字（包名，或按进程名认出时返回进程名），否则 null。
     * 包名的判断和原来一样；进程名是新加的判断，只在包名认不出时才看。
     */
    static String screenSaverOf(int importance, String processName, String[] pkgList) {
        if (importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) return null;
        if (pkgList != null) {
            for (String pkg : pkgList) {
                if (isScreenSaver(pkg)) return pkg;
            }
        }
        if (isScreenSaverProcess(processName)) return processName;
        return null;
    }

    /** 进程名的「:子进程」部分是屏保（如 com.tianci.ad:screensaver）。只看冒号后面，避免包名里碰巧带这个词的主进程。 */
    static boolean isScreenSaverProcess(String processName) {
        if (processName == null) return false;
        int colon = processName.indexOf(':');
        if (colon < 0) return false;
        String sub = processName.substring(colon + 1).toLowerCase(Locale.US);
        return sub.contains("screensaver") || sub.contains("dream");
    }

    static boolean isScreenSaver(String pkg) {
        if (pkg == null) return false;
        String p = pkg.toLowerCase(Locale.US);
        return COOCAA_SCREENSAVER.equals(p) || p.contains("screensaver") || p.contains(".dreams");
    }
}
