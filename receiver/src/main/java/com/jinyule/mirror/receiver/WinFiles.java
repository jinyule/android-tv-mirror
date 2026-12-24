package com.jinyule.mirror.receiver;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 读系统的视频层窗口文件 /proc/msp/win*（BEHAVIOR-SPEC 第 66 节）。
 *
 * <p>窗口正在销毁时去读，海思驱动会把自己的错误码（如 0x80110040）当成「读到多少字节」返回；读的人一直占着文件，系统的
 * 销毁也走不完，播放器放不掉。所以：任何一个播放器还没释放完就不读，正在读的先读完再释放；读到的内容不对就当作没读到。
 */
final class WinFiles {
    /** 正常的窗口文件只有几 KB，超过这么多就是坏的。 */
    static final int MAX_BYTES = 64 * 1024;
    /** 释放前最多等正在读的那一次这么久：读也可能卡住，不能因此放不掉播放器。 */
    static final long READ_WAIT_MS = 300;

    interface Opener {
        InputStream open(File f) throws IOException;
    }

    private static final Opener REAL = new Opener() {
        @Override
        public InputStream open(File f) throws IOException {
            return new FileInputStream(f);
        }
    };

    static volatile File dir = new File("/proc/msp");
    private static volatile Opener opener = REAL;

    /** 整个进程共用：顶替时新连接已经在监控，旧连接的播放器还在释放。 */
    private static final ReentrantLock reading = new ReentrantLock();
    private static int releasing;

    private WinFiles() {
    }

    /** 换成假的文件夹和读法；都给 null 就换回真的。 */
    static void fakeForTest(File fakeDir, Opener fake) {
        dir = fakeDir == null ? new File("/proc/msp") : fakeDir;
        opener = fake == null ? REAL : fake;
    }

    /** 开始释放一个播放器之前调用（在释放线程上），之后不再有新的读。一定要配 {@link #endRelease}。 */
    static void beginRelease() {
        synchronized (WinFiles.class) {
            releasing++;
        }
        boolean got = false;
        try {
            got = reading.tryLock(READ_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (got) reading.unlock();
        }
    }

    static synchronized void endRelease() {
        releasing--;
    }

    private static synchronized boolean busy() {
        return releasing > 0;
    }

    /** 现在有哪些窗口文件；有播放器在释放、读不到都返回空。 */
    static File[] list() {
        File[] all = busy() ? null : dir.listFiles();
        return all == null ? new File[0] : all;
    }

    /** 读一个窗口文件；有播放器在释放、文件没了、内容不对都返回 null。 */
    static String read(File f) {
        // 上一次读还卡着就不再叠一个
        if (!reading.tryLock()) return null;
        try {
            // 拿到锁以后再看：看过以后才开始的释放，会等这把锁
            return busy() ? null : readAll(f);
        } finally {
            reading.unlock();
        }
    }

    private static String readAll(File f) {
        InputStream in = null;
        try {
            in = opener.open(f);
            byte[] buf = new byte[8192];
            StringBuilder sb = new StringBuilder(4096);
            while (true) {
                int n = in.read(buf, 0, buf.length);
                if (n == -1) return sb.toString();
                // 0 和越界的数都不是正常的读法，再读下去可能永远读不完
                if (n <= 0 || n > buf.length || sb.length() + n > MAX_BYTES) return null;
                sb.append(new String(buf, 0, n, "ISO-8859-1"));
            }
        } catch (IOException e) {
            return null;
        } catch (RuntimeException e) {
            // 系统的读法被坏数据弄乱时也会抛这一类
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
