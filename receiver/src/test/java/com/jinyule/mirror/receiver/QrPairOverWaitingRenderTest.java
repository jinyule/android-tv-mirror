package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.jinyule.mirror.proto.DiscoveryQr;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * 二维码页（不在投屏版 T52 / T54 / T55）叠在等待页上（第 31 轮）：真实渲染 1920 × 1080，
 * 叠着时整屏和「同一个二维码页叠在空白底上」逐像素一样（下面等待页的「等待投屏」、大号电视名、「上次：…」、
 * 等待页自己的二维码一点都不透出来）；二维码页撤掉后等待页和叠之前逐像素一样。
 * 修前底是 92% 暗场，T54 时电视名就夹在「已配好」和副文之间（真机截图 tv97-T54 / r4_tv_T54）。
 * 21+ 和 SDK_INT = 19（4.4 兼容分支）各一遍。设了 RENDER_OUT 时写出 PNG。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class QrPairOverWaitingRenderTest {
    private static final String WAIT_QR = DiscoveryQr.build(Arrays.asList("10.0.0.98"), 27183, "ABCD2345");

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private static WaitingView.State state() {
        WaitingView.State st = new WaitingView.State();
        st.page = WaitingView.Page.WAITING;
        st.tvName = "客厅电视";
        st.ips = Arrays.asList("10.0.0.98");
        st.clock = "18:09";
        st.date = "12 月 21 日 星期一";
        st.lastTemplate = TvText.waitLast("{phone}", "手机上停止了投屏", "今天 17:43");
        st.lastName = "iQOO 12";
        st.qr = WAIT_QR;
        return st;
    }

    private static QrPairHub.View qr() {
        return new QrPairHub.View(QrPairHub.View.Phase.QR, "sid0000a", "iQOO 12",
                QrMatrix.encode(QrPairRenderTest.QR, 10), 161_000, false);
    }

    private static QrPairHub.View after(QrPairHub.View.Phase p) {
        return new QrPairHub.View(p, "sid0000a", "iQOO 12", null, 0, false);
    }

    @Test
    public void overlayHidesWaitingPage21() throws Exception {
        check("21");
    }

    @Test
    public void overlayHidesWaitingPage19Path() throws Exception {
        render(new WaitingView(ctx()).content); // 先按 sdk 33 初始化字体等框架类
        int old = Build.VERSION.SDK_INT;
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 19);
        try {
            check("19");
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", old);
        }
    }

    private void check(String sdk) throws Exception {
        // 下面：真实的等待页（含「上次：…」和等待页自己的二维码）
        WaitingView w = new WaitingView(ctx());
        w.bind(state());
        w.content.setBackgroundColor(TvTokens.Colors.PAGE_BG);
        FrameLayout stack = new FrameLayout(ctx());
        stack.addView(w.content, match());
        QrPairView qv = new QrPairView(ctx());
        stack.addView(qv.content, match());
        Bitmap waitingOnly = render(stack);
        assertTrue("等待页的电视名一带是亮的（对照有意义）", maxLuma(waitingOnly, 700, 60, 1220, 140) > 120);
        assertTrue("等待页正中有亮的二维码", maxLuma(waitingOnly, 640, 170, 1280, 820) > 200);
        assertTrue("二维码下面有「上次」", maxLuma(waitingOnly, 500, 905, 1420, 945) > 80);

        // 对照：同一个二维码页叠在空白页底上
        FrameLayout ref = new FrameLayout(ctx());
        View blank = new View(ctx());
        blank.setBackgroundColor(TvTokens.Colors.PAGE_BG);
        ref.addView(blank, match());
        QrPairView rv = new QrPairView(ctx());
        ref.addView(rv.content, match());

        Object[][] cases = {
                {"T52", qr()},
                {"T54", after(QrPairHub.View.Phase.PAIRED)},
                {"T55", after(QrPairHub.View.Phase.EXPIRED)},
                {"T55-failed", after(QrPairHub.View.Phase.FAILED)},
        };
        for (Object[] c : cases) {
            String name = (String) c[0];
            QrPairHub.View v = (QrPairHub.View) c[1];
            qv.bind(v, 0);
            rv.bind(v, 0);
            Bitmap over = render(stack);
            save(over, "qr-over-waiting-" + name + "-" + sdk);
            Bitmap expect = render(ref);
            assertEquals(name + "：叠着时下面等待页一点都不透出来（和叠在空白底上逐像素一样）",
                    0, diffPixels(over, expect));
            // 检视 m2：区域右边界在 T52 码卡（x = 973 起）左边，免得白卡代替标题满足断言
            assertTrue(name + "：二维码页自己的标题是亮的", maxLuma(over, 96, 330, 880, 470) > 200);
        }

        // 撤掉：等待页恢复原样
        qv.bind(QrPairHub.View.NONE, 0);
        Bitmap back = render(stack);
        assertTrue("撤掉后和叠之前逐像素一样", back.sameAs(waitingOnly));
    }

    // ---------------- 工具 ----------------

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private static int luma(int c) {
        return (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000;
    }

    private static int maxLuma(Bitmap b, int l, int t, int r, int bottom) {
        int m = 0;
        for (int y = t; y < bottom; y++) {
            for (int x = l; x < r; x++) m = Math.max(m, luma(b.getPixel(x, y)));
        }
        return m;
    }

    private static int diffPixels(Bitmap a, Bitmap b) {
        int w = a.getWidth(), h = a.getHeight();
        int[] pa = new int[w * h];
        int[] pb = new int[w * h];
        a.getPixels(pa, 0, w, 0, 0, w, h);
        b.getPixels(pb, 0, w, 0, 0, w, h);
        int n = 0;
        for (int i = 0; i < pa.length; i++) {
            if (pa[i] != pb[i]) n++;
        }
        return n;
    }

    private static Bitmap render(View v) {
        v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, 1920, 1080);
        Bitmap bmp = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(bmp));
        return bmp;
    }

    private static void save(Bitmap bmp, String name) throws IOException {
        String dir = System.getenv("RENDER_OUT");
        if (dir == null || dir.isEmpty()) return;
        File d = new File(dir);
        d.mkdirs();
        try (OutputStream os = new FileOutputStream(new File(d, name + ".png"))) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
        }
    }
}
