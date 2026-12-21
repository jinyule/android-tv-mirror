package com.local.mirror.sender.vd;

import com.local.mirror.sender.LogFile;

import java.io.File;
import java.time.ZoneId;

/**
 * 助手进程自己的日志文件（只在 debug 构建启用）：{@code /data/local/tmp/<包名>.vdhelper.log}，单个约 2MB，保留 2 个。
 *
 * <p>为什么要有：OriginOS 上偶尔有整个助手进程的 logcat 一行都看不到（连 app_process 启动时的系统行也没有，见
 * DAY2-logcat 报告），而助手是 shell 身份，写不进镜投的 files/logs（{@code FileLog}），所以写在 shell 自己的目录里。
 * 读取：{@code adb shell cat /data/local/tmp/com.local.mirror.sender.vdhelper.log}。
 *
 * <p>用法：拿到参数就 {@link #begin}（这之后的行先排队，还不写盘）；拿到镜投的包信息后 {@link #decide}：
 * debug 构建开始写，release 构建丢掉队列、断开，什么都不写。每行的线程名前带 pid，几代助手写进同一个文件也分得开。
 */
final class HelperLogFile {
    static final File DIR = new File("/data/local/tmp");
    static final long MAX_BYTES = 2L << 20;
    static final int KEEP = 2;
    static final int QUEUE = 4096;

    private HelperLogFile() {
    }

    static String fileName(String packageName) {
        return packageName + ".vdhelper.log";
    }

    /** 建好文件对象并接到 {@link Log}；还不启动写线程。 */
    static LogFile begin(File dir, String packageName, int pid, ZoneId zone) {
        LogFile lf = new LogFile(dir, fileName(packageName), MAX_BYTES, KEEP, QUEUE, zone, pid + " ");
        Log.setFile(lf);
        return lf;
    }

    /** debug 构建：开始写盘，返回 true；否则断开并丢掉已排队的行，返回 false。 */
    static boolean decide(LogFile lf, boolean debuggable) {
        if (lf == null) return false;
        if (!debuggable) {
            if (Log.file() == lf) Log.setFile(null);
            lf.discard();
            return false;
        }
        lf.start();
        // System.exit 时把队列里剩下的写完（kill -9 只丢还没写的那一小批，每批写完都 flush）
        Runtime.getRuntime().addShutdownHook(new Thread(lf::close, "镜投-日志收尾"));
        return true;
    }
}
