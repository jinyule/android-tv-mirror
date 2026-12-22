package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 第 58 节：系统媒体服务卡住时，真的 {@link MirrorService} 和等待页一起走一遍——页面照常出来、手机连不上（会自己重试），
 * 判定卡住后页面写怎么办、来投的手机拿到原因，恢复后自己收起、能接手机。设了 RENDER_OUT 时另外写出渲染图。
 * 服务只听本机回环的临时端口：不占真的 27183，别人占着也能跑，局域网里也找不到它。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi", shadows = MeasuringEllipsizeShadow.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class MediaStuckTest {
    private final MediaCheckTest.FakeClock clock = new MediaCheckTest.FakeClock(3_600_000);
    private final CountDownLatch release = new CountDownLatch(1);
    private MediaCheck media;
    private MediaCheck oldMedia;
    private QrPairHub oldHub;
    private ServiceController<MirrorService> service;
    /** 占着服务要用的端口。 */
    private ServerSocket blocker;
    private ActivityController<MainActivity> page;

    @Before
    public void setUp() throws Exception {
        MirrorHub.resetTakeoverForTest();
        oldHub = QrPairHub.get();
        QrPairHub.install(new QrPairHub(new QrPairHubTest.FakeEnv()));
        FixedNics.wifi();
        media = new MediaCheck(clock);
        oldMedia = MediaCheck.installForTest(media);
        // 先占上：服务自己再来读就不算数了
        media.start(() -> {
            release.await();
            return "avc,hevc";
        }, MirrorHub::notifyChanged);
        InetAddress local = InetAddress.getByName("127.0.0.1");
        MirrorService.listenAtForTest(new InetSocketAddress(local, 0), new InetSocketAddress(local, 0));
    }

    private void up() {
        service = Robolectric.buildService(MirrorService.class).create();
        page = Robolectric.buildActivity(MainActivity.class).setup();
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
    }

    /** 服务要听的端口先被别的应用占着。 */
    private void upWithPortTaken() throws Exception {
        blocker = new ServerSocket();
        blocker.bind(new InetSocketAddress("127.0.0.1", 0));
        MirrorService.listenAtForTest(new InetSocketAddress("127.0.0.1", blocker.getLocalPort()),
                new InetSocketAddress("127.0.0.1", 0));
        up();
    }

    private void awaitListenFailure(int before) throws Exception {
        for (int i = 0; i < 200 && MirrorService.listenFailures() == before; i++) Thread.sleep(20);
        assertTrue("端口被占，该监听失败", MirrorService.listenFailures() > before);
    }

    @After
    public void tearDown() throws Exception {
        release.countDown();
        if (page != null) page.pause().stop().destroy();
        if (service != null) service.destroy();
        if (blocker != null) blocker.close();
        MirrorService.listenAtForTest(null, null);
        FixedNics.restore();
        MediaCheck.installForTest(oldMedia);
        QrPairHub.install(oldHub);
    }

    private WaitingView view() {
        return ReflectionHelpers.getField(page.get(), "view");
    }

    private String texts() {
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS);
        StringBuilder sb = new StringBuilder();
        texts(view().content, sb);
        return sb.toString();
    }

    private static void texts(View v, StringBuilder out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) texts(((ViewGroup) v).getChildAt(i), out);
        } else if (v instanceof TextView) {
            out.append(((TextView) v).getText()).append('\n');
        }
    }

    private boolean qrShown() {
        View box = ReflectionHelpers.getField(view(), "qrBox");
        return box.getVisibility() == View.VISIBLE;
    }

    /** 像手机一样连一次，返回 HELLO_ACK。 */
    private KeyValues hello() throws Exception {
        ServerSocket ss = ReflectionHelpers.getField(service.get(), "serverSocket");
        if (ss == null) throw new ConnectException("服务还没开始监听");
        assertTrue("只听本机回环", ss.getInetAddress().isLoopbackAddress());
        assertNotEquals(Protocol.DEFAULT_PORT, ss.getLocalPort());
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", ss.getLocalPort()), 2000);
            s.setSoTimeout(5000);
            MessageWriter w = new MessageWriter(s.getOutputStream());
            MessageReader r = new MessageReader(s.getInputStream());
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO, new KeyValues().put("proto", Protocol.VERSION).put("name", "测试手机")
                    .put("id", "media-stuck-1")));
            r.readPreamble();
            Message m = r.read();
            assertEquals(Protocol.HELLO_ACK, m.type);
            return m.kv();
        }
    }

    private KeyValues helloWhenListening() throws Exception {
        for (int i = 0; ; i++) {
            try {
                return hello();
            } catch (ConnectException e) {
                if (i == 100) throw e;
                Thread.sleep(50);
            }
        }
    }

    private void becomeStuck() {
        clock.awake.addAndGet(MediaCheck.STUCK_AFTER_MS);
        // 假的钟不会叫醒等着的监听线程
        synchronized (media) {
            media.notifyAll();
        }
    }

    @Test(timeout = 60000)
    public void pageShowsPhoneRefusedThenExplainedThenRecovers() throws Exception {
        up();
        // 还在读：二维码照常出；手机连不上，会自己重试
        assertTrue(texts(), qrShown());
        try {
            hello();
            fail("没读完就接了手机");
        } catch (ConnectException expected) {
            assertFalse(MirrorService.isListening());
            // 手机显示「电视已开机，但接收端还没启动」
        }

        // 找电视照常应答；单测只在本机回环上应答
        DatagramSocket udp = null;
        for (int i = 0; i < 100 && udp == null; i++) {
            udp = ReflectionHelpers.getField(service.get(), "udpSocket");
            Thread.sleep(20);
        }
        assertTrue(udp.getLocalAddress().isLoopbackAddress());
        assertNotEquals(Protocol.DISCOVERY_PORT, udp.getLocalPort());

        becomeStuck();
        String t = texts();
        assertTrue(t, t.contains(TvText.TV_MEDIA_STUCK_EB) && t.contains(TvText.TV_MEDIA_STUCK_LEAD)
                && t.contains(TvText.TV_MEDIA_STUCK_SUB));
        assertFalse(qrShown());
        KeyValues ack = helloWhenListening();
        assertEquals(0, ack.getInt("accepted", 1));
        assertTrue(ProtocolFields.isMediaStuck(ack));
        assertEquals(TvText.TV_MEDIA_STUCK_REASON, ack.get("reason", ""));
        assertEquals("avc", ack.get("decoders", ""));
        assertNull("没进播放页", MirrorHub.current());
        assertFalse("第一次来的手机也不问", MirrorHub.takeoverPromptVisible());

        release.countDown();
        for (int i = 0; i < 100 && media.state() != MediaCheck.State.READY; i++) Thread.sleep(20);
        t = texts();
        assertFalse(t, t.contains(TvText.TV_MEDIA_STUCK_EB));
        assertTrue(t, qrShown());
        ack = hello();
        assertFalse("恢复以后照常走", ProtocolFields.isMediaStuck(ack));
        assertEquals("avc,hevc", ack.get("decoders", ""));
    }

    /** 没连网时也先说播放功能卡住：重启电视才有用。 */
    @Test(timeout = 30000)
    public void stuckBeatsNoNetwork() {
        FixedNics.set();
        up();
        assertTrue(texts().contains(TvText.TV_NONET_LEAD));
        becomeStuck();
        String t = texts();
        assertTrue(t, t.contains(TvText.TV_MEDIA_STUCK_EB) && !t.contains(TvText.TV_NONET_LEAD));
    }

    /** 端口也被占着：先写监听失败和「重试」（按了才有用），端口放开以后写播放功能卡住。 */
    @Test(timeout = 60000)
    public void listenFailureBeatsStuck() throws Exception {
        int before = MirrorService.listenFailures();
        upWithPortTaken();
        assertTrue("还没去绑端口，二维码照常", qrShown());
        becomeStuck();
        awaitListenFailure(before);
        String t = texts();
        assertTrue(t, t.contains(TvText.TV_LISTENFAIL_EB) && !t.contains(TvText.TV_MEDIA_STUCK_EB));

        blocker.close();
        for (int i = 0; i < 300 && !MirrorService.isListening(); i++) Thread.sleep(20);
        t = texts();
        assertTrue(t, t.contains(TvText.TV_MEDIA_STUCK_EB) && !t.contains(TvText.TV_LISTENFAIL_EB));
    }

    /** 清单读到了、端口被占：出「重试」，不能还当成正在开始、出一张连不上的二维码。 */
    @Test(timeout = 30000)
    public void listenFailureEndsStarting() throws Exception {
        int before = MirrorService.listenFailures();
        upWithPortTaken();
        release.countDown();
        awaitListenFailure(before);
        String t = texts();
        assertTrue(t, t.contains(TvText.TV_LISTENFAIL_EB));
        assertFalse(qrShown());
    }

    /** 等待页闲置变暗以后有手机来投：被拒的同时把页面叫醒，让人看到怎么办；之后照样会再变暗。 */
    @Test(timeout = 60000)
    public void refusedPhoneWakesDimmedPage() throws Exception {
        up();
        becomeStuck();
        texts();
        for (int round = 0; round < 2; round++) {
            ShadowLooper.idleMainLooper(10 * 60_000L + 5000, TimeUnit.MILLISECONDS);
            assertTrue("闲置久了变暗", view().dimShown());
            // 假的钟不跟着走：两次来投隔开，不然第二次被当成挨得太近
            clock.awake.addAndGet(10 * 60_000L);
            assertTrue(ProtocolFields.isMediaStuck(helloWhenListening()));
            for (int i = 0; i < 100 && view().dimShown(); i++) {
                Thread.sleep(20);
                ShadowLooper.idleMainLooper();
            }
            assertFalse("被拒时叫醒", view().dimShown());
            String t = texts();
            assertTrue(t, t.contains(TvText.TV_MEDIA_STUCK_EB));
        }
    }

    /** 等待页不在前台时拒绝过手机：回到前台就算看过了，以后变暗了，一次普通的网络变化不能把它叫醒。 */
    @Test(timeout = 60000)
    public void refusalWhileHiddenDoesNotWakeLater() throws Exception {
        up();
        becomeStuck();
        texts();
        page.pause();
        assertTrue(ProtocolFields.isMediaStuck(helloWhenListening()));
        for (int i = 0; i < 200 && media.refusals() == 0; i++) Thread.sleep(20);
        assertEquals(1, media.refusals());
        ShadowLooper.idleMainLooper();
        page.resume();
        ShadowLooper.idleMainLooper(10 * 60_000L + 5000, TimeUnit.MILLISECONDS);
        assertTrue(view().dimShown());
        MirrorHub.notifyChanged();
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
        assertTrue("还是暗的", view().dimShown());
    }

    /** 被拒的手机挨着来：每次都回原因，但等待页只刷新一次。 */
    @Test(timeout = 60000)
    public void burstOfRefusalsRefreshesOnce() throws Exception {
        up();
        becomeStuck();
        helloWhenListening();
        for (int i = 0; i < 200 && media.refusals() == 0; i++) Thread.sleep(20);
        ShadowLooper.idleMainLooper();
        AtomicInteger changes = new AtomicInteger();
        MirrorHub.Listener l = (MirrorHub.Listener) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {MirrorHub.Listener.class}, (p, m, a) -> {
                    if (m.getName().equals("onChanged")) changes.incrementAndGet();
                    return m.getName().equals("equals") ? (Object) (p == a[0]) : m.getName().equals("hashCode") ? (Object) 1 : null;
                });
        MirrorHub.addListener(l);
        try {
            for (int i = 0; i < 10; i++) assertTrue(ProtocolFields.isMediaStuck(hello()));
            Thread.sleep(200);
            ShadowLooper.idleMainLooper();
            assertEquals("一秒之内不再刷新", 0, changes.get());
            clock.awake.addAndGet(MediaCheck.REFUSED_EVERY_MS);
            assertTrue(ProtocolFields.isMediaStuck(hello()));
            for (int i = 0; i < 100 && changes.get() == 0; i++) {
                Thread.sleep(20);
                ShadowLooper.idleMainLooper();
            }
            assertEquals(1, changes.get());
        } finally {
            MirrorHub.removeListener(l);
        }
    }

    /** 还在等清单时服务停了：它的监听线程醒来不再往下走，不能把后来那个服务的「正在监听」盖掉。 */
    @Test(timeout = 30000)
    public void stoppedWhileReadingLeavesFlagAlone() throws Exception {
        java.util.Set<Thread> before = Thread.getAllStackTraces().keySet();
        service = Robolectric.buildService(MirrorService.class).create();
        Thread loop = null;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().equals("镜投-TCP监听") && !before.contains(t)) loop = t;
        }
        assertNotNull(loop);
        service.destroy();
        service = null;
        ReflectionHelpers.setStaticField(MirrorService.class, "listening", true);
        try {
            release.countDown();
            loop.join(10_000);
            assertFalse(loop.isAlive());
            assertTrue(MirrorService.isListening());
        } finally {
            ReflectionHelpers.setStaticField(MirrorService.class, "listening", false);
        }
    }

    /** 0.1.5 的手机把这句话写在「电视拒绝了这次连接（…）。」里，末尾不能再带标点。 */
    @Test
    public void reasonFitsInsideOldPhonesBrackets() {
        assertTrue(TvText.TV_MEDIA_STUCK_REASON, TvText.TV_MEDIA_STUCK_REASON.matches(".*[\\u4e00-\\u9fa5]"));
    }

    /** 字都放得下，不截断、不换行。 */
    @Test
    public void render() throws Exception {
        WaitingView w = new WaitingView(ctx());
        WaitingView.State st = new WaitingView.State();
        st.page = WaitingView.Page.MEDIA_STUCK;
        st.tvName = "特别特别长的一个电视名字放在客厅里的那一台大电视";
        st.tvCode = "7F3A";
        st.ips = java.util.Collections.singletonList("10.0.0.98");
        st.net = new TvNetwork(true, true, true, "示例路由器");
        st.clock = "18:42";
        st.date = "12 月 19 日 星期六";
        w.bind(st);
        for (int[] size : new int[][] {{1920, 1080}, {1280, 720}}) {
            TvViews.Stage stage = new TvViews.Stage(ctx());
            stage.setBackgroundColor(TvTokens.Colors.PAGE_BG);
            if (w.content.getParent() != null) ((ViewGroup) w.content.getParent()).removeView(w.content);
            stage.addView(w.content, new android.widget.FrameLayout.LayoutParams(-1, -1));
            for (int pass = 0; pass < 2; pass++) {
                stage.measure(View.MeasureSpec.makeMeasureSpec(size[0], View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(size[1], View.MeasureSpec.EXACTLY));
                stage.layout(0, 0, size[0], size[1]);
                ShadowLooper.idleMainLooper();
            }
            Bitmap b = Bitmap.createBitmap(size[0], size[1], Bitmap.Config.ARGB_8888);
            stage.draw(new Canvas(b));
            String dir = System.getenv("RENDER_OUT");
            if (dir != null && !dir.isEmpty()) {
                try (OutputStream o = new FileOutputStream(new File(dir, "media-stuck-" + size[0] + ".png"))) {
                    b.compress(Bitmap.CompressFormat.PNG, 100, o);
                }
            }
            for (String f : new String[] {"msgTitle", "msgLead", "msgSub"}) {
                TextView v = ReflectionHelpers.getField(w, f);
                assertEquals(f, 1, v.getLineCount());
                assertTrue(f + " 宽 " + v.getPaint().measureText(v.getText().toString()),
                        v.getPaint().measureText(v.getText().toString())
                                <= TvTokens.Space.WAIT_MSG_W - 2 * TvTokens.Space.WAIT_MSG_PAD);
            }
        }
    }

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }
}
