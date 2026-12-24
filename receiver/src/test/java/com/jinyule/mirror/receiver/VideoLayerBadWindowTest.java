package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.view.Surface;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 系统里留下坏的视频层窗口文件（第 66 节）：投屏不闪退，最多退回不靠这个文件的播放方式。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 21)
public class VideoLayerBadWindowTest {
    private static final String GOOD = "Enable     :True  |Video(X/Y/W/H) :178/0/1563/1080\n"
            + "Config:12/3 |Underload:4\nSrcPTS/PTS:0x10/0x10\n";

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private final CountDownLatch fellBack = new CountDownLatch(1);
    private final AtomicInteger opened = new AtomicInteger();
    private volatile String why;
    private volatile Throwable crash;
    private volatile boolean feeding = true;
    /** 播放器准备多久；-1 = 一直没准备好。 */
    private volatile int prepareMs;
    private volatile MediaPlayer mp;
    private Thread.UncaughtExceptionHandler before;
    private HiVoVideoPipeline pipe;
    private Socket player;
    private Thread feeder;

    private final VideoPipeline.Host host = new VideoPipeline.Host() {
        @Override
        public boolean isQualityMode() {
            return false;
        }

        @Override
        public void requestKeyframe(String why) {
        }

        @Override
        public void onVideoSize(int width, int height) {
        }

        @Override
        public void onNewPlayer() {
        }

        @Override
        public void onVideoLayerFailed(String reason) {
            why = reason;
            fellBack.countDown();
        }
    };

