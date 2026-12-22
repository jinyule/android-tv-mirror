package com.jinyule.mirror.sender;

/**
 * 与 {@link android.util.Log} 同签名的门面：照常写 logcat，同时（debug 构建）写进 App 内日志文件，见 {@link FileLog}。
 * 本包的类直接用 {@code Log.i(...)}，不要 import android.util.Log。
 */
final class Log {
    private Log() {
    }

    static int d(String tag, String msg) {
        FileLog.write('D', tag, msg, null);
        return android.util.Log.d(tag, msg);
    }

    static int d(String tag, String msg, Throwable tr) {
        FileLog.write('D', tag, msg, tr);
        return android.util.Log.d(tag, msg, tr);
    }

    static int i(String tag, String msg) {
        FileLog.write('I', tag, msg, null);
        return android.util.Log.i(tag, msg);
    }

    static int i(String tag, String msg, Throwable tr) {
        FileLog.write('I', tag, msg, tr);
        return android.util.Log.i(tag, msg, tr);
    }

    static int w(String tag, String msg) {
        FileLog.write('W', tag, msg, null);
        return android.util.Log.w(tag, msg);
    }

    static int w(String tag, String msg, Throwable tr) {
        FileLog.write('W', tag, msg, tr);
        return android.util.Log.w(tag, msg, tr);
    }

    static int w(String tag, Throwable tr) {
        FileLog.write('W', tag, "", tr);
        return android.util.Log.w(tag, tr);
    }

    static int e(String tag, String msg) {
        FileLog.write('E', tag, msg, null);
        return android.util.Log.e(tag, msg);
    }

    static int e(String tag, String msg, Throwable tr) {
        FileLog.write('E', tag, msg, tr);
        return android.util.Log.e(tag, msg, tr);
    }
}
