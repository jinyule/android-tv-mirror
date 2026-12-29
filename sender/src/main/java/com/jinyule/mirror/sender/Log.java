package com.jinyule.mirror.sender;

/**
 * 与 {@link android.util.Log} 同签名的门面：照常写 logcat，debug 构建可另外写一份到本进程的日志文件。
 * 本包的类直接用 {@code Log.i(...)}，不要 import android.util.Log。
 */
public abstract class Log {
    // App、app_process 和 Shizuku UserService 各有自己的进程和静态字段。
    // App 由 FileLog 接上私有文件，助手只由 HelperLogFile 接上，UserService 只写 logcat。
    protected static volatile LogFile file;

    protected Log() {
    }

    private static void write(char level, String tag, String msg, Throwable tr) {
        if (!BuildConfig.DEBUG) return;
        LogFile f = file;
        if (f != null) f.offer(System.currentTimeMillis(), level, tag, Thread.currentThread().getName(), msg, tr);
    }

    public static int d(String tag, String msg) {
        write('D', tag, msg, null);
        return android.util.Log.d(tag, msg);
    }

    public static int i(String tag, String msg) {
        write('I', tag, msg, null);
        return android.util.Log.i(tag, msg);
    }

    public static int w(String tag, String msg) {
        write('W', tag, msg, null);
        return android.util.Log.w(tag, msg);
    }

    public static int w(String tag, String msg, Throwable tr) {
        write('W', tag, msg, tr);
        return android.util.Log.w(tag, msg, tr);
    }

    public static int e(String tag, String msg) {
        write('E', tag, msg, null);
        return android.util.Log.e(tag, msg);
    }

    public static int e(String tag, String msg, Throwable tr) {
        write('E', tag, msg, tr);
        return android.util.Log.e(tag, msg, tr);
    }
}
