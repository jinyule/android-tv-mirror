package com.jinyule.mirror.receiver;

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
import com.jinyule.mirror.proto.DiscoveryQr;
import com.jinyule.mirror.proto.TvLabel;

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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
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
        st.tvCode = "7F3A";
        st.ips = Arrays.asList("10.0.0.98", "192.168.1.12");
        st.net = new TvNetwork(true, true, true, "示例路由器");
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
        assertEquals(16, DiscoveryQrView.moduleSize(29));   // 版本 3
        assertEquals(16, DiscoveryQrView.moduleSize(33));   // 版本 4：紧凑码，整块 41 × 16 = 656
        assertEquals(14, DiscoveryQrView.moduleSize(37));   // 版本 5：两个长地址 + 非默认端口
        assertEquals(13, DiscoveryQrView.moduleSize(41));
        assertEquals(12, DiscoveryQrView.moduleSize(45));   // 版本 7：旧格式的码，也不比第 43 轮以前的紧凑码小
        assertEquals(10, DiscoveryQrView.moduleSize(57));   // 版本 10
        assertEquals(7, DiscoveryQrView.moduleSize(85));    // 版本 17：放得下的最大整数
        assertEquals(7, DiscoveryQrView.moduleSize(97));    // 再大也不缩到 7 以下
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
        // 两个最长的地址 + 非默认端口：版本 5，模块 14，整块仍在上限内
        String big = DiscoveryQr.build(Arrays.asList("192.168.100.200", "192.168.101.201"), 65535, "ABCD2345");
        int n = DiscoveryQrView.matrix(big).length;
        assertEquals(big, 37, n);
        assertEquals(big, decodeMatrix(DiscoveryQrView.matrix(big)));
        assertEquals(14, DiscoveryQrView.moduleSize(n));
        // 对照：旧格式（12-20 之前）同一台电视的码是版本 7
        String legacy = DiscoveryQr.buildLegacy(Arrays.asList("10.0.0.98"), 27183, ID, "Example TV Model",
                "ABCD2345");
        assertEquals(45, DiscoveryQrView.matrix(legacy).length);
        // 不是紧凑格式的内容（# 后面有小写）照常整串编码
        assertEquals(legacy, decodeMatrix(DiscoveryQrView.matrix(legacy)));
    }

    private static final String LONG_NAME = "示例电视 Example TV Pro Max 名字特别长的大屏幕智能电视 65 寸";
    /** 32 字节的 Wi‑Fi 名字（最长）。 */
    private static final String LONG_SSID = "WWWWWWWWWWWWWWWWWWWWWWWWWWWWWWWW";

    /** 码在正中、够大；每种内容（长名字、长 Wi‑Fi 名、两个长地址、第一次 / 日常 / 刚扫码）都不互相压、都在安全区里。 */
    @Test
    public void sizeAndPlacement() throws Exception {
        assertSizeAndPlacement("21");
    }

    @Test
    public void sizeAndPlacement19Path() throws Exception {
        render(new WaitingView(ctx()).content);
        int old = Build.VERSION.SDK_INT;
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 19);
        try {
            assertSizeAndPlacement("19");
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", old);
        }
    }

    private void assertSizeAndPlacement(String sdk) throws Exception {
        for (boolean first : new boolean[] {true, false}) {
            for (boolean longText : new boolean[] {false, true}) {
                for (String scanned : new String[] {null, LONG_NAME}) {
                    String what = sdk + " 第一次=" + first + " 长=" + longText + " 扫码=" + (scanned != null);
                    WaitingView w = new WaitingView(ctx());
                    WaitingView.State st = state(first, CONTENT);
                    st.qrScannedBy = scanned;
                    if (longText) {
                        st.tvName = LONG_NAME;
                        st.date = "12 月 30 日 星期三";
                        st.ips = Arrays.asList("192.168.100.200", "192.168.101.201", "10.0.0.1");
                        st.net = new TvNetwork(true, true, true, LONG_SSID);
                        if (!first) {
                            st.lastName = LONG_NAME;
                            st.lastTemplate = TvText.waitLast("{phone}", TvText.TV_REASON_SWITCH_FAILED, "2025 年 12 月 16 日");
                        }
                    }
                    w.bind(st);
                    Bitmap bmp = render(w.content);
                    if (longText && scanned == null) save(bmp, "waiting-long-" + (first ? "first-" : "daily-") + sdk);
                    DiscoveryQrView qv = find(w.content, DiscoveryQrView.class);
                    int n = qv.modulesPerSide();
                    int m = DiscoveryQrView.moduleSize(n);
                    // 紧凑码：版本 4、每格 16 像素（原来 12，4 米实测可扫），码本身 528 像素
                    assertTrue(qv.content(), qv.content().startsWith("https://jinyule.github.io/android-tv-mirror/tv/#2:H"));
                    assertEquals(33, n);
                    assertEquals(TvTokens.Space.QR_MODULE_PX, m);
                    assertEquals(528, n * m);
                    assertTrue("空白边 ≥ 4 个模块", qv.getWidth() >= (n + 8) * m);
                    Rect qr = abs(qv);
                    assertEquals(what + " 左右正中", 1920, qr.left + qr.right);
                    assertEquals(what, TvTokens.Space.WAIT_QR_TOP, qr.top);
                    assertLayout(what, w.content);
                    assertFootLeftOfPanel(what, w.content);
                    int gap = abs(findText(w.content, "星期")).left - abs(findText(w.content, "-7F3A")).right;
                    assertTrue(what + " 名字不挤时钟、日期：只隔 " + gap, gap >= 40);
                }
            }
        }
    }

    /** 没有二维码的几种样子：说明框里的字、底行都不出安全区、不互相压、不省略（长技术信息除外）。 */
    @Test
    public void messagesFit() throws Exception {
        for (String page : new String[] {"booting", "nonet", "noip", "fail", "retrying", "soon"}) {
            WaitingView w = new WaitingView(ctx());
            WaitingView.State st = state(false, null);
            st.tvName = LONG_NAME;
            List<String> want = new ArrayList<String>();
            want.add("-7F3A");
            switch (page) {
                case "booting":
                    st.page = WaitingView.Page.BOOTING;
                    want.add(TvText.TV_BOOTING_EB);
                    break;
                case "nonet":
                    st.page = WaitingView.Page.NO_NETWORK;
                    st.ips = new ArrayList<String>();
                    st.net = TvNetwork.NONE;
                    st.clock = null;
                    st.date = null;
                    want.addAll(Arrays.asList(TvText.TV_NONET_EB, TvText.TV_NONET_LEAD, TvText.TV_NET_NONE, "上次："));
                    break;
                case "noip":
                    st.page = WaitingView.Page.NO_NETWORK;
                    st.ips = new ArrayList<String>();
                    st.net = TvNetwork.obtaining(false, true, "示例路由器");
                    st.clock = null;
                    st.date = null;
                    want.addAll(Arrays.asList(TvText.TV_NOIP_EB, TvText.TV_NOIP_LEAD, TvText.TV_NOIP_SUB, "Wi‑Fi「示例路由器」"));
                    break;
                case "soon":
                    want.add(TvText.TV_QR_SOON);
                    break;
                default:
                    st.page = WaitingView.Page.LISTEN_FAILED;
                    st.retrying = page.equals("retrying");
                    st.tech = "监听失败：bind failed: EADDRINUSE (Address already in use)";
                    want.addAll(Arrays.asList(TvText.TV_LISTENFAIL_EB, TvText.TV_LISTENFAIL_LEAD, "EADDRINUSE",
                            st.retrying ? TvText.TV_RETRYING : TvText.TV_RETRY));
                    break;
            }
            w.bind(st);
            save(render(w.content), "waiting-msg-" + page);
            assertLayout(page, w.content);
            StringBuilder texts = new StringBuilder();
            collectVisibleText(w.content, texts);
            for (String t : want) assertTrue(page + " 要有「" + t + "」：" + texts, texts.indexOf(t) >= 0);
            if (page.equals("nonet") || page.equals("noip")) {
                assertTrue(page + " 时间不可信，时间和日期都不显示", texts.indexOf("星期") < 0 && texts.indexOf("18:42") < 0);
            }
            // 没有码的页面，输入地址也连不上：不写那一段，地址也不露
            assertTrue(page + " 不写手动输入：" + texts, texts.indexOf(TvText.TV_IP_LABEL) < 0 && texts.indexOf("10.0.0.98") < 0);
            // 监听失败时确认 = 重试，遥控器说明要按菜单键（检视 TV-M4）；键帽拆开画，按显示出来的字比
            boolean failed = st.page == WaitingView.Page.LISTEN_FAILED;
            android.view.ViewGroup keys = (android.view.ViewGroup) findText(w.content, "看遥控器怎么用").getParent();
            StringBuilder head = new StringBuilder();
            collectVisibleText(keys, head);
            assertEquals(page + "：" + head, failed, head.indexOf("菜单") >= 0);
            assertEquals(page + "：" + head, !failed, head.indexOf("确认") >= 0);
        }
    }

    /** 名字太长时只截电视名，短号一直在（用来和手机上对照）。 */
    @Test
    public void longNameKeepsCode() throws Exception {
        String[][] cases = {{"示例电视", "示例电视-7F3A"}, {"", "7F3A"}, {LONG_NAME, null}};
        for (String[] c : cases) {
            WaitingView w = new WaitingView(ctx());
            WaitingView.State st = state(false, CONTENT);
            st.tvName = c[0];
            w.bind(st);
            w.bindDim("18:42", st.tvName, st.tvCode);
            w.showDim(false, false);
            render(w.content);
            // 暗场那一个单独看：同样带短号，长名字只截前面，不缩字号
            android.widget.TextView dim = ReflectionHelpers.getField(w, "dimName");
            assertTrue(dim.getText().toString(), dim.getText().toString().endsWith("7F3A"));
            if (c[1] != null) assertEquals(c[1], dim.getText().toString());
            assertEquals(TvTokens.Size.DIM_NAME, (int) dim.getTextSize());
            assertTrue(dim.getPaint().measureText(dim.getText().toString()) <= TvTokens.Dim.NAME_MAX_W);
            android.widget.TextView t = findText(w.content, "7F3A");
            assertTrue(t.getText().toString(), t.getText().toString().endsWith("7F3A"));
            if (c[1] != null) assertEquals(c[1], t.getText().toString());
            else assertTrue(t.getText().toString(), t.getText().toString().endsWith("…-7F3A"));
            assertEquals(0, t.getLayout().getEllipsisCount(0));
            assertEquals(c[0].isEmpty() || c[1] != null ? TvTokens.Size.TV_NAME : TvTokens.Size.TV_NAME_SMALL,
                    (int) t.getTextSize());
        }
    }

    /** 名字放得下时，电视上写的和两端公用的 {@link TvLabel#full} 一字不差（手机上就是用它写的）。 */
    @Test
    public void nameMatchesSharedLabel() {
        WaitingView w = new WaitingView(ctx());
        WaitingView.State st = state(false, CONTENT);
        st.tvName = "示例电视";
        st.tvCode = TvLabel.code(ID);
        w.bind(st);
        w.bindDim("18:42", st.tvName, st.tvCode);
        for (String f : new String[] {"tvName", "dimName"}) {
            android.widget.TextView t = ReflectionHelpers.getField(w, f);
            assertEquals(f, TvLabel.full("示例电视", ID), t.getText().toString());
        }
    }

    /** 左下角两行的各种组合（读不到 Wi‑Fi 名、最长的名字、一到三个最长的地址）都不相压，也伸不到说明面板下面。 */
    @Test
    public void footCombinations() throws Exception {
        TvNetwork[] nets = {new TvNetwork(true, false, true, ""), new TvNetwork(true, true, true, ""),
                new TvNetwork(true, false, true, LONG_SSID), new TvNetwork(true, true, true, LONG_SSID),
                new TvNetwork(true, true, false, ""), new TvNetwork(true, false, false, "")};
        List<String> ips = Arrays.asList("192.168.100.200", "192.168.101.201", "192.168.102.202");
        for (TvNetwork net : nets) {
            for (int n = 1; n <= 3; n++) {
                for (WaitingView.Page page : new WaitingView.Page[] {WaitingView.Page.WAITING, WaitingView.Page.LISTEN_FAILED}) {
                    for (boolean first : new boolean[] {true, false}) {
                        String what = net + " " + n + " 个地址 " + page + " 第一次=" + first;
                        WaitingView w = new WaitingView(ctx());
                        WaitingView.State st = state(first, CONTENT);
                        st.page = page;
                        st.net = net;
                        st.ips = ips.subList(0, n);
                        w.bind(st);
                        measure(w.content);
                        assertLayout(what, w.content);
                        assertFootLeftOfPanel(what, w.content);
                    }
                }
            }
        }
    }

    private static void assertFootLeftOfPanel(String what, android.view.ViewGroup page) {
        View foot = (View) findText(page, TvText.TV_NET_LABEL).getParent().getParent();
        int right = abs(foot).right;
        assertTrue(what + "：左下角伸到 " + right, right <= 1920 - TvTokens.Space.MENU_W);
    }

    /** 说明面板开着时，被它切掉一截的二维码和下面两行都不显示，关了原样回来；左下角的字留着。 */
    @Test
    public void helpHidesCenter() throws Exception {
        for (boolean first : new boolean[] {true, false}) {
            for (String scanned : new String[] {null, "iQOO 12"}) {
                WaitingView w = new WaitingView(ctx());
                WaitingView.State st = state(first, CONTENT);
                st.qrScannedBy = scanned;
                w.bind(st);
                Bitmap before = render(w.content);
                w.showHelp(true);
                // 面板开着时 2 秒一次的刷新不能把它们放出来
                w.bind(st);
                View panel = ReflectionHelpers.getField(w, "help");
                panel.animate().cancel();
                panel.setAlpha(1f);
                panel.setTranslationX(0f);
                save(render(w.content), "waiting-help-" + (first ? "first" : "daily"));
                for (String f : new String[] {"qrBox", "lead", "steps", "qrNotice", "last", "screensaver"}) {
                    View v = ReflectionHelpers.getField(w, f);
                    assertEquals(f, View.GONE, v.getVisibility());
                }
                assertEquals(View.VISIBLE, findText(w.content, TvText.TV_IP_LABEL).getVisibility());
                w.showHelp(false);
                panel.animate().cancel();
                panel.setVisibility(View.GONE);
                assertTrue("关了原样回来", render(w.content).sameAs(before));
                // 面板开着时变暗：面板收起，叫醒后二维码在
                w.showHelp(true);
                w.showDim(true, false);
                w.showDim(false, false);
                assertTrue("变暗收起面板后也原样回来", render(w.content).sameAs(before));
            }
        }
        // 没能启动：「重试」照旧在，也不丢焦点
        WaitingView w = new WaitingView(ctx());
        WaitingView.State st = state(false, null);
        st.page = WaitingView.Page.LISTEN_FAILED;
        w.bind(st);
        w.showHelp(true);
        View retry = ReflectionHelpers.getField(w, "retry");
        assertEquals(View.VISIBLE, retry.getVisibility());
        assertEquals(View.VISIBLE, ((View) retry.getParent()).getVisibility());
    }

    /** 还没绑定过数据就画（投屏中从桌面再点开，马上跳到播放页）：是「正在准备…」那一页，不叠字、没有空按钮、没有乱说没联网。 */
    @Test
    public void unboundPageIsBooting() throws Exception {
        WaitingView w = new WaitingView(ctx());
        save(render(w.content), "waiting-unbound");
        assertLayout("没绑定", w.content);
        StringBuilder texts = new StringBuilder();
        collectVisibleText(w.content, texts);
        assertTrue(texts.toString(), texts.indexOf(TvText.TV_BOOTING_EB) >= 0);
        for (String t : new String[] {TvText.TV_NOIP_SUB, TvText.TV_NET_NONE, TvText.TV_WAIT_LEAD, TvText.TV_WAIT_STEP1,
                "出现屏保", "立即重试"}) {
            assertTrue(t + "：" + texts, texts.indexOf(t) < 0);
        }
        View retry = ReflectionHelpers.getField(w, "retry");
        assertEquals(View.GONE, retry.getVisibility());
        assertFalse("没有东西能拿焦点", w.content.requestFocus());
    }

    /** 整页可见的字和码：都在安全区里，两两不相交，每段字都不被 TextView 再省略（长技术信息除外）。 */
    private static void assertLayout(String what, android.view.ViewGroup page) {
        List<View> leaves = new ArrayList<View>();
        for (int i = 0; i < page.getChildCount(); i++) collectLeaves(page.getChildAt(i), leaves);
        List<Rect> rects = new ArrayList<Rect>();
        for (View v : leaves) {
            Rect r = abs(v);
            assertTrue(what + "：" + v + " " + r + " 出安全区", r.left >= TvTokens.Space.SAFE_X
                    && r.right <= 1920 - TvTokens.Space.SAFE_X && r.top >= TvTokens.Space.SAFE_Y
                    && r.bottom <= 1080 - TvTokens.Space.SAFE_Y);
            if (v instanceof android.widget.TextView) {
                android.widget.TextView t = (android.widget.TextView) v;
                if (t.getLayout() != null && t.getTextSize() != TvTokens.Size.TECH) {
                    assertEquals(what + "：「" + t.getText() + "」不省略", 0, t.getLayout().getEllipsisCount(0));
                    float need = t.getLayout().getLineWidth(0) + t.getCompoundPaddingLeft() + t.getCompoundPaddingRight();
                    assertTrue(what + "：「" + t.getText() + "」要 " + need + "，只给了 " + t.getWidth(),
                            need <= t.getWidth() + 0.5f);
                }
            }
            for (int i = 0; i < rects.size(); i++) {
                assertFalse(what + "：" + v + " " + r + " 压到 " + leaves.get(i) + " " + rects.get(i),
                        Rect.intersects(r, rects.get(i)));
            }
            rects.add(r);
        }
    }

    private static void collectLeaves(View v, List<View> out) {
        if (v.getVisibility() != View.VISIBLE || v.getWidth() == 0 || v.getHeight() == 0) return;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectLeaves(g.getChildAt(i), out);
        } else {
            out.add(v);
        }
    }

    /**
     * 首次引导的屏保提示（第 43 轮起排成一行，在码下面第二行）：4.4 和 5.0 两种排版都排得下——每段字都不被挤、不省略，
     * 不碰到二维码、上面的三步和底行。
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
        for (String qr : new String[] {CONTENT, null}) {
            WaitingView w = new WaitingView(ctx());
            WaitingView.State st = state(true, qr);
            st.tvName = LONG_NAME;
            w.bind(st);
            Bitmap bmp = render(w.content);
            save(bmp, "waiting-first-screensaver-" + (qr == null ? "noqr-" : "qr-") + sdk);
            assertLayout(sdk, w.content);
            android.widget.TextView head = findText(w.content, "出现屏保时先按");
            assertTrue(head.isShown() || head.getVisibility() == View.VISIBLE);
            android.view.ViewGroup line = (android.view.ViewGroup) head.getParent();
            StringBuilder all = new StringBuilder();
            for (int i = 0; i < line.getChildCount(); i++) {
                android.widget.TextView t = (android.widget.TextView) line.getChildAt(i);
                all.append(t.getText());
                assertNotNull(t.getLayout());
                assertEquals(sdk + " " + t.getText() + " 不省略", 0, t.getLayout().getEllipsisCount(0));
            }
            assertEquals(TvText.TV_WAIT_FIRST_SCREENSAVER.replace("[", "").replace("]", "").replace(" ", ""),
                    all.toString().replace(" ", ""));
            Rect r = abs(line);
            assertTrue(sdk + " 在三步下面", r.top >= TvTokens.Space.WAIT_LAST_TOP);
            assertTrue(sdk + " 不压底行", r.bottom <= 1080 - TvTokens.Space.WAIT_FOOT_BOTTOM - TvTokens.Space.WAIT_FOOT_H);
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
        assertTrue(texts.indexOf(TvText.TV_WAIT_LEAD) < 0);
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
        assertTrue(texts.indexOf(TvText.TV_WAIT_LEAD) >= 0);
        // 第一次：三步代替那句话，刚扫码的提示同样代替三步
        w.bind(state(true, CONTENT));
        texts.setLength(0);
        collectVisibleText(w.content, texts);
        assertTrue(texts.indexOf(TvText.TV_WAIT_LEAD) < 0);
        for (String step : new String[] {TvText.TV_WAIT_STEP1, TvText.TV_WAIT_STEP2, TvText.TV_WAIT_STEP3}) {
            assertTrue(step, texts.indexOf(step) >= 0);
        }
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

    /** 没挂到窗口上的居中单行文字（键帽、「重试」）要走一次 onPreDraw 才滚到位，不然画出来是空的。 */
    private static void preDraw(View v) {
        if (v instanceof android.widget.TextView) ((android.widget.TextView) v).onPreDraw();
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) preDraw(g.getChildAt(i));
        }
    }

    private static void measure(View v) {
        v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, 1920, 1080);
    }

    private static Bitmap render(View v) {
        measure(v);
        preDraw(v);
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
