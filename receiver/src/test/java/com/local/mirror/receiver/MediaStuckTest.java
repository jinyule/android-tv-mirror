package com.local.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Message;
import com.local.mirror.proto.MessageReader;
import com.local.mirror.proto.MessageWriter;
import com.local.mirror.proto.Protocol;
import com.local.mirror.proto.ProtocolFields;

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
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 第 58 节：系统媒体服务卡住时，真的 {@link MirrorService} 和等待页一起走一遍——页面照常出来、手机连不上（会自己重试），
 * 判定卡住后页面写怎么办、来投的手机拿到原因，恢复后自己收起、能接手机。设了 RENDER_OUT 时另外写出渲染图。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi", shadows = MeasuringEllipsizeShadow.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class MediaStuckTest {
    private final AtomicLong now = new AtomicLong(3_600_000);
    private final CountDownLatch release = new CountDownLatch(1);
    private MediaCheck media;
    private MediaCheck oldMedia;
    private QrPairHub oldHub;
    private ServiceController<MirrorService> service;
    private ActivityController<MainActivity> page;

    @Before
    public void setUp() {
        MirrorHub.resetTakeoverForTest();
        oldHub = QrPairHub.get();
        QrPairHub.install(new QrPairHub(new QrPairHubTest.FakeEnv()));
        FixedNics.wifi();
        media = new MediaCheck(now::get);
        oldMedia = MediaCheck.installForTest(media);
        // 先占上：服务自己再来读就不算数了
        media.start(() -> {
            release.await();
            return "avc,hevc";
        }, MirrorHub::notifyChanged);
        service = Robolectric.buildService(MirrorService.class).create();
        page = Robolectric.buildActivity(MainActivity.class).setup();
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS);
    }

    @After
    public void tearDown() {
        release.countDown();
        page.pause().stop().destroy();
        service.destroy();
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
    private static KeyValues hello() throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", Protocol.DEFAULT_PORT), 2000);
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

    private static KeyValues helloWhenListening() throws Exception {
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
        now.addAndGet(MediaCheck.STUCK_AFTER_MS);
        // 假的钟不会叫醒等着的监听线程
        synchronized (media) {
            media.notifyAll();
        }
    }

    @Test(timeout = 60000)
    public void pageShowsPhoneRefusedThenExplainedThenRecovers() throws Exception {
        // 还在读：二维码照常出；手机连不上，会自己重试
        assertTrue(texts(), qrShown());
        try {
            hello();
            fail("没读完就接了手机");
        } catch (ConnectException expected) {
            // 手机显示「电视已开机，但接收端还没启动」
        }

        becomeStuck();
        String t = texts();
        assertTrue(t, t.contains(TvText.TV_MEDIA_STUCK_EB) && t.contains(TvText.TV_MEDIA_STUCK_LEAD)
                && t.contains(TvText.TV_MEDIA_STUCK_SUB));
        assertFalse(qrShown());
        KeyValues ack = helloWhenListening();
        assertEquals(0, ack.getInt("accepted", 1));
        assertTrue(ProtocolFields.isMediaStuck(ack));
        assertEquals(TvText.TV_MEDIA_STUCK_REASON, ack.get("reason", ""));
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
        assertTrue(texts().contains(TvText.TV_NONET_LEAD));
        becomeStuck();
        String t = texts();
        assertTrue(t, t.contains(TvText.TV_MEDIA_STUCK_EB) && !t.contains(TvText.TV_NONET_LEAD));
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
