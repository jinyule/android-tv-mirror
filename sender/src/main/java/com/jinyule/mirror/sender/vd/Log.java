package com.jinyule.mirror.sender.vd;

import com.jinyule.mirror.sender.LogFile;

/**
 * 与 {@link android.util.Log} 同签名的门面：照常写 logcat；助手进程里（debug 构建）另写一份日志文件，见 {@link HelperLogFile}。
 *
 * <p>本包里跑在助手进程的类（VdHelperMain、VdShellService、Shell*、ParkedAppWatcher）不 import android.util.Log，
 * 直接用这个同包的 {@code Log}。跑在镜投进程里的类照旧 import android.util.Log（单类型导入优先于同包的类）。
 */
final class Log {
    private static volatile LogFile file;

    private Log() {
    }

    /** 接上日志文件（助手进程启动时）；传 null 断开。 */
    static void setFile(LogFile f) {
        file = f;
    }

    static LogFile file() {
        return file;
    }

    private static void toFile(char level, String tag, String msg, Throwable tr) {
        LogFile f = file;
        if (f != null) f.offer(System.currentTimeMillis(), level, tag, Thread.currentThread().getName(), msg, tr);
    }

    static int d(String tag, String msg) {
        toFile('D', tag, msg, null);
        return android.util.Log.d(tag, msg);
    }

    static int i(String tag, String msg) {
        toFile('I', tag, msg, null);
        return android.util.Log.i(tag, msg);
    }

    static int i(String tag, String msg, Throwable tr) {
        toFile('I', tag, msg, tr);
        return android.util.Log.i(tag, msg, tr);
    }

    static int w(String tag, String msg) {
        toFile('W', tag, msg, null);
        return android.util.Log.w(tag, msg);
    }

    static int w(String tag, String msg, Throwable tr) {
        toFile('W', tag, msg, tr);
        return android.util.Log.w(tag, msg, tr);
    }

    static int w(String tag, Throwable tr) {
        toFile('W', tag, "", tr);
        return android.util.Log.w(tag, tr);
    }

    static int e(String tag, String msg) {
        toFile('E', tag, msg, null);
        return android.util.Log.e(tag, msg);
    }

    static int e(String tag, String msg, Throwable tr) {
        toFile('E', tag, msg, tr);
        return android.util.Log.e(tag, msg, tr);
    }
}
