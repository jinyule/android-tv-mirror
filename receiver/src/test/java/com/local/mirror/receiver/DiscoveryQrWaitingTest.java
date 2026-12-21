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
// 按真实字宽省略长名字（Robolectric 自带的省略按字符数截，长名字根本不缩，版面检查和渲染图就和真机不一样）
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi", shadows = MeasuringEllipsizeShadow.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class DiscoveryQrWaitingTest {
    private static final String ID = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";
    private static final String CONTENT = DiscoveryQr.build(Arrays.asList("10.0.0.98", "192.168.1.12"), 27183,
            "ABCD2345");

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private static WaitingView.State state(boolean first, String qr) {
        WaitingView.State st = new WaitingView.State();
        st.page = WaitingView.Page.WAITING;
        st.tvName = "Example TV Model";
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
    public void moduleSizeByVersion() {
        assertEquals(12, DiscoveryQrView.moduleSize(29));   // 版本 3
        assertEquals(12, DiscoveryQrView.moduleSize(33));   // 版本 4：紧凑码，整块 41 × 12 = 492
        assertEquals(11, DiscoveryQrView.moduleSize(37));   // 版本 5：两个长地址 + 非默认端口
        assertEquals(10, DiscoveryQrView.moduleSize(41));
        assertEquals(9, DiscoveryQrView.moduleSize(45));    // 版本 7：旧格式的码要这么大
        assertEquals(7, DiscoveryQrView.moduleSize(57));    // 版本 10：不再缩到 7 以下
        assertEquals(7, DiscoveryQrView.moduleSize(77));
        for (int n = 21; n <= 57; n += 4) {
            assertTrue(n + " 模块整块 " + DiscoveryQrView.tileSize(n),
                    DiscoveryQrView.tileSize(n) <= TvTokens.Space.QR_TILE_MAX);
        }
    }

    /** 紧凑码分两段编码（前缀字节 + 参数字母数字）：常见情况都是版本 4（33 模块），旧格式要版本 7（45 模块）。 */
    @Test
    public void compactCodeIsVersion4() throws Exception {
        String[][] cases = {
            {"10.0.0.98"},
            {"192.168.100.123"},
            {"10.0.0.98", "192.168.1.12"},
            {"10.0.0.5", "172.16.0.5"},
        };
        for (String[] hosts : cases) {
            String c = DiscoveryQr.build(Arrays.asList(hosts), 27183, "ABCD2345");
            assertEquals(c, 33, DiscoveryQrView.matrix(c).length);
            assertEquals(c, decodeMatrix(DiscoveryQrView.matrix(c)));
        }
        // 最长的单地址 + 非默认端口也还是版本 4
        String c = DiscoveryQr.build(Arrays.asList("192.168.100.123"), 65535, "ABCD2345");
        assertEquals(c, 33, DiscoveryQrView.matrix(c).length);
        // 两个最长的地址 + 非默认端口：版本 5，模块 11，整块仍在上限内
        String big = DiscoveryQr.build(Arrays.asList("192.168.100.200", "192.168.101.201"), 65535, "ABCD2345");
        int n = DiscoveryQrView.matrix(big).length;
        assertEquals(big, 37, n);
        assertEquals(big, decodeMatrix(DiscoveryQrView.matrix(big)));
        assertEquals(11, DiscoveryQrView.moduleSize(n));
        // 对照：旧格式（12-20 之前）同一台电视的码是版本 7
        String legacy = DiscoveryQr.buildLegacy(Arrays.asList("10.0.0.98"), 27183, ID, "Example TV Model",
                "ABCD2345");
        assertEquals(45, DiscoveryQrView.matrix(legacy).length);
        // 不是紧凑格式的内容（# 后面有小写）照常整串编码
        assertEquals(legacy, decodeMatrix(DiscoveryQrView.matrix(legacy)));
    }

    @Test
    public void sizeAndPlacement() {
        for (boolean first : new boolean[] {true, false}) {
            WaitingView w = new WaitingView(ctx());
            WaitingView.State st = state(first, CONTENT);
            // 长电视名：显示码时名字不能伸到码底下
            st.tvName = "示例电视 Example TV Pro Max";
            w.bind(st);
            render(w.content);
            DiscoveryQrView qv = find(w.content, DiscoveryQrView.class);
            int n = qv.modulesPerSide();
            int m = DiscoveryQrView.moduleSize(n);
            // 紧凑码：版本 4、每格 12 像素（3 米外 65 寸能扫），码本身 396 像素
            assertTrue(qv.content(), qv.content().startsWith("https://jinyule.github.io/android-tv-mirror/tv/#2:H"));
            assertEquals(33, n);
            assertEquals(TvTokens.Space.QR_MODULE_PX, m);
            assertEquals(396, n * m);
            assertTrue("空白边 ≥ 4 个模块", qv.getWidth() >= (n + 8) * m);
            Rect qr = abs(qv);
            assertEquals(1920 - TvTokens.Space.SAFE_X, qr.right);
            // 在分隔线（底栏顶）之上，不压按键图例
            assertTrue(qr.bottom <= 1080 - TvTokens.Space.FOOT_BOTTOM - TvTokens.Space.FOOT_H);
            // 在日期之下
            View date = w.content.getChildAt(1);
            assertTrue(qr + " / 日期 " + abs(date), qr.top >= abs(date).bottom + 16);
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

    /**
     * 首次引导的屏保提示（第 16 轮加长，在「；」处断成两行）：4.4 和 5.0 两种排版都排得下——每段字都不被挤、不省略，
     * 两行都不碰到发现二维码和它左边的说明（有码时可用宽度最窄），第二行和第一行的字左对齐。
     */
    @Test
    public void screensaverLineFits21() throws Exception {
        assertScreensaverLineFits("21");
    }

    @Test
    public void screensaverLineFits19Path() throws Exception {
        render(new WaitingView(ctx()).content);
        int old = Build.VERSION.SDK_INT;
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 19);
        try {
            assertScreensaverLineFits("19");
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", old);
        }
    }

    private void assertScreensaverLineFits(String sdk) throws Exception {
        String[] lines = TvText.screensaverLines();
        assertEquals(2, lines.length);
        for (String qr : new String[] {CONTENT, null}) {
            WaitingView w = new WaitingView(ctx());
            WaitingView.State st = state(true, qr);
            st.tvName = "示例电视 Example TV Pro Max";
            w.bind(st);
            Bitmap bmp = render(w.content);
            save(bmp, "waiting-first-screensaver-" + (qr == null ? "noqr-" : "qr-") + sdk);
            int limit = 1920 - TvTokens.Space.SAFE_X;
            if (qr != null) {
                DiscoveryQrView qv = find(w.content, DiscoveryQrView.class);
                View cap = ((android.view.ViewGroup) qv.getParent()).getChildAt(0);
                limit = Math.min(abs(qv).left, abs(cap).left) - 16;
            }
            int[] lefts = new int[2];
            int[] tops = new int[2];
            for (int n = 0; n < 2; n++) {
                String head = lines[n].substring(0, 4);
                android.widget.TextView first = findText(w.content, head);
                assertNotNull(head, first);
                android.view.ViewGroup line = (android.view.ViewGroup) first.getParent();
                lefts[n] = abs(first).left;
                tops[n] = abs(first).top;
                StringBuilder all = new StringBuilder();
                int right = 0;
                for (int i = 0; i < line.getChildCount(); i++) {
                    android.widget.TextView t = (android.widget.TextView) line.getChildAt(i);
                    all.append(t.getText());
                    if (t.getLayout() == null) continue;
                    assertEquals(sdk + " " + t.getText() + " 不省略", 0, t.getLayout().getEllipsisCount(0));
                    float need = t.getLayout().getLineWidth(0) + t.getPaddingLeft() + t.getPaddingRight();
                    assertTrue(sdk + " 「" + t.getText() + "」要 " + need + "，只给了 " + t.getWidth(),
                            need <= t.getWidth() + 0.5f);
                    right = Math.max(right, abs(t).left + t.getPaddingLeft() + (int) Math.ceil(need));
                }
                // 键帽在 Robolectric 里不出字（图标），按去掉方括号里内容比
                assertEquals(lines[n].replaceAll("\\[[^\\]]*\\]", "").replace(" ", ""),
                        all.toString().replace("返回", "").replace(" ", ""));
                assertTrue(sdk + " 第 " + (n + 1) + " 行右边 " + right + " 超过 " + limit, right <= limit);
            }
            assertEquals(sdk + " 第二行和第一行的字左对齐", lefts[0], lefts[1]);
            assertTrue(sdk + " 第二行在第一行下面", tops[1] > tops[0]);
        }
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

    /** 按模块矩阵（每格 4 像素、4 格空白）画成位图再解码。 */
    private static String decodeMatrix(boolean[][] m) throws Exception {
        int n = m.length, s = 4, q = 4, w = (n + 2 * q) * s;
        int[] px = new int[w * w];
        Arrays.fill(px, 0xFFFFFFFF);
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                if (!m[y][x]) continue;
                for (int dy = 0; dy < s; dy++) {
                    for (int dx = 0; dx < s; dx++) px[((q + y) * s + dy) * w + (q + x) * s + dx] = 0xFF000000;
                }
            }
        }
        Map<DecodeHintType, Object> hints = new EnumMap<DecodeHintType, Object>(DecodeHintType.class);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(w, w, px))), hints)
                .getText();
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
