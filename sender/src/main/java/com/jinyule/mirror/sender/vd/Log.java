package com.jinyule.mirror.sender.vd;

import com.jinyule.mirror.sender.LogFile;

/**
 * 与 {@link android.util.Log} 同签名的门面：照常写 logcat；助手进程里（debug 构建）另写一份日志文件，见 {@link HelperLogFile}。
 *
 * <p>本包里跑在助手进程的类（VdHelperMain、VdShellService、Shell*、ParkedAppWatcher）不 import android.util.Log，
 * 直接用这个同包的 {@code Log}。跑在镜投进程里的类照旧 import android.util.Log（单类型导入优先于同包的类）。
 */
final class Log extends com.jinyule.mirror.sender.Log {
    private Log() {
    }

    /** 接上日志文件（助手进程启动时）；传 null 断开。 */
    static void setFile(LogFile f) {
        file = f;
    }

    static LogFile file() {
        return file;
    }
}
