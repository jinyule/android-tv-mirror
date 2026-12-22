package com.jinyule.mirror.receiver;

import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

/**
 * 渲染等待页和播放页浮层，写出 PNG 和原始像素，用来和改动前的提交逐像素对比（报告 WP-receiver-api19 §4）。
 * 只在设了环境变量 RENDER_OUT（输出目录）时运行，平时跳过。
 * Robolectric 的真实渲染（NATIVE 图形模式）只支持 sdk 26+；所有 API 兼容分支都是 SDK_INT >= 21 走原来的代码，
 * 所以这里画出来的就是 5.0+ 的那条路径。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class RenderParityTest {

    private static File outDir() {
        String dir = System.getenv("RENDER_OUT");
        assumeTrue("没设 RENDER_OUT，跳过渲染对比", dir != null && !dir.isEmpty());
        File f = new File(dir);
        f.mkdirs();
        return f;
    }

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    @Test
    public void waitingFirstTime() throws IOException {
        File out = outDir();
        WaitingView w = new WaitingView(ctx());
        WaitingView.State st = waitingState();
        st.firstTime = true;
        w.bind(st);
        save(w.content, out, "waiting-first");
    }

    /**
     * 电视是 hdpi（240dpi）：这个配置下 drawable-hdpi 里有 4.4 专用的 48px 品牌图标 PNG，
     * 21+ 必须仍然取 drawable-anydpi-v21 的矢量图（像素与改动前一致）。
     */
    @Test
    @Config(qualifiers = "w1280dp-h720dp-land-hdpi")
    public void waitingFirstHdpi() throws IOException {
        File out = outDir();
        WaitingView w = new WaitingView(ctx());
        WaitingView.State st = waitingState();
        st.firstTime = true;
        w.bind(st);
        save(w.content, out, "waiting-first-hdpi");
    }

    @Test
    public void waitingDaily() throws IOException {
        File out = outDir();
        WaitingView w = new WaitingView(ctx());
        WaitingView.State st = waitingState();
        st.lastTemplate = TvText.waitLast("{phone}", "手机结束了投屏", "今天 16:20");
        st.lastName = "手机A";
        w.bind(st);
        save(w.content, out, "waiting-daily");
    }

    @Test
    public void overlayKeyHintStrip() throws IOException {
        File out = outDir();
        PlayerModel m = playing();
        renderOverlays(out, "overlay-strip", m.snapshot(500, TakeoverPolicy.Prompt.NONE, 500000L));
    }

    /** T38「已接上手机的声音」加大版（琥珀喇叭图标，走 TvViews.icon 的染色分支）。 */
    @Test
    public void overlayAudioJoined() throws IOException {
        File out = outDir();
        PlayerModel m = playing();
        m.onAudioJoined(5000, 5000);
        renderOverlays(out, "overlay-t38", m.snapshot(5100, TakeoverPolicy.Prompt.NONE, 5100000L));
    }

    @Test
    public void overlayPromptBar() throws IOException {
        File out = outDir();
        PlayerModel m = playing();
        long shownUs = 10000000L;
        TakeoverPolicy.Prompt p = new TakeoverPolicy.Prompt(true, "手机B", 1000000L, -1, shownUs, 1);
        renderOverlays(out, "overlay-prompt", m.snapshot(13000, p, shownUs + 3000000L));
    }

    @Test
    public void overlayPromptChip() throws IOException {
        File out = outDir();
        PlayerModel m = playing();
        long shownUs = 10000000L;
        TakeoverPolicy.Prompt p = new TakeoverPolicy.Prompt(true, "手机B", 1000000L, -1, shownUs, 1);
        PlayerOverlays o = new PlayerOverlays(ctx());
        attach(o.content);
        // 先出长条，8 秒后缩成角卡（角卡要等长条淡出完的下一次刷新才出）
        o.bind(m.snapshot(10000, p, shownUs), null, 10000, 1920, 864);
        settle();
        o.bind(m.snapshot(18000, p, shownUs + 8000000L), null, 18000, 1920, 864);
        settle();
        o.bind(m.snapshot(18250, p, shownUs + 8250000L), null, 18250, 1920, 864);
        settle();
        save(o.content, out, "overlay-chip");
    }

    private static WaitingView.State waitingState() {
        WaitingView.State st = new WaitingView.State();
        st.page = WaitingView.Page.WAITING;
        st.tvName = "Skyworth 8H73 E6000";
        st.ips = Collections.singletonList("10.0.0.97");
        st.clock = "16:31";
        st.date = "12 月 19 日 星期六";
        return st;
    }

    private static PlayerModel playing() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, 0);
        m.onFirstFrame(0);
        return m;
    }

    private void renderOverlays(File out, String name, PlayerModel.Snapshot s) throws IOException {
        PlayerOverlays o = new PlayerOverlays(ctx());
        attach(o.content);
        o.bind(s, null, 0, 1920, 864);
        settle();
        save(o.content, out, name);
    }

    /** 浮层的淡入动画（ViewPropertyAnimator）要挂到窗口上才会启动。 */
    private static void attach(View v) {
        android.app.Activity a = org.robolectric.Robolectric.buildActivity(android.app.Activity.class).setup().get();
        a.setContentView(v, new android.view.ViewGroup.LayoutParams(1920, 1080));
        settle();
    }

    /** 让淡入动画走完。 */
    private static void settle() {
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
    }

    private static void save(View v, File dir, String name) throws IOException {
        v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, 1920, 1080);
        settle();
        Bitmap bmp = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(bmp));
        try (OutputStream os = new FileOutputStream(new File(dir, name + ".png"))) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
        }
        ByteBuffer raw = ByteBuffer.allocate(bmp.getByteCount());
        bmp.copyPixelsToBuffer(raw);
        try (OutputStream os = new FileOutputStream(new File(dir, name + ".rgba"))) {
            os.write(raw.array());
        }
    }
}
