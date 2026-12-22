package com.jinyule.mirror.receiver;

import static org.junit.Assume.assumeTrue;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;

import com.jinyule.mirror.proto.Protocol;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

/**
 * 宣传页用的电视界面图（真界面代码渲染，3840 × 2160，成品缩到 1280 × 720）。平时跳过，只在设了环境变量 {@code PROMO_OUT}（输出目录）时运行；
 * 一般由 {@code tools/promo/build.sh} 调。{@code PROMO_SCENE} 是「正在投」那张底下放的风景图。
 * 二维码内容是宣传页网址，不是真的电视地址：有人拿图去扫也只会打开网页。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class PromoShotsTest {
    private static final String PAGE = "https://jinyule.github.io/android-tv-mirror/";
    private static final String PHONE = "我的手机";

    private File out;
    private Context c;
    private TvViews.Stage stage;

    @Before
    public void setUp() throws IOException {
        String dir = System.getenv("PROMO_OUT");
        assumeTrue("没设 PROMO_OUT，跳过宣传图", dir != null && !dir.isEmpty());
        out = new File(dir);
        if (!out.isDirectory() && !out.mkdirs()) throw new IOException("建不了目录 " + out);
        c = RuntimeEnvironment.getApplication();
        stage = new TvViews.Stage(c);
        Activity a = Robolectric.buildActivity(Activity.class).setup().get();
        a.setContentView(stage, new ViewGroup.LayoutParams(1920, 1080));
    }

    @Test
    public void waiting() throws IOException {
        put(waitingView().content);
        save("tv-wait");
    }

    @Test
    public void keys() throws IOException {
        TrustStore t = new TrustStore(new TextStorage.Memory(), "tv-promo");
        t.remember("phone-1", PHONE, "", System.currentTimeMillis());
        MirrorHub.useTrustStore(t);
        WaitingView w = waitingView();
        put(w.content);
        w.showHelp(true);
        save("tv-keys");
    }

    @Test
    public void confirm() throws IOException {
        FirstVisitView v = new FirstVisitView(c);
        v.setQr(PAGE);
        v.ask(PHONE, 96000);
        v.setArmed(true);
        put(v.content);
        save("tv-confirm");
    }

    /** 刚按了确认键、换到观影：左下角是模式面板。 */
    @Test
    public void playing() throws IOException {
        String scene = System.getenv("PROMO_SCENE");
        assumeTrue("没设 PROMO_SCENE，跳过", scene != null && !scene.isEmpty());
        Bitmap b = BitmapFactory.decodeFile(scene);
        if (b == null) throw new IOException("读不了 " + scene);
        ImageView video = new ImageView(c);
        video.setScaleType(ImageView.ScaleType.FIT_XY);
        video.setImageBitmap(b);
        put(video);
        PlayerModel m = new PlayerModel();
        m.onSessionStarted(PHONE, false, false, 0);
        m.onFirstFrame(0);
        m.onModeConfirmed(Protocol.MODE_QUALITY, 60000);
        PlayerOverlays o = new PlayerOverlays(c);
        put(o.content);
        o.bind(m.snapshot(60500, TakeoverPolicy.Prompt.NONE, 60500000L), null, 60500, 1920, 1080);
        save("tv-play");
    }

    private WaitingView waitingView() {
        WaitingView w = new WaitingView(c);
        WaitingView.State st = new WaitingView.State();
        st.page = WaitingView.Page.WAITING;
        st.firstTime = true;
        st.tvName = "客厅";
        st.ips = Collections.singletonList("10.0.0.11");
        st.net = new TvNetwork(true, true, false, "");
        st.clock = "20:30";
        st.date = "12 月 24 日 星期四";
        st.wallMs = System.currentTimeMillis();
        st.qr = PAGE;
        w.bind(st);
        return w;
    }

    private void put(View v) {
        stage.addView(v, new FrameLayout.LayoutParams(-1, -1));
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
    }

    private void save(String name) throws IOException {
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        // 按整 2 倍画（二维码的格子才不会有缝），再由 build.sh 缩到 1280 × 720
        int width = 3840;
        int height = 2160;
        for (int i = 0; i < 2; i++) { // 有的位置要排过一遍才算得出来
            stage.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            stage.layout(0, 0, width, height);
            ShadowLooper.idleMainLooper();
        }
        Bitmap b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        stage.draw(new Canvas(b));
        try (OutputStream o = new FileOutputStream(new File(out, name + ".png"))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, o);
        }
    }
}
