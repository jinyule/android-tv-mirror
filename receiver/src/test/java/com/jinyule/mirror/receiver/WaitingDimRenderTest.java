package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Build;
import android.view.View;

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
 * 等待页闲置变暗的暗场（用户 12-19 拍板）：真实渲染 1920 × 1080，按像素检查
 * 只剩时钟和电视名、亮度约 30%、二维码和按键说明都被盖住、每分钟平移后内容整体挪了对应的偏移；叫醒后恢复原样。
 * 21+ 和 SDK_INT = 19（4.4 兼容分支）各一遍。设了 RENDER_OUT 时写出 PNG。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class WaitingDimRenderTest {
    private static final String QR = DiscoveryQr.build(Arrays.asList("10.0.0.98"), 27183, "ABCD2345");

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private static WaitingView.State state() {
        WaitingView.State st = new WaitingView.State();
        st.page = WaitingView.Page.WAITING;
        st.tvName = "Example TV Model";
        st.tvCode = "7F3A";
        st.ips = Arrays.asList("10.0.0.98");
        st.clock = "23:42";
        st.date = "12 月 19 日 星期六";
        st.lastTemplate = TvText.waitLast("{phone}", "手机结束了投屏", "今天 22:10");
        st.lastName = "iQOO 12";
        st.qr = QR;
        return st;
    }

    @Test
    public void dim21() throws Exception {
        check("21");
    }

    @Test
    public void dim19Path() throws Exception {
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
        WaitingView w = new WaitingView(ctx());
        WaitingView.State st = state();
        w.bind(st);
        w.bindDim(st.clock, st.tvName, st.tvCode);
        Bitmap normal = render(w.content);

        w.showDim(true, false);
        assertTrue(w.dimShown());
        Bitmap dim0 = render(w.content);
        save(dim0, "waiting-dim-first-" + sdk);
        int[] box0 = brightBox(dim0, 8);
        assertNotNull("暗场上要有时钟和电视名", box0);
        // 亮度约 30%：最亮的像素不超过 TEXT1 的 30% 左右
        int max = maxLuma(dim0);
        int text1 = luma(TvTokens.Colors.TEXT1);
        assertTrue("最亮 " + max + " / TEXT1 " + text1, max <= Math.round(text1 * 0.33f) && max >= Math.round(text1 * 0.2f));
        // 内容在屏幕中间一块（时钟 + 名字）。第 43 轮二维码也在正中：码露在这一块上下的部分都要是黑的，
        // 码的白底是近 100% 亮度，只要透出来一点，上面「最亮不超过 30%」就会失败
        assertTrue(box0[0] > 300 && box0[2] < 1620);
        assertTrue(box0[1] > 250 && box0[3] < 830);
        assertTrue("正常页面正中有亮的二维码", maxLuma(normal, 632, 156, 1288, 250) > 200
                && maxLuma(normal, 632, 700, 1288, 812) > 200);
        assertTrue("暗场里二维码上半是黑的", maxLuma(dim0, 632, 156, 1288, 250) < 10);
        assertTrue("暗场里二维码下半是黑的", maxLuma(dim0, 632, 700, 1288, 812) < 10);
        assertTrue("正常页面底行有字", maxLuma(normal, 96, 974, 1824, 1026) > 100);
        assertTrue("暗场里二维码下面的字和底行都是黑的", maxLuma(dim0, 96, 824, 1824, 1030) < 10);

        // 一分钟后平移到第 1 个位置
        w.setDrift(1, false);
        Bitmap dim1 = render(w.content);
        save(dim1, "waiting-dim-moved-" + sdk);
        int[] box1 = brightBox(dim1, 8);
        int[] d = WaitingAwake.driftOffset(1);
        assertEquals(box0[0] + d[0], box1[0], 1);
        assertEquals(box0[1] + d[1], box1[1], 1);
        assertTrue(Math.abs(d[0]) <= 40 && Math.abs(d[1]) <= 40 && (d[0] != 0 || d[1] != 0));

        // 叫醒：恢复原样（逐像素和变暗前一样）
        w.showDim(false, false);
        assertFalse(w.dimShown());
        Bitmap back = render(w.content);
        assertTrue("叫醒后和变暗前逐像素一样", back.sameAs(normal));
        // 再次变暗从原位开始
        w.showDim(true, false);
        assertArrayEquals(box0, brightBox(render(w.content), 8));
    }

    @Test
    public void dimClosesHelpPanel() {
        WaitingView w = new WaitingView(ctx());
        w.bind(state());
        w.showHelp(true);
        assertTrue(w.helpOpen());
        w.showDim(true, false);
        assertFalse(w.helpOpen());
    }

    @Test
    public void dimWithoutTrustedClockShowsNameOnly() throws Exception {
        WaitingView w = new WaitingView(ctx());
        w.bind(state());
        w.bindDim(null, "Example TV Model", "7F3A");
        w.showDim(true, false);
        int[] box = brightBox(render(w.content), 8);
        assertNotNull(box);
        assertTrue("只有一行名字，高度小于 120：" + (box[3] - box[1]), box[3] - box[1] < 120);
    }

    // ---------------- 像素工具 ----------------

    private static int luma(int c) {
        return (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000;
    }

    private static int maxLuma(Bitmap b) {
        return maxLuma(b, 0, 0, b.getWidth(), b.getHeight());
    }

    private static int maxLuma(Bitmap b, int l, int t, int r, int bottom) {
        int m = 0;
        for (int y = t; y < bottom; y++) {
            for (int x = l; x < r; x++) m = Math.max(m, luma(b.getPixel(x, y)));
        }
        return m;
    }

    /** 亮度超过 threshold 的像素的外接框 {left, top, right, bottom}；没有时 null。 */
    private static int[] brightBox(Bitmap b, int threshold) {
        int l = Integer.MAX_VALUE, t = Integer.MAX_VALUE, r = -1, bo = -1;
        for (int y = 0; y < b.getHeight(); y++) {
            for (int x = 0; x < b.getWidth(); x++) {
                if (luma(b.getPixel(x, y)) > threshold) {
                    l = Math.min(l, x);
                    t = Math.min(t, y);
                    r = Math.max(r, x);
                    bo = Math.max(bo, y);
                }
            }
        }
        return r < 0 ? null : new int[] {l, t, r, bo};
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
