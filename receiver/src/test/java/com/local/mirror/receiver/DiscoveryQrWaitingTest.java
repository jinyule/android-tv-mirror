package com.local.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Build;
import android.view.View;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.local.mirror.proto.DiscoveryQr;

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
import java.util.EnumMap;
import java.util.Map;

/**
 * 等待页的发现二维码（扫码添加电视）：真实渲染整页 1920 × 1080，用 ZXing 从截图里把码解出来核对内容；
 * 检查码的大小和位置不压到别的内容。4.4 的路径用 SDK_INT = 19 走一遍（Robolectric 真实渲染只支持 sdk 26+，
 * 这里把 Build.VERSION.SDK_INT 改成 19，让 TvViews 的兼容分支走 4.4 那一支）。
 * 设了环境变量 RENDER_OUT 时另外写出 PNG（报告用的渲染图）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class DiscoveryQrWaitingTest {
    private static final String ID = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";
    private static final String CONTENT = DiscoveryQr.build(Arrays.asList("10.0.0.98", "192.168.1.12"), 27183, ID,
            "Skyworth 8H84 E6200", "ABCD2345");

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private static WaitingView.State state(boolean first, String qr) {
        WaitingView.State st = new WaitingView.State();
        st.page = WaitingView.Page.WAITING;
        st.tvName = "Skyworth 8H84 E6200";
        st.ips = Arrays.asList("10.0.0.98", "192.168.1.12");
        st.clock = "18:42";
        st.date = "12 月 19 日 星期六";
        st.firstTime = first;
        if (!first) {
            st.lastTemplate = TvText.waitLast("{phone}", "手机结束了投屏", "今天 16:20");
            st.lastName = "iQOO 12";
        }
        st.qr = qr;
        return st;
    }

    @Test
    public void decodesFromRenderedPage21() throws Exception {
        assertDecodes(true, "21");
        assertDecodes(false, "21");
    }

    @Test
    public void decodesFromRenderedPage19Path() throws Exception {
        // 先按 sdk 33 把字体等框架类初始化好（它们的静态初始化按 SDK_INT 分支，改成 19 后再初始化会失败）
        render(new WaitingView(ctx()).content);
        int old = Build.VERSION.SDK_INT;
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 19);
        try {
            assertDecodes(true, "19");
            assertDecodes(false, "19");
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", old);
        }
    }

    private void assertDecodes(boolean first, String sdk) throws Exception {
        WaitingView w = new WaitingView(ctx());
        w.bind(state(first, CONTENT));
        Bitmap bmp = render(w.content);
        assertEquals(CONTENT, decode(bmp));
        save(bmp, (first ? "waiting-first-qr-" : "waiting-daily-qr-") + sdk);
        // 对照：同样的页面不带码（和现在的等待页一样）
        WaitingView plain = new WaitingView(ctx());
        plain.bind(state(first, null));
        save(render(plain.content), (first ? "waiting-first-noqr-" : "waiting-daily-noqr-") + sdk);
    }

    @Test
    public void sizeAndPlacement() {
        for (boolean first : new boolean[] {true, false}) {
            WaitingView w = new WaitingView(ctx());
            WaitingView.State st = state(first, CONTENT);
            // 长电视名：显示码时名字不能伸到码底下
            st.tvName = "示例电视里那台很大很大的创维酷开智能电视 Skyworth 8H84 E6200 Pro Max";
            w.bind(st);
            render(w.content);
            DiscoveryQrView qv = find(w.content, DiscoveryQrView.class);
            int n = qv.modulesPerSide();
            int m = DiscoveryQrView.moduleSize(n);
            assertTrue("码边长 ≥ 260：" + n * m, n * m >= 260);
            assertTrue("空白边 ≥ 4 个模块", qv.getWidth() >= (n + 8) * m);
            Rect qr = abs(qv);
            assertEquals(1920 - TvTokens.Space.SAFE_X, qr.right);
            // 在分隔线（底栏顶）之上，不压按键图例
            assertTrue(qr.bottom <= 1080 - TvTokens.Space.FOOT_BOTTOM - TvTokens.Space.FOOT_H);
            // 在日期之下
            View date = w.content.getChildAt(1);
            assertTrue(qr.top > abs(date).bottom);
            // 和标题块（电视名、步骤、上次）都不相交
            View title = w.content.getChildAt(2);
            assertNoOverlap(title, qr);
            // 说明文字也不压标题块
            View cap = ((android.view.ViewGroup) qv.getParent()).getChildAt(0);
            assertNoOverlap(title, abs(cap));
        }
    }

    /** 标题块里每个可见的叶子 View 都不和 r 相交（标题块本身是整行宽的，只能逐个比）。 */
    private static void assertNoOverlap(View v, Rect r) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) assertNoOverlap(g.getChildAt(i), r);
            return;
        }
        Rect a = abs(v);
        if (v instanceof android.widget.TextView) {
            android.widget.TextView t = (android.widget.TextView) v;
            // TextView 的宽可能比字宽；按实际画出的字宽算
            float textW = t.getLayout() == null ? a.width() : t.getLayout().getLineWidth(0);
            a.right = Math.min(a.right, a.left + t.getPaddingLeft() + (int) Math.ceil(textW) + t.getPaddingRight());
        }
        assertFalse(v + " " + a + " 压到 " + r, Rect.intersects(a, r));
    }

    @Test
    public void hiddenUnlessWaiting() {
        WaitingView w = new WaitingView(ctx());
        DiscoveryQrView qv = find(w.content, DiscoveryQrView.class);
        View box = (View) qv.getParent();
        w.bind(state(false, CONTENT));
        assertEquals(View.VISIBLE, box.getVisibility());
        for (WaitingView.Page p : new WaitingView.Page[] {WaitingView.Page.BOOTING, WaitingView.Page.NO_NETWORK,
                WaitingView.Page.LISTEN_FAILED}) {
            WaitingView.State st = state(false, CONTENT);
            st.page = p;
            w.bind(st);
            assertEquals(p.toString(), View.GONE, box.getVisibility());
        }
        w.bind(state(false, null));
        assertEquals(View.GONE, box.getVisibility());
    }

    @Test
    public void noticeReplacesHint() throws Exception {
        WaitingView w = new WaitingView(ctx());
        WaitingView.State st = state(false, CONTENT);
        st.qrScannedBy = "iQOO 12";
        w.bind(st);
        Bitmap bmp = render(w.content);
        assertEquals(CONTENT, decode(bmp));
        save(bmp, "waiting-daily-qr-notice-21");
        StringBuilder texts = new StringBuilder();
        collectVisibleText(w.content, texts);
        assertTrue(texts.toString(), texts.indexOf("「iQOO 12」扫码添加了这台电视") >= 0);
        assertEquals(0, findText(w.content, "扫码添加了这台电视").getLayout().getEllipsisCount(0));
        assertTrue(texts.indexOf(TvText.TV_QR_HINT) < 0);
        // 很长的手机名只截名字（TvViews.fitName，和「上次」一行同一套）；Robolectric 的 TextUtils.ellipsize 不截，这里没法验
        st.qrScannedBy = "";
        w.bind(st);
        texts.setLength(0);
        collectVisibleText(w.content, texts);
        assertTrue(texts.indexOf(TvText.TV_QR_SCANNED_NONAME) >= 0);
        st.qrScannedBy = null;
        w.bind(st);
        texts.setLength(0);
        collectVisibleText(w.content, texts);
        assertTrue(texts.indexOf(TvText.TV_QR_HINT) >= 0);
        assertTrue(texts.indexOf(TvText.TV_QR_HINT_SUB) >= 0);
    }

    // ---------------- 工具 ----------------

    private static void collectVisibleText(View v, StringBuilder out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectVisibleText(g.getChildAt(i), out);
        } else if (v instanceof android.widget.TextView) {
            out.append(((android.widget.TextView) v).getText()).append('\n');
        }
    }

    private static android.widget.TextView findText(View v, String part) {
        if (v instanceof android.widget.TextView && ((android.widget.TextView) v).getText().toString().contains(part)) {
            return (android.widget.TextView) v;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                android.widget.TextView t = findText(g.getChildAt(i), part);
                if (t != null) return t;
            }
        }
        return null;
    }

    private static <T extends View> T find(View v, Class<T> type) {
        if (type.isInstance(v)) return type.cast(v);
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                T t = find(g.getChildAt(i), type);
                if (t != null) return t;
            }
        }
        return null;
    }

    private static Rect abs(View v) {
        int x = 0, y = 0;
        View cur = v;
        while (cur != null) {
            x += cur.getLeft();
            y += cur.getTop();
            cur = cur.getParent() instanceof View ? (View) cur.getParent() : null;
        }
        return new Rect(x, y, x + v.getWidth(), y + v.getHeight());
    }

    private static Bitmap render(View v) {
        v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, 1920, 1080);
        Bitmap bmp = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(bmp));
        return bmp;
    }

    private static String decode(Bitmap bmp) throws Exception {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        Map<DecodeHintType, Object> hints = new EnumMap<DecodeHintType, Object>(DecodeHintType.class);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(w, h, px))), hints)
                .getText();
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
