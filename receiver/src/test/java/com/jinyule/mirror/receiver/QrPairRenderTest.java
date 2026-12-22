package com.jinyule.mirror.receiver;

import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * 渲染二维码配对页 T52–T55（DESIGN-qr-pairing §4.2），写出 PNG，和现有电视页（T 系列）放在一起比较。
 * 只在设了环境变量 RENDER_OUT 时运行。Robolectric 的真实渲染只支持 sdk 26+，画出来的是 5.0+ 那条路径；
 * 4.4 的分支在 {@link ApiLevelCompatTest} 里按 sdk 19 / 21 各量一遍、画一遍（不出图）。
 * 长名字的截断不出图：Robolectric 把 TextUtils.ellipsize 换成了原样返回，画出来不代表真机（真机走 TvViews.fitName，同现有页面）。
 * 背景：WAIT = 等待页（T52 / T54 / T55 叠在它上面，整页不透明底），CAST = 一张中灰的「投屏画面」（T53 不压暗）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class QrPairRenderTest {
    static final String QR = "WIFI:T:ADB;S:studio-k3j9x;P:Xy7Qp2Lm9Rt4;;";

    private static File outDir() {
        String dir = System.getenv("RENDER_OUT");
        assumeTrue("没设 RENDER_OUT，跳过渲染", dir != null && !dir.isEmpty());
        File f = new File(dir);
        f.mkdirs();
        return f;
    }

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private static QrPairHub.View qr(boolean casting, String name, long leftMs) {
        return new QrPairHub.View(QrPairHub.View.Phase.QR, "sid0000a", name, QrMatrix.encode(QR, 10), leftMs, casting);
    }

    private static QrPairHub.View after(QrPairHub.View.Phase p, boolean casting) {
        return new QrPairHub.View(p, "sid0000a", "iQOO 12", null, 0, casting);
    }

    @Test
    public void renderAll() throws IOException {
        File out = outDir();
        long left = 161_000; // 还剩 2:41
        save(out, "tv-T52-qr-idle", qr(false, "iQOO 12", left), false);
        save(out, "tv-T52-qr-idle-noname", qr(false, "", left), false);
        save(out, "tv-T53-qr-casting", qr(true, "iQOO 12", left), true);
        save(out, "tv-T54-qr-paired", after(QrPairHub.View.Phase.PAIRED, false), false);
        save(out, "tv-T54-qr-paired-casting", after(QrPairHub.View.Phase.PAIRED, true), true);
        save(out, "tv-T55-qr-gone", after(QrPairHub.View.Phase.EXPIRED, false), false);
        save(out, "tv-T55-qr-gone-failed", after(QrPairHub.View.Phase.FAILED, false), false);
        save(out, "tv-T55-qr-gone-casting", after(QrPairHub.View.Phase.EXPIRED, true), true);
    }

    private static void save(File dir, String name, QrPairHub.View v, boolean castBg) throws IOException {
        FrameLayout root = new FrameLayout(ctx());
        if (castBg) {
            View fake = new View(ctx());
            fake.setBackgroundColor(0xFF5A6470);
            root.addView(fake, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            WaitingView w = new WaitingView(ctx());
            WaitingView.State st = new WaitingView.State();
            st.page = WaitingView.Page.WAITING;
            st.tvName = "示例电视";
            st.ips = java.util.Collections.singletonList("10.0.0.96");
            st.clock = "18:20";
            st.date = "12 月 19 日 星期六";
            w.bind(st);
            w.content.setBackgroundColor(TvTokens.Colors.PAGE_BG);
            root.addView(w.content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        QrPairView qv = new QrPairView(ctx());
        qv.bind(v, 0);
        root.addView(qv.content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, 1920, 1080);
        // 名字截断按量好的宽度：再绑一次
        qv.bind(v, 0);
        root.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, 1920, 1080);
        Bitmap bmp = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888);
        root.draw(new Canvas(bmp));
        try (OutputStream os = new FileOutputStream(new File(dir, name + ".png"))) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
        }
    }
}
