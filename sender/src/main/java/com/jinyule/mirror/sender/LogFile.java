package com.jinyule.mirror.sender;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 滚动日志文件（纯 Java，便于单测）。调用方线程只做格式化和非阻塞入队，队列满了就丢弃并计数；
 * 写文件在后台单线程上。当前文件超过 maxBytes 时改名为 name.1（更早的依次后移，只保留 keep 个文件）。
 * 只记 tag 以"镜投"开头的日志。镜投进程用它写 files/logs（{@link FileLog}），助手进程用它写自己的文件
 * （{@code vd.HelperLogFile}）。
 */
public final class LogFile {
    static final String TAG_PREFIX = "镜投";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS");

    private final File dir;
    private final String name;
    private final long maxBytes;
    private final int keep;
    private final ZoneId zone;
    /** 加在线程名前面（助手用来标 pid）；空串表示不加。 */
    private final String threadPrefix;
    private final ArrayBlockingQueue<String> queue;
    private final AtomicLong dropped = new AtomicLong();
    /** 已经写进文件提示过的丢弃行数。只在写线程上访问。 */
    private long droppedReported;
    private OutputStream out;
    private long size;
    /** 新建的文件改成只有属主能读写（0600）。 */
    private volatile boolean ownerOnly;
    /** 每次滚动之后在写线程上调用（助手用来清理别的进程留下的旧文件）。 */
    private volatile Runnable onRotate;
    private volatile boolean closed;
    private Thread thread;

    LogFile(File dir, String name, long maxBytes, int keep, int queueCapacity, ZoneId zone) {
        this(dir, name, maxBytes, keep, queueCapacity, zone, "");
    }

    public LogFile(File dir, String name, long maxBytes, int keep, int queueCapacity, ZoneId zone,
                   String threadPrefix) {
        this.dir = dir;
        this.threadPrefix = threadPrefix == null ? "" : threadPrefix;
        this.name = name;
        this.maxBytes = maxBytes;
        this.keep = Math.max(1, keep);
        this.zone = zone;
        this.queue = new ArrayBlockingQueue<>(queueCapacity);
    }

    /** 新建的文件改成 0600（只有属主能读写）。启动前设置。 */
    public void setOwnerOnly(boolean ownerOnly) {
        this.ownerOnly = ownerOnly;
    }

    /** 每次滚动之后调用 r（写线程上）。启动前设置。 */
    public void setOnRotate(Runnable r) {
        onRotate = r;
    }

    public Runnable onRotate() {
        return onRotate;
    }

    /** 当前文件（name）。 */
    public File file() {
        return new File(dir, name);
    }

