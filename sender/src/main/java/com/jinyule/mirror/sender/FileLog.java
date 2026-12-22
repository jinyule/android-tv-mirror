package com.jinyule.mirror.sender;

import android.content.Context;

import java.io.File;
import java.time.ZoneId;

/**
 * App 内日志文件（只在 debug 构建启用）：{@code files/logs/mirror.log}，单个约 2MB，保留 2 个（mirror.log、mirror.log.1）。
 * 有些 ROM 上 logcat 读不到本应用的日志，真机排查用这个。读取：
 * {@code adb exec-out run-as com.jinyule.mirror.sender cat files/logs/mirror.log}
 * 镜投助手进程（shell 身份）写不进这里，它的日志在 {@code /data/local/tmp/com.jinyule.mirror.sender.vdhelper.<启动时刻>-<pid>.log}（每个助手进程一个，见 vd.HelperLogFile）。
 */
final class FileLog {
    static final long MAX_BYTES = 2L << 20;
    static final int KEEP = 2;
    static final int QUEUE = 4096;

    private static volatile LogFile instance;

    private FileLog() {
    }

    /** 在 Activity/Service 启动时调用；可重复调用。release 构建什么都不做。 */
    static void init(Context ctx) {
        if (instance != null) return;
        Context app = ctx.getApplicationContext();
        if (!TestExtras.enabled(app.getApplicationInfo().flags)) return;
        synchronized (FileLog.class) {
            if (instance != null) return;
            LogFile lf = new LogFile(new File(app.getFilesDir(), "logs"), "mirror.log", MAX_BYTES, KEEP, QUEUE,
                    ZoneId.systemDefault());
            lf.start();
            instance = lf;
            lf.offer(System.currentTimeMillis(), 'I', "镜投.日志", Thread.currentThread().getName(),
                    "日志文件启动，进程 " + android.os.Process.myPid() + "，Android " + android.os.Build.VERSION.SDK_INT, null);
        }
    }

    static void write(char level, String tag, String msg, Throwable tr) {
        LogFile lf = instance;
        if (lf != null) lf.offer(System.currentTimeMillis(), level, tag, Thread.currentThread().getName(), msg, tr);
    }
}
