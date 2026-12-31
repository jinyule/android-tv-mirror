package com.jinyule.mirror.sender.vd;

import com.jinyule.mirror.sender.LogFile;

/** 助手进程的日志门面。debug 构建接入 {@link HelperLogFile}，传 null 断开。 */
final class Log extends com.jinyule.mirror.sender.Log {
    private Log() {}
    static void setFile(LogFile f) { file = f; }
    static LogFile file() { return file; }
}