    /** 启动后台写线程。{@link #discard} 之后不再启动。 */
    public synchronized void start() {
        if (thread != null || closed) return;
        thread = new Thread(this::loop, "镜投-日志");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    /** 入队一行（不阻塞）。不是本应用的 tag 或队列满时返回 false。 */
    public boolean offer(long timeMs, char level, String tag, String threadName, String msg, Throwable tr) {
        if (closed || tag == null || !tag.startsWith(TAG_PREFIX)) return false;
        String t = threadPrefix.isEmpty() ? threadName : threadPrefix + threadName;
        if (queue.offer(format(timeMs, level, tag, t, msg, tr, zone))) return true;
        dropped.incrementAndGet();
        return false;
    }

    /** 累计丢弃的行数。 */
    long dropped() {
        return dropped.get();
    }

    static String format(long timeMs, char level, String tag, String threadName, String msg, Throwable tr,
                         ZoneId zone) {
        StringBuilder sb = new StringBuilder(64 + (msg == null ? 4 : msg.length()));
        sb.append(TIME.format(Instant.ofEpochMilli(timeMs).atZone(zone))).append(' ')
                .append(level).append('/').append(tag).append(" [").append(threadName).append("] ")
                .append(msg).append('\n');
        if (tr != null) {
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            tr.printStackTrace(pw);
            pw.flush();
            String st = sw.toString().replace("\r\n", "\n");
            sb.append(st);
            if (!st.endsWith("\n")) sb.append('\n');
        }
        return sb.toString();
    }

    private void loop() {
        while (!closed || !queue.isEmpty()) {
            try {
                String first = queue.poll(500, TimeUnit.MILLISECONDS);
                if (first == null) continue;
                List<String> batch = new ArrayList<>();
                batch.add(first);
                queue.drainTo(batch, 255);
                write(batch);
            } catch (InterruptedException e) {
                break;
            }
        }
        writePending();
        closeFile();
    }

    /** 不写了：丢掉队列里的行，以后的 offer 一律不收，也不再建文件（没启动过写线程时用）。 */
    public void discard() {
        closed = true;
        queue.clear();
    }

    /** 把队列里的行全部写出（写线程调用；单测在没启动线程时直接调用）。 */
    public void writePending() {
        List<String> batch = new ArrayList<>();
        queue.drainTo(batch);
        if (!batch.isEmpty()) write(batch);
    }

    private synchronized void write(List<String> lines) {
        try {
            long d = dropped.get();
            if (d > droppedReported) {
                String note = format(System.currentTimeMillis(), 'W', TAG_PREFIX + ".日志", "镜投-日志",
                        "日志队列满，丢弃 " + (d - droppedReported) + " 行", null, zone);
                droppedReported = d;
                writeLine(note);
            }
            for (String l : lines) writeLine(l);
            if (out != null) out.flush();
        } catch (IOException e) {
            // 写不进去（空间满等）：关掉文件，下次重试打开，不影响投屏
            closeFile();
        }
    }

    private void writeLine(String line) throws IOException {
        byte[] b = line.getBytes(StandardCharsets.UTF_8);
        if (out != null && size > 0 && size + b.length > maxBytes) rotate();
        if (out == null) open();
        out.write(b);
        size += b.length;
    }

    private void open() throws IOException {
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("无法创建 " + dir);
        File f = new File(dir, name);
        size = f.length();
        if (size >= maxBytes) {
            rotateFiles();
            size = 0;
        }
        boolean created = !f.exists();
        out = new FileOutputStream(f, true);
        if (created && ownerOnly) restrict(f);
    }

    /** chmod 0600：先去掉所有人的读写执行，再给属主读写。 */
    static boolean restrict(File f) {
        boolean ok = f.setExecutable(false, false);
        ok &= f.setReadable(false, false) && f.setReadable(true, true);
        ok &= f.setWritable(false, false) && f.setWritable(true, true);
        return ok;
    }

    private void rotate() throws IOException {
        closeFile();
        rotateFiles();
        size = 0;
        Runnable r = onRotate;
        if (r != null) {
            try {
                r.run();
            } catch (RuntimeException ignored) {
                // 清理失败不影响写日志
            }
        }
    }

    /** name → name.1 → name.2 …，超出 keep 个的删掉。 */
    private void rotateFiles() {
        File last = new File(dir, name + "." + (keep - 1));
        if (keep == 1) last = new File(dir, name);
        if (last.exists()) last.delete();
        for (int i = keep - 2; i >= 0; i--) {
            File from = new File(dir, i == 0 ? name : name + "." + i);
            if (from.exists()) from.renameTo(new File(dir, name + "." + (i + 1)));
        }
    }

    private void closeFile() {
        if (out == null) return;
        try {
            out.close();
        } catch (IOException ignored) {
        }
        out = null;
    }

    /** 停止写线程，写完队列里剩下的行（最多等 2 秒）。 */
    public void close() {
        closed = true;
        Thread t;
        synchronized (this) {
            t = thread;
        }
        if (t != null) {
            try {
                t.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } else {
            writePending();
            synchronized (this) {
                closeFile();
            }
        }
    }
}
