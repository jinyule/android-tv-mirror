package com.local.mirror.receiver;

import android.app.ActivityManager;
import android.content.Context;

import java.util.List;
import java.util.Locale;

/**
 * 播放页 onStop 时判断是不是屏保盖上来了（DESIGN 第 7 节：屏保不能让投屏断开）。
 * 播放页开着 FLAG_KEEP_SCREEN_ON，正常不该出现屏保；这里是兜底豁免，是否需要要真机确认。
 * API 21 上 getRunningAppProcesses 还能看到其他应用的进程（API 22 起只返回自己），本机正是 API 21。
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
                if (p.importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND || p.pkgList == null) {
                    continue;
                }
                for (String pkg : p.pkgList) {
                    if (isScreenSaver(pkg)) return pkg;
                }
            }
        } catch (RuntimeException ignored) {
            // 拿不到就当不是屏保
        }
        return null;
    }

    static boolean isScreenSaver(String pkg) {
        if (pkg == null) return false;
        String p = pkg.toLowerCase(Locale.US);
        return COOCAA_SCREENSAVER.equals(p) || p.contains("screensaver") || p.contains(".dreams");
    }
}