    @Before
    public void setUp() {
        before = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                crash = e;
            }
        });
        ShadowMediaPlayer.setMediaInfoProvider(new ShadowMediaPlayer.MediaInfoProvider() {
            @Override
            public ShadowMediaPlayer.MediaInfo get(org.robolectric.shadows.util.DataSource ds) {
                return new ShadowMediaPlayer.MediaInfo(3600000, prepareMs);
            }
        });
        ShadowMediaPlayer.setCreateListener(new ShadowMediaPlayer.CreateListener() {
            @Override
            public void onCreate(MediaPlayer p, ShadowMediaPlayer shadow) {
                mp = p;
            }
        });
    }

    @After
    public void tearDown() throws Exception {
        feeding = false;
        if (feeder != null) feeder.join();
        if (pipe != null) pipe.stop();
        if (player != null) player.close();
        WinFiles.fakeForTest(null, null);
        Thread.setDefaultUncaughtExceptionHandler(before);
    }

    private void files(String... names) throws IOException {
        for (String n : names) tmp.newFile(n);
        WinFiles.fakeForTest(tmp.getRoot(), new WinFiles.Opener() {
            @Override
            public InputStream open(File f) throws IOException {
                opened.incrementAndGet();
                return content(f.getName());
            }
        });
    }

    private static InputStream content(String name) throws IOException {
        if (name.endsWith("gone")) throw new IOException("ENOENT");
        if (name.endsWith("good")) return new ByteArrayInputStream(GOOD.getBytes("US-ASCII"));
        if (name.endsWith("cut")) return new ByteArrayInputStream("Enable     :True  |Video(X/Y".getBytes("US-ASCII"));
        final boolean endless = name.endsWith("endless");
        final boolean broken = name.endsWith("throws");
        return new InputStream() {
            @Override
            public int read() {
                return read(new byte[1], 0, 1);
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (broken) throw new IllegalArgumentException("Bad limit (capacity 8192): -2146369472");
                return endless ? len : 0x80110040;
            }
        };
    }

    /** 投起来：播放器就绪、来取数据、一直有画面送进去。 */
    private void cast() throws Exception {
        pipe = new HiVoVideoPipeline(host, new Stats(), new PlayoutClock(), true, 0);
        pipe.start();
        pipe.setSurface(new Surface(new SurfaceTexture(0)));
        pipe.onFormat(new KeyValues().put("codec", "avc").put("width", 1552).put("height", 1072));
        long end = System.nanoTime() + 5000000000L;
        while (pipe.prepareMs < 0 && System.nanoTime() < end) Thread.sleep(5);
        assertTrue("播放器没就绪", pipe.prepareMs >= 0);
        player = new Socket("127.0.0.1", (Integer) ReflectionHelpers.getField(pipe, "port"));
        player.getOutputStream().write(("GET " + ReflectionHelpers.getField(pipe, "streamPath")
                + " HTTP/1.1\r\n\r\n").getBytes("US-ASCII"));
        feeder = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] sink = new byte[65536];
                byte[] frame = {0, 0, 0, 1, 0x65, 1, 2, 3};
                pipe.enqueue(new Message(Protocol.VIDEO_DATA, Protocol.FLAG_CODEC_CONFIG, 0, new byte[] {0, 0, 0, 1, 0x67, 1}));
                try {
                    while (feeding) {
                        pipe.enqueue(new Message(Protocol.VIDEO_DATA, Protocol.FLAG_KEY_FRAME, Protocol.nowUs(), frame));
                        while (player.getInputStream().available() > 0) player.getInputStream().read(sink);
                        Thread.sleep(16);
                    }
                } catch (IOException ignored) {
                } catch (InterruptedException ignored) {
                }
            }
        });
        feeder.start();
    }

    private void assertNoCrash() {
        if (crash != null) throw new AssertionError("闪退", crash);
    }

    /** 坏文件有各种坏法，全都读不出来：不闪退，约 4 秒后换备用的播放方式。下一次投屏还是这样。 */
    @Test(timeout = 60000)
    public void onlyBadFilesFallBackWithoutCrash() throws Exception {
        files("win0100", "win0101endless", "win0102throws", "win0103gone");
        cast();
        assertTrue("没有退回", fellBack.await(8, TimeUnit.SECONDS));
        assertNoCrash();
        assertTrue(why, why.contains("读不到"));
    }

    /** 坏文件旁边有好的：用好的，不退回。 */
    @Test(timeout = 60000)
    public void goodFileNextToBadOnesIsUsed() throws Exception {
        files("win0100", "win0101endless", "win0102throws", "win0103good");
        cast();
        assertFalse("不该退回：" + why, fellBack.await(5, TimeUnit.SECONDS));
        assertNoCrash();
        assertEquals("178/0/1563/1080", pipe.videoRect);
    }

    /** 只读到前半截：不闪退。 */
    @Test(timeout = 60000)
    public void cutShortDoesNotCrash() throws Exception {
        files("win0100cut");
        cast();
        Thread.sleep(1000);
        assertTrue(opened.get() > 0);
        assertNoCrash();
        assertEquals("", pipe.videoRect);
    }

    /** 旧播放器没释放完（顶替时旧连接的、释放卡住的）就不读；放完了接着读。 */
    @Test(timeout = 60000)
    public void notReadWhileAnotherPlayerIsReleasing() throws Exception {
        files("win0100good");
        WinFiles.beginRelease();
        try {
            cast();
            Thread.sleep(800);
            assertEquals("旧播放器还在释放就读了", 0, opened.get());
        } finally {
            WinFiles.endRelease();
        }
        Thread.sleep(800);
        assertTrue("放完了也没接着读", opened.get() > 0);
        assertNoCrash();
    }

    /** 播放器还没就绪就不读：这时没有画面可看，系统里剩下的窗口可能是别人正在销毁的。 */
    @Test(timeout = 60000)
    public void notReadBeforeThePlayerIsReady() throws Exception {
        files("win0100good");
        prepareMs = -1;
        pipe = new HiVoVideoPipeline(host, new Stats(), new PlayoutClock(), true, 0);
        pipe.start();
        Thread.sleep(600);
        assertEquals("还没有播放器就读了", 0, opened.get());
        pipe.setSurface(new Surface(new SurfaceTexture(0)));
        pipe.onFormat(new KeyValues().put("codec", "avc").put("width", 1552).put("height", 1072));
        Thread.sleep(800);
        assertNotNull("没起播放器", mp);
        assertEquals("播放器没就绪就读了", 0, opened.get());
        assertNoCrash();
    }

    /** 自己释放时，先等正在读的那一次读完，放完之后不再读。 */
    @Test(timeout = 60000)
    public void ownReleaseWaitsForTheRead() throws Exception {
        final CountDownLatch in = new CountDownLatch(1);
        final CountDownLatch go = new CountDownLatch(1);
        tmp.newFile("win0100");
        WinFiles.fakeForTest(tmp.getRoot(), new WinFiles.Opener() {
            @Override
            public InputStream open(File f) throws IOException {
                assertTrue("播放器没就绪就读了", pipe.prepareMs >= 0);
                opened.incrementAndGet();
                in.countDown();
                try {
                    go.await();
                } catch (InterruptedException ignored) {
                }
                return content("good");
            }
        });
        cast();
        assertTrue(in.await(3, TimeUnit.SECONDS));
        final MediaPlayer p = mp;
        Thread stop = new Thread(new Runnable() {
            @Override
            public void run() {
                pipe.stop();
            }
        });
        stop.start();
        Thread.sleep(120);
        assertNotEquals("还在读就释放了", ShadowMediaPlayer.State.END, Shadows.shadowOf(p).getState());
        go.countDown();
        stop.join();
        assertEquals(ShadowMediaPlayer.State.END, Shadows.shadowOf(p).getState());
        int n = opened.get();
        Thread.sleep(600);
        assertEquals("停了以后还在读", n, opened.get());
        assertNoCrash();
    }
}
