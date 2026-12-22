package com.jinyule.mirror.sender.vd;

import com.jinyule.mirror.sender.LogFile;

import java.io.File;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 助手进程自己的日志文件（只在 debug 构建启用）：每个助手进程写自己的
 * {@code /data/local/tmp/<包名>.vdhelper.<启动时刻>-<pid>.log}（单个约 1MB，滚动时自己留一个 .1），文件建好就改成 0600
 * （助手和 adb shell 都是 shell 身份，照样能读）。几代助手不再共用一个文件、也不跨进程互相滚动（DAY2-review2 M4：
 * 新助手交接、旧助手还在收尾时，两个进程各自判断大小、改名，会往已改名 / 删掉的旧文件里写，行就丢了）。
 * 新进程开写时和每次滚动后清理别的进程留下的旧文件：按修改时间留最近的 {@link #MAX_FILES} 个、总共不超过
 * {@link #MAX_TOTAL_BYTES}，自己正在写的不删。
 *
 * <p>为什么要有：OriginOS 上偶尔有整个助手进程的 logcat 一行都看不到（连 app_process 启动时的系统行也没有，见
 * DAY2-logcat 报告），而助手是 shell 身份，写不进镜投的 files/logs（{@code FileLog}），所以写在 shell 自己的目录里。
 * 读取：{@code adb shell 'cat /data/local/tmp/com.jinyule.mirror.sender.vdhelper.*'}（按文件名里的启动时刻排序）。
 *
 * <p>用法：拿到参数就 {@link #begin}（这之后的行先排队，还不写盘；包名不合法时不建）；拿到镜投的包信息后 {@link #decide}：
 * debug 构建开始写，release 构建丢掉队列、断开，什么都不写。每行的线程名前也带 pid。
 */
final class HelperLogFile {
    static final File DIR = new File("/data/local/tmp");
    static final long MAX_BYTES = 1L << 20;
    static final int KEEP = 2;
    /** 所有助手日志文件（含各进程的 .1）最多留几个、总共多大。 */
    static final int MAX_FILES = 8;
    static final long MAX_TOTAL_BYTES = 6L << 20;
    static final int QUEUE = 4096;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    /** 合法的 application id：至少两段，每段字母开头、只有字母数字下划线。 */
    private static final Pattern PACKAGE = Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");

    private HelperLogFile() {
    }

    static boolean validPackage(String packageName) {
        return packageName != null && packageName.length() <= 255 && PACKAGE.matcher(packageName).matches();
    }

    /** 这个包所有助手日志文件的共同前缀。 */
    static String prefix(String packageName) {
        return packageName + ".vdhelper.";
    }

    /** 这个助手进程的文件名：前缀 + 启动时刻 + pid。 */
    static String fileName(String packageName, long startMs, int pid, ZoneId zone) {
        return prefix(packageName) + STAMP.format(Instant.ofEpochMilli(startMs).atZone(zone)) + "-" + pid + ".log";
    }

    /** 建好文件对象并接到 {@link Log}；还不启动写线程。包名不合法时返回 null、不接。 */
    static LogFile begin(File dir, String packageName, int pid, long startMs, ZoneId zone) {
        LogFile lf = create(dir, packageName, pid, startMs, zone, MAX_BYTES);
        if (lf != null) Log.setFile(lf);
        return lf;
    }

    /** 同 {@link #begin}，但不接到 {@link Log}（单测里模拟几个进程同时写）。 */
    static LogFile create(File dir, String packageName, int pid, long startMs, ZoneId zone, long maxBytes) {
        if (!validPackage(packageName)) return null;
        String name = fileName(packageName, startMs, pid, zone);
        LogFile lf = new LogFile(dir, name, maxBytes, KEEP, QUEUE, zone, pid + " ");
        lf.setOwnerOnly(true);
        // 自己这一路最多 KEEP 个文件、每个约 maxBytes：先给自己留出来，别的进程的旧文件只能占剩下的
        lf.setOnRotate(() -> prune(dir, packageName, name, maxBytes * KEEP));
        return lf;
    }

    /** debug 构建：清理旧文件、开始写盘，返回 true；否则断开并丢掉已排队的行，返回 false。 */
    static boolean decide(LogFile lf, boolean debuggable) {
        if (lf == null) return false;
        if (!debuggable) {
            if (Log.file() == lf) Log.setFile(null);
            lf.discard();
            return false;
        }
        // 开写前先清一次别的进程留下的旧文件（和每次滚动后一样）
        Runnable cleanup = lf.onRotate();
        if (cleanup != null) cleanup.run();
        lf.start();
        // System.exit 时把队列里剩下的写完（kill -9 只丢还没写的那一小批，每批写完都 flush）
        Runtime.getRuntime().addShutdownHook(new Thread(lf::close, "镜投-日志收尾"));
        return true;
    }

    /**
     * 删掉别的助手进程留下的旧文件：自己的（own 和 own.N）不删，其余按修改时间从新到旧，数量到 {@link #MAX_FILES}
     * 或总大小到 {@link #MAX_TOTAL_BYTES} 之后的都删。自己按 ownReserve（自己最多会写多大）算。返回删掉的个数。
     */
    static int prune(File dir, String packageName, String own, long ownReserve) {
        String prefix = prefix(packageName);
        File[] all = dir.listFiles((d, n) -> n.startsWith(prefix));
        if (all == null) return 0;
        long total = 0;
        int count = 0;
        List<File> others = new ArrayList<>();
        long ownBytes = 0;
        for (File f : all) {
            String n = f.getName();
            if (n.equals(own) || n.startsWith(own + ".")) {
                ownBytes += f.length();
                count++;
            } else {
                others.add(f);
            }
        }
        total = Math.max(ownBytes, ownReserve);
        count = Math.max(count, KEEP);
        // 修改时间相同的按文件名（带启动时刻）
        File[] sorted = others.toArray(new File[0]);
        Arrays.sort(sorted, Comparator.comparingLong(File::lastModified).thenComparing(File::getName).reversed());
        int deleted = 0;
        for (File f : sorted) {
            long len = f.length();
            if (count + 1 <= MAX_FILES && total + len <= MAX_TOTAL_BYTES) {
                count++;
                total += len;
            } else if (f.delete()) {
                deleted++;
            }
        }
        return deleted;
    }
}
