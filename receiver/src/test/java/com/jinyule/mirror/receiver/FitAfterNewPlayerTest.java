package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.view.Surface;
import android.view.View;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.ShadowSystemProperties;
import org.robolectric.util.ReflectionHelpers;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 画面铺满（第 66 节）：视频层的播放器换了新的，画面区域一定要再排一次版。
 * 这几台电视的系统只在 SurfaceView 排版时把画面位置告诉播放器；setSurface 不带位置，新播放器就按整个屏幕记着，
 * 以后真的要铺满整个屏幕时它以为没变，画面留在原来的框里。
 * 这里守住「每个新播放器起来之后都排过版」和「排的是现在该有的大小」；播放器收到以后窗口真的变了没有，只能在真机上看
 * （见第 66 节的真机表）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class FitAfterNewPlayerTest {
    private static final TvIdentity TV = new TvIdentity("电视", "1920x1080", "avc", "tv-test-1");

    private final TrustStore remembered = new TrustStore(new TextStorage.Memory(), "tv-test-1");
    private final List<Socket> clients = new ArrayList<Socket>();
    private final List<Session> sessions = new ArrayList<Session>();
    private final List<MediaPlayer> players = Collections.synchronizedList(new ArrayList<MediaPlayer>());
    private ActivityController<PlayerActivity> page;
    private ServerSocket server;
    private Surface surface;
    private MessageWriter phone;
    /** 播放器起来（prepareAsync 过）以后，画面区域排了几次版、最后一次多大。 */
    private int layouts;
    private int had;
    private String size = "";

    @Before
    public void setUp() throws IOException {
        ShadowSystemProperties.override("debug.mirror.vo", "1");
        ShadowMediaPlayer.setMediaInfoProvider(new ShadowMediaPlayer.MediaInfoProvider() {
            @Override
            public ShadowMediaPlayer.MediaInfo get(org.robolectric.shadows.util.DataSource ds) {
                return new ShadowMediaPlayer.MediaInfo(3600000, 0);
            }
        });
        ShadowMediaPlayer.setCreateListener(new ShadowMediaPlayer.CreateListener() {
            @Override
            public void onCreate(MediaPlayer mp, ShadowMediaPlayer shadow) {
                players.add(mp);
            }
        });
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        MirrorHub.resetTakeoverForTest();
        MirrorHub.useTrustStore(remembered);
        surface = new Surface(new SurfaceTexture(0));
        MirrorHub.setSurface(surface);
    }

    @After
    public void tearDown() throws Exception {
        for (Session s : sessions) s.close("测试结束", false);
        for (Session s : sessions) s.awaitStopped(3000);
        idle(0);
        MirrorHub.setSurface(null);
        if (page != null) {
            MirrorHub.removeListener(page.get());
            page.destroy();
        }
        for (Socket c : clients) c.close();
        server.close();
        MirrorHub.resetTakeoverForTest();
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    /** 同一台手机来投（再来一次 = 断网重连，顶替旧连接），带上画面尺寸。 */
    private Session cast(int width, int height) throws IOException {
        remembered.remember("A", "手机甲", "", 0);
        Socket c = new Socket("127.0.0.1", server.getLocalPort());
        clients.add(c);
        phone = new MessageWriter(c.getOutputStream());
        phone.writePreamble();
        phone.write(Message.kv(Protocol.HELLO,
                new KeyValues().put("proto", Protocol.VERSION).put("name", "手机甲").put("id", "A")));
        Session s = new Session(server.accept());
        sessions.add(s);
        s.readHello();
        assertTrue(MirrorHub.admit(s).accepted());
        s.acceptHello(TV, 1000000);
        MirrorHub.activate(s);
        assertTrue(s.video instanceof HiVoVideoPipeline);
        format(width, height);
        return s;
    }

    private void format(int width, int height) throws IOException {
        phone.write(Message.kv(Protocol.VIDEO_FORMAT, new KeyValues().put("codec", "avc").put("width", width)
                .put("height", height).put("fps", 60).put("bitrate", 8000000).put("rotation", 0)));
    }

    private void open() {
        page = Robolectric.buildActivity(PlayerActivity.class).setup();
        View v = ReflectionHelpers.getField(page.get(), "surfaceView");
        v.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                layouts++;
                size = (r - l) + "x" + (b - t);
            }
        });
    }

    private static boolean preparing(MediaPlayer p) {
        ShadowMediaPlayer.State s = Shadows.shadowOf(p).getState();
        return s != ShadowMediaPlayer.State.IDLE && s != ShadowMediaPlayer.State.INITIALIZED;
    }

    private MediaPlayer last() {
        return players.get(players.size() - 1);
    }

    /** 等到比 {@link #settle} 那时多起了一个播放器。 */
    private void awaitNewPlayer() throws InterruptedException {
        long end = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < end && (players.size() <= had || !preparing(last()))) Thread.sleep(2);
        assertTrue("没有起新播放器", players.size() > had);
        assertTrue(preparing(last()));
    }

    private void assertLaidOutAfterNewPlayer(String expected) throws InterruptedException {
        awaitNewPlayer();
        long end = System.currentTimeMillis() + 1000;
        while (System.currentTimeMillis() < end && layouts == 0) {
            idle(20);
            Thread.sleep(2);
        }
        assertTrue("新播放器起来以后画面区域没有再排版，它不知道画面该放哪", layouts > 0);
        assertEquals(expected, size);
    }

    /** 把前面该排的版都排完，从零数起。 */
    private void settle() throws InterruptedException {
        for (int i = 0; i < 20; i++) {
            idle(20);
            Thread.sleep(2);
        }
        layouts = 0;
        had = players.size();
    }

    /** 真电视上遇到的那次：断网重连顶替旧连接，播放页没关，画面尺寸也没变。 */
    @Test(timeout = 60000)
    public void reconnectWithSameSizeTellsTheNewPlayer() throws Exception {
        for (int[] wh : new int[][] {{1552, 1072, 1563}, {1920, 1080, 1920}, {736, 1072, 741}}) {
            had = players.size();
            cast(wh[0], wh[1]);
            if (page == null) open();
            awaitNewPlayer();
            settle();
            Session s = cast(wh[0], wh[1]);
            assertLaidOutAfterNewPlayer(wh[2] + "x1080");
            assertSame(s, MirrorHub.current());
        }
    }

    /** 重连的同时换了设置（尺寸变了）：排的是新的大小。 */
    @Test(timeout = 60000)
    public void reconnectWithNewSizeUsesTheNewSize() throws Exception {
        cast(1552, 1072);
        open();
        awaitNewPlayer();
        settle();
        cast(1920, 1080);
        assertLaidOutAfterNewPlayer("1920x1080");
        settle();
        cast(1552, 1072);
        assertLaidOutAfterNewPlayer("1563x1080");
    }

    /** 断网时改了铺满：重连后先到旧尺寸，几毫秒后才到新尺寸，以后到的为准。两种先后、隔多久都一样。 */
    @Test(timeout = 60000)
    public void lateSizeAfterReconnectWins() throws Exception {
        cast(1552, 1072);
        open();
        awaitNewPlayer();
        for (int gap : new int[] {0, 3, 8, 30}) {
            settle();
            cast(1552, 1072);
            Thread.sleep(gap);
            format(1920, 1080);
            awaitNewPlayer();
            settle0();
            assertTrue("隔 " + gap + " 毫秒：排过版", layouts > 0);
            assertEquals("隔 " + gap + " 毫秒", "1920x1080", size);
            settle();
            cast(1920, 1080);
            Thread.sleep(gap);
            format(1552, 1072);
            awaitNewPlayer();
            settle0();
            assertTrue("隔 " + gap + " 毫秒：排过版", layouts > 0);
            assertEquals("隔 " + gap + " 毫秒", "1563x1080", size);
        }
    }

    /** 投着投着播放器出错重建，也一样。 */
    @Test(timeout = 60000)
    public void rebuildAfterErrorTellsTheNewPlayer() throws Exception {
        cast(1552, 1072);
        open();
        awaitNewPlayer();
        settle();
        Shadows.shadowOf(last()).invokeErrorListener(1, -1004);
        idle(600);
        assertLaidOutAfterNewPlayer("1563x1080");
    }

    /** 播放器自己说放完了、重建，也一样。 */
    @Test(timeout = 60000)
    public void rebuildAfterCompletionTellsTheNewPlayer() throws Exception {
        cast(1920, 1080);
        open();
        awaitNewPlayer();
        settle();
        Shadows.shadowOf(last()).invokeCompletionListener();
        idle(400);
        assertLaidOutAfterNewPlayer("1920x1080");
    }

    /** 画面区域换了新的（回到播放页）、重新起播放器，也一样。 */
    @Test(timeout = 60000)
    public void newSurfaceTellsTheNewPlayer() throws Exception {
        cast(1552, 1072);
        open();
        awaitNewPlayer();
        settle();
        MirrorHub.setSurface(null);
        MirrorHub.setSurface(surface);
        assertLaidOutAfterNewPlayer("1563x1080");
    }

    /** 轮到排版时播放器已经在释放（刚起来会话就结束、画面区域没了）：不排，系统会去调释放掉的那个。 */
    @Test(timeout = 60000)
    public void noLayoutOnceThePlayerIsReleased() throws Exception {
        cast(1552, 1072);
        open();
        awaitNewPlayer();
        settle();
        Session s = cast(1552, 1072);
        awaitNewPlayer();
        MirrorHub.setSurface(null);
        settle0();
        assertEquals("播放器已经释放了还排版", 0, layouts);
        settle();
        MirrorHub.setSurface(surface);
        awaitNewPlayer();
        s.close("测试结束", false);
        s.awaitStopped(3000);
        settle0();
        assertEquals("会话已经结束了还排版", 0, layouts);
    }

    /** 新旧两个播放页并存的一小段：只有最后出来的那一页排版，旧页绑过的播放器早就释放了。 */
    @Test(timeout = 60000)
    public void onlyTheNewestPageLaysOut() throws Exception {
        cast(1552, 1072);
        open();
        ActivityController<PlayerActivity> old = page;
        try {
            awaitNewPlayer();
            settle();
            final int[] oldLayouts = {0};
            View v = ReflectionHelpers.getField(old.get(), "surfaceView");
            v.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                    oldLayouts[0]++;
                }
            });
            open();
            settle();
            oldLayouts[0] = 0;
            cast(1552, 1072);
            awaitNewPlayer();
            settle0();
            assertEquals("旧页也排了", 0, oldLayouts[0]);
            assertEquals("新页没排，或者排了不止一次", 1, layouts);
        } finally {
            MirrorHub.removeListener(old.get());
            old.destroy();
        }
    }

    /** 没换播放器时不多排：换尺寸只排一次，换模式不排。 */
    @Test(timeout = 60000)
    public void noExtraLayoutWithoutNewPlayer() throws Exception {
        cast(1552, 1072);
        open();
        awaitNewPlayer();
        settle();
        phone.write(Message.kv(Protocol.MODE, new KeyValues().put("mode", Protocol.MODE_QUALITY)));
        settle0();
        assertEquals(0, layouts);
        format(1920, 1080);
        settle0();
        assertEquals("1920x1080", size);
        assertEquals(1, layouts);
        assertEquals("没有多起播放器", had, players.size());
    }

    private void settle0() throws InterruptedException {
        for (int i = 0; i < 40; i++) {
            idle(20);
            Thread.sleep(5);
        }
    }
}
