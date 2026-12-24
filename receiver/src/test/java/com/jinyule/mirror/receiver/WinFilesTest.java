package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import org.junit.After;
import org.junit.Test;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 读系统的视频层窗口文件（第 66 节）：内容坏了当作没读到；播放器释放期间不读。 */
public class WinFilesTest {
    private static final File F = new File("win0100");
    /** 真电视上读坏文件时，系统返回的「读到多少字节」。 */
    private static final int DRIVER_ERROR = 0x80110040;

    /** 每次 read 返回什么由子类定。 */
    private abstract static class Fake extends InputStream {
        int calls;
        boolean closed;

        abstract int next(byte[] b, int off, int len) throws IOException;

        @Override
        public int read() {
            throw new AssertionError("不该一个字节一个字节读");
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            calls++;
            return next(b, off, len);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static void use(final InputStream in) {
        WinFiles.fakeForTest(null, new WinFiles.Opener() {
            @Override
            public InputStream open(File f) {
                return in;
            }
        });
    }

    private static Fake always(final int count) {
        return new Fake() {
            @Override
            int next(byte[] b, int off, int len) {
                return count;
            }
        };
    }

    @After
    public void tearDown() {
        WinFiles.fakeForTest(null, null);
    }

    @Test
    public void readsAGoodFileInPieces() {
        Fake in = new Fake() {
            @Override
            int next(byte[] b, int off, int len) {
                if (calls > 3) return -1;
                b[off] = (byte) ('a' + calls - 1);
                b[off + 1] = '\n';
                return 2;
            }
        };
        use(in);
        assertEquals("a\nb\nc\n", WinFiles.read(F));
        assertTrue(in.closed);
    }

    /** 真电视上闪退的那次：长度是驱动的错误码。只试一次就放手，不占着文件。 */
    @Test(timeout = 5000)
    public void driverErrorAsLengthIsNotRead() {
        for (int n : new int[] {DRIVER_ERROR, -2, Integer.MIN_VALUE, 0, 8193, Integer.MAX_VALUE}) {
            Fake in = always(n);
            use(in);
            assertNull("返回 " + n, WinFiles.read(F));
            assertEquals("返回 " + n, 1, in.calls);
            assertTrue(in.closed);
        }
    }

    /** 没完没了的内容：读到上限就停，不会越占越多。 */
    @Test(timeout = 5000)
    public void endlessFileStopsAtTheLimit() {
        Fake in = always(8192);
        use(in);
        assertNull(WinFiles.read(F));
        assertTrue("读了 " + in.calls + " 次", in.calls <= WinFiles.MAX_BYTES / 8192 + 1);
        assertTrue(in.closed);
    }

    @Test
    public void fileGoneHalfwayIsNotRead() {
        Fake in = new Fake() {
            @Override
            int next(byte[] b, int off, int len) throws IOException {
                if (calls > 1) throw new IOException("ENOENT");
                b[off] = 'a';
                return 1;
            }
        };
        use(in);
        assertNull(WinFiles.read(F));
        assertTrue(in.closed);
        WinFiles.fakeForTest(null, new WinFiles.Opener() {
            @Override
            public InputStream open(File f) throws IOException {
                throw new FileNotFoundException();
            }
        });
        assertNull(WinFiles.read(F));
    }

    @Test
    public void runtimeExceptionIsNotRead() {
        use(new Fake() {
            @Override
            int next(byte[] b, int off, int len) {
                throw new IllegalArgumentException("Bad limit (capacity 8192): -2146369472");
            }
        });
        assertNull(WinFiles.read(F));
    }

    /** 有播放器在释放就不读，几个一起释放的要等全部放完；连文件夹也不看。 */
    @Test
    public void notReadUntilEveryPlayerIsReleased() {
        final AtomicInteger opened = new AtomicInteger();
        WinFiles.fakeForTest(new File("."), new WinFiles.Opener() {
            @Override
            public InputStream open(File f) {
                opened.incrementAndGet();
                return always(-1);
            }
        });
        assertTrue(WinFiles.list().length > 0);
        WinFiles.beginRelease();
        WinFiles.beginRelease();
        try {
            assertNull(WinFiles.read(F));
            assertEquals(0, WinFiles.list().length);
        } finally {
            WinFiles.endRelease();
        }
        try {
            assertNull("还有一个没放完", WinFiles.read(F));
        } finally {
            WinFiles.endRelease();
        }
        assertEquals(0, opened.get());
        assertEquals("", WinFiles.read(F));
        assertEquals(1, opened.get());
    }

    /** 正在读的那一次先读完，才开始释放。 */
    @Test(timeout = 10000)
    public void releaseWaitsForTheReadInProgress() throws Exception {
        final CountDownLatch in = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        Thread reader = blockedReader(in, go);
        final CountDownLatch released = new CountDownLatch(1);
        Thread r = new Thread(new Runnable() {
            @Override
            public void run() {
                WinFiles.beginRelease();
                released.countDown();
                WinFiles.endRelease();
            }
        });
        assertTrue(in.await(2, TimeUnit.SECONDS));
        r.start();
        assertFalse("还在读就开始释放了", released.await(100, TimeUnit.MILLISECONDS));
        go.countDown();
        assertTrue(released.await(2, TimeUnit.SECONDS));
        reader.join();
        r.join();
    }

    /** 读卡住了不能拖着播放器放不掉；卡住期间别人来读也不跟着卡。 */
    @Test(timeout = 10000)
    public void stuckReadDoesNotBlockTheRelease() throws Exception {
        final CountDownLatch in = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        Thread reader = blockedReader(in, go);
        assertTrue(in.await(2, TimeUnit.SECONDS));
        assertNull(WinFiles.read(F));
        long t = System.nanoTime();
        WinFiles.beginRelease();
        long ms = (System.nanoTime() - t) / 1000000;
        WinFiles.endRelease();
        assertTrue("等了 " + ms + " 毫秒", ms >= WinFiles.READ_WAIT_MS - 50 && ms < WinFiles.READ_WAIT_MS + 1000);
        go.countDown();
        reader.join();
    }

    private static Thread blockedReader(final CountDownLatch in, final CountDownLatch go) {
        use(new Fake() {
            @Override
            int next(byte[] b, int off, int len) {
                in.countDown();
                try {
                    go.await();
                } catch (InterruptedException ignored) {
                }
                return -1;
            }
        });
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                WinFiles.read(F);
            }
        });
        t.start();
        return t;
    }
}
