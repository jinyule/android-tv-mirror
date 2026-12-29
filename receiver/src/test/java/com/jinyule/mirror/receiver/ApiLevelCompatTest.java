package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/**
 * 同一个 APK 兼容 Android 4.4（API 19）和 5.0+（API 21+）：每条兼容分支在 sdk 21 上必须走原来的代码，
 * 在 sdk 19 上走降级分支且不崩。两个 sdk 各跑一遍（Robolectric 4.12 是最后支持 sdk 19 的版本）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21})
public class ApiLevelCompatTest {

    /** 把异常压平成一条 AssertionError（Robolectric 沙箱里的异常链会让 Gradle 报告失败时卡住）。 */
    @org.junit.Rule
    public final org.junit.rules.TestRule flatten = (base, d) -> new org.junit.runners.model.Statement() {
        @Override
        public void evaluate() throws Throwable {
            try {
                base.evaluate();
            } catch (Throwable t) {
                java.io.StringWriter w = new java.io.StringWriter();
                t.printStackTrace(new java.io.PrintWriter(w));
                throw new AssertionError("sdk " + Build.VERSION.SDK_INT + "：" + w);
            }
        }
    };

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private static boolean lollipop() {
        return Build.VERSION.SDK_INT >= 21;
    }

    /** 4.4 的海思 VO 需要透明 Surface 打洞；5.0+ 保留原来的 Surface 格式。 */
    @Test
    public void videoSurfaceFormatOnlyChangesOnKitkat() {
        assertEquals(!lollipop(), PlayerActivity.usesLegacyVideoSurfaceFormat(Build.VERSION.SDK_INT));
        assertFalse(PlayerActivity.usesLegacyVideoSurfaceFormat(21));
        assertTrue(PlayerActivity.usesLegacyVideoSurfaceFormat(19));
    }

    /** 主题：21+ 和改动前的 Theme.Material.NoActionBar.Fullscreen 每个框架属性都一样；19 上是 Holo 全屏。 */
    @Test
    public void themeMatchesPlatformParentAttrByAttr() throws Exception {
        Resources r = ctx().getResources();
        assertEquals("应用主题是 TvTheme", R.style.TvTheme, ctx().getApplicationInfo().theme);
        int parent = lollipop()
                ? android.R.style.Theme_Material_NoActionBar_Fullscreen
                : android.R.style.Theme_Holo_NoActionBar_Fullscreen;
        Resources.Theme mine = r.newTheme();
        mine.applyStyle(R.style.TvTheme, true);
        Resources.Theme ref = r.newTheme();
        ref.applyStyle(parent, true);
        int compared = 0;
        for (Field f : android.R.attr.class.getFields()) {
            if (!Modifier.isStatic(f.getModifiers()) || f.getType() != int.class) continue;
            int attr = f.getInt(null);
            TypedValue a = new TypedValue();
            TypedValue b = new TypedValue();
            boolean ha = mine.resolveAttribute(attr, a, false);
            boolean hb = ref.resolveAttribute(attr, b, false);
            assertEquals(f.getName() + " 是否有值", hb, ha);
            if (!ha) continue;
            compared++;
            assertEquals(f.getName() + " type", b.type, a.type);
            assertEquals(f.getName() + " data", b.data, a.data);
            assertEquals(f.getName() + " resourceId", b.resourceId, a.resourceId);
            assertEquals(f.getName() + " string", String.valueOf(b.string), String.valueOf(a.string));
        }
        assertTrue("至少比较了几十个属性：" + compared, compared > 50);
        TypedValue full = new TypedValue();
        assertTrue(mine.resolveAttribute(android.R.attr.windowFullscreen, full, true));
        assertTrue("全屏", full.data != 0);
        TypedValue noTitle = new TypedValue();
        assertTrue(mine.resolveAttribute(android.R.attr.windowNoTitle, noTitle, true));
        assertTrue("无标题栏", noTitle.data != 0);
    }

    /** 字距：21+ 照常设置；19 没有这个 API，不设、不崩。 */
    @Test
    public void letterSpacingOnlyOn21() {
        TextView t = TvViews.text(ctx(), 40, TvTokens.Fonts.BOLD, 0xFFFFFFFF, 0.02f);
        if (lollipop()) {
            assertEquals(0.02f, t.getLetterSpacing(), 0f);
            TextView none = TvViews.text(ctx(), 40, TvTokens.Fonts.BOLD, 0xFFFFFFFF, 0f);
            assertEquals("0 时不调用（和改动前一样）", 0f, none.getLetterSpacing(), 0f);
        } else {
            assertNotNull(t);
        }
    }

    /** 等宽数字：21+ 照常设 tnum；19 跳过。 */
    @Test
    public void tabularOnlyOn21() {
        TextView t = TvViews.text(ctx(), 40, TvTokens.Fonts.NUM, 0xFFFFFFFF);
        TvViews.tabular(t);
        if (lollipop()) assertEquals("tnum", t.getFontFeatureSettings());
    }

    /** 图标：21+ 是矢量图 + setTint（不设颜色滤镜，和改动前一样）；19 是构建时生成的 PNG + SRC_IN 滤镜。 */
    @Test
    public void iconTint() {
        int amber = TvTokens.Colors.AMBER;
        Drawable d = TvViews.icon(ctx(), R.drawable.ic_tv_info, 34, amber);
        assertEquals(34, d.getBounds().width());
        if (lollipop()) {
            assertEquals("android.graphics.drawable.VectorDrawable", d.getClass().getName());
            assertNull("21+ 走 setTint，不碰 colorFilter", d.getColorFilter());
        } else {
            assertTrue("4.4 上是生成的 PNG：" + d.getClass().getName(), d instanceof BitmapDrawable);
            Object cf = ((BitmapDrawable) d).getPaint().getColorFilter();
            assertTrue("SRC_IN 颜色滤镜", cf instanceof PorterDuffColorFilter);
        }
        Drawable mark = TvViews.icon(ctx(), R.drawable.ic_mark, 48, 0);
        if (!lollipop()) {
            assertNull("tint 为 0 时保留原色", ((BitmapDrawable) mark).getPaint().getColorFilter());
        }
    }

    /**
     * 品牌图标 ic_mark（电视是 hdpi / 240dpi）：21+ 仍是矢量图（drawable-anydpi-v21）；
     * 4.4 上用专门放的 48px PNG（drawable-hdpi），按 48px 显示时不再放大。
     */
    @Test
    @Config(qualifiers = "hdpi")
    public void brandMarkOnHdpi() {
        @SuppressWarnings("deprecation")
        Drawable d = ctx().getResources().getDrawable(R.drawable.ic_mark);
        if (lollipop()) {
            assertEquals("android.graphics.drawable.VectorDrawable", d.getClass().getName());
        } else {
            assertTrue("4.4 上是 PNG：" + d.getClass().getName(), d instanceof BitmapDrawable);
            assertEquals(48, ((BitmapDrawable) d).getBitmap().getWidth());
            assertEquals(48, d.getIntrinsicWidth());
        }
    }

    /** 换手机长条：21+ 照常 setClipToOutline(true)；19 改成自己按圆角裁剪子 View。 */
    @Test
    public void promptBarClip() {
        PlayerOverlays o = new PlayerOverlays(ctx());
        View bar = findByClassName(o.content, "PromptBar");
        assertNotNull("找到换手机长条", bar);
        if (lollipop()) {
            assertTrue(bar.getClipToOutline());
        }
        // 两个版本都能量出尺寸、画出来不崩（19 上走 clipPath）
        bar.setVisibility(View.VISIBLE);
        bar.measure(View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY));
        bar.layout(0, 0, 1280, 200);
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(1280, 200,
                android.graphics.Bitmap.Config.ARGB_8888);
        bar.draw(new android.graphics.Canvas(bmp));
        assertFalse(bmp.isRecycled());
    }

    /** 等待页整页能在两个版本上建出来、量出来、画出来。 */
    @Test
    public void waitingViewBuildsAndDraws() {
        WaitingView w = new WaitingView(ctx());
        WaitingView.State st = new WaitingView.State();
        st.page = WaitingView.Page.WAITING;
        st.tvName = "Skyworth 8H73 E6000";
        st.firstTime = true;
        st.ips = java.util.Collections.singletonList("10.0.0.97");
        st.clock = "16:31";
        st.date = "12 月 19 日 星期六";
        w.bind(st);
        w.content.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        w.content.layout(0, 0, 1920, 1080);
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(1920, 1080,
                android.graphics.Bitmap.Config.ARGB_8888);
        w.content.draw(new android.graphics.Canvas(bmp));
        assertFalse(bmp.isRecycled());
    }

    private static View findByClassName(View v, String simpleName) {
        if (v.getClass().getSimpleName().equals(simpleName)) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findByClassName(g.getChildAt(i), simpleName);
                if (r != null) return r;
            }
        }
        return null;
    }

    // ---------------- 二维码配对页（DESIGN-qr-pairing §4.4：两台电视同一个 APK） ----------------

    /** TvTheme.Translucent：两个版本都半透明、透明底、全屏无标题；父主题跟着 TvTheme（19 Holo / 21 Material）。 */
    @Test
    public void translucentThemeOnBothLevels() {
        Resources.Theme t = ctx().getResources().newTheme();
        t.applyStyle(R.style.TvTheme_Translucent, true);
        TypedValue v = new TypedValue();
        assertTrue(t.resolveAttribute(android.R.attr.windowIsTranslucent, v, true));
        assertTrue("半透明", v.data != 0);
        assertTrue(t.resolveAttribute(android.R.attr.windowFullscreen, v, true));
        assertTrue("全屏", v.data != 0);
        assertTrue(t.resolveAttribute(android.R.attr.windowNoTitle, v, true));
        assertTrue("无标题栏", v.data != 0);
        assertTrue(t.resolveAttribute(android.R.attr.windowBackground, v, true));
        Resources.Theme parent = ctx().getResources().newTheme();
        parent.applyStyle(R.style.TvTheme, true);
        TypedValue a = new TypedValue();
        TypedValue b = new TypedValue();
        // 除了三项窗口属性，其余和 TvTheme 一样（抽一个：文字颜色）
        assertTrue(t.resolveAttribute(android.R.attr.textColorPrimary, a, false));
        assertTrue(parent.resolveAttribute(android.R.attr.textColorPrimary, b, false));
        assertEquals(b.data, a.data);
        assertEquals(b.resourceId, a.resourceId);
    }

    private QrPairHubTest.FakePeer showQr(QrPairHubTest.FakeEnv env, QrPairHub hub, String name) {
        return showQr(env, hub, name, "sid0000a");
    }

    /** sid 每次 show 新生成；同一个 sid 再来是断线重连（第 29 轮，不换页面），要换码就换 sid。 */
    private QrPairHubTest.FakePeer showQr(QrPairHubTest.FakeEnv env, QrPairHub hub, String name, String sid) {
        QrPairHubTest.FakePeer p = new QrPairHubTest.FakePeer();
        hub.onShow(p, new com.jinyule.mirror.proto.PairQr.Show(sid, "phone-a", name, QrPairHubTest.QR,
                com.jinyule.mirror.proto.Protocol.PAIR_QR_TTL_MS), QrMatrix.encode(QrPairHubTest.QR, 10));
        return p;
    }

    /** T52 / T53 / T54：页面拉起、onResume 后才回 shown、两个版本都能量出尺寸并画出来；返回键关掉二维码。 */
    @Test
    public void qrPairActivityRendersAndHandlesBack() {
        QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
        QrPairHub hub = new QrPairHub(env);
        QrPairHub.install(hub);
        try {
            QrPairHubTest.FakePeer p = showQr(env, hub, "iQOO 12");
            assertTrue("页面出来之前不回 shown", p.got.isEmpty());
            org.robolectric.android.controller.ActivityController<QrPairActivity> c =
                    org.robolectric.Robolectric.buildActivity(QrPairActivity.class).setup();
            QrPairActivity a = c.get();
            assertTrue("onResume 后回 shown", p.last().isShown());
            View root = a.getWindow().getDecorView();
            drawAt(root, 1920, 1080);
            QrPairView qv = findView(a);
            assertNotNull(qv.visibleQr());
            assertFalse(qv.isCastLayout());
            // 第 30 轮：版本 3（29 模块）23 px 模块、851 px 卡，码占页面主体；左栏 781，步骤 ① 在逗号后折两行
            assertEquals("版本 3：23 px 模块、851 px 卡", 851, qv.visibleQr().getMeasuredWidth());
            int[] at = new int[2];
            qv.visibleQr().getLocationInWindow(at);
            assertEquals("右 96", 1920 - 96 - 851, at[0]);
            assertTrue("上下都在页面里：" + at[1], at[1] >= 96 && at[1] + 851 <= 1080 - 96);
            assertEquals(781, qv.idleLeftWidth());
            assertTrue("左栏和码之间留 96", 96 + qv.idleLeftWidth() + 96 <= at[0]);
            assertEquals(2, qv.idleStep1().getMaxLines());
            assertEquals("① 在手机「设置」的「无线调试」里，\n点「使用二维码配对设备」", qv.idleStep1().getText().toString());
            assertTrue(qv.fromText(), qv.fromText().startsWith("来自「iQOO 12」 · 还剩 "));
            // 左栏每一行放不放得下要真实字体才量得出来（这里每个字只算 1 px），在 QrPairTextFitRenderTest（第 34 轮）
            // 检视 m1：不在投屏版时整个舞台也是不透明底
            assertEquals(TvTokens.Colors.QR_SCRIM, stageColor(a));
            // 第 33 轮：别的手机在投屏 → 右侧卡片（T53），版本 3 放大到 17 px 模块、629 px，卡片上下都在页面里
            env.casting = true;
            showQr(env, hub, "iQOO 12", "sid0000b");
            drawAt(root, 1920, 1080);
            assertTrue(qv.isCastLayout());
            assertEquals(629, qv.visibleQr().getMeasuredWidth());
            int[] card = new int[2];
            qv.castCard().getLocationInWindow(card);
            int cardH = qv.castCard().getMeasuredHeight();
            assertTrue("卡片上下都在页面里：" + card[1] + " + " + cardH, card[1] >= 96 && card[1] + cardH <= 1080 - 96);
            assertEquals("右 96", 1920 - 96 - qv.castCard().getMeasuredWidth(), card[0]);
            assertEquals("投屏版不压暗画面", android.graphics.Color.TRANSPARENT, stageColor(a));
            // 第 33 轮：要配对的就是正在投屏的这台手机 → T52 整页大码（底不透明，投屏在下面照常跑）
            env.castingPhone = "phone-a";
            showQr(env, hub, "iQOO 12", "sid0000c");
            drawAt(root, 1920, 1080);
            assertFalse("同一台手机：整页版", qv.isCastLayout());
            assertEquals(851, qv.visibleQr().getMeasuredWidth());
            assertEquals(TvTokens.Colors.QR_SCRIM, stageColor(a));
            // 其余键吞掉
            assertTrue(a.dispatchKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,
                    android.view.KeyEvent.KEYCODE_DPAD_CENTER)));
            assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
            // 返回键 = 关掉二维码
            a.dispatchKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK));
            assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
            assertTrue("关页", a.isFinishing());
            c.pause().stop().destroy();
        } finally {
            QrPairHub.install(null);
        }
    }

    /** T54 / T55：码同一帧消失，换成提示；不在投屏和投屏中都能画。 */
    @Test
    public void qrPairAfterStatesRender() {
        QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
        QrPairHub hub = new QrPairHub(env);
        QrPairHub.install(hub);
        try {
            QrPairHubTest.FakePeer p = showQr(env, hub, "");
            org.robolectric.android.controller.ActivityController<QrPairActivity> c =
                    org.robolectric.Robolectric.buildActivity(QrPairActivity.class).setup();
            QrPairActivity a = c.get();
            QrPairView qv = findView(a);
            assertTrue(qv.fromText(), qv.fromText().startsWith("来自一台手机 · 还剩 "));
            hub.onHide(p, new com.jinyule.mirror.proto.PairQr.Hide("sid0000a", "phone-a",
                    com.jinyule.mirror.proto.Protocol.PAIR_QR_WHY_PAIRED));
            View root = a.getWindow().getDecorView();
            drawAt(root, 1920, 1080);
            assertNull("码已撤", qv.visibleQr());
            assertEquals("T54 没有码：左栏用满整页宽", 1920 - 2 * 96, qv.idleLeftWidth());
            assertFalse(a.isFinishing());
            env.advance(TvTokens.Motion.QR_DONE_MS);
            assertTrue("2 秒后关页", a.isFinishing());
            c.pause().stop().destroy();
        } finally {
            QrPairHub.install(null);
        }
    }

    /** 页面每秒刷新：假时钟和主线程各拨 1 秒（ticker 在每秒边界 +5 ms 跑一次）。 */
    private static void tick(QrPairHubTest.FakeEnv env) {
        env.advance(1000);
        org.robolectric.shadows.ShadowLooper.idleMainLooper(1000, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** 第 32 轮：投屏中叠码（T53）时投屏会话结束，连续不在投屏 2 秒后页面换成不在投屏版（T52）；1 秒内又投上不换。 */
    @Test
    public void qrPairActivitySwitchesToIdleAfterCastEnds() {
        QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
        QrPairHub hub = new QrPairHub(env);
        QrPairHub.install(hub);
        try {
            env.casting = true;
            showQr(env, hub, "iQOO 12");
            org.robolectric.android.controller.ActivityController<QrPairActivity> c =
                    org.robolectric.Robolectric.buildActivity(QrPairActivity.class).setup();
            QrPairActivity a = c.get();
            View root = a.getWindow().getDecorView();
            QrPairView qv = findView(a);
            drawAt(root, 1920, 1080);
            assertTrue("投屏中：T53", qv.isCastLayout());
            // 换手机接管的空档：断 1 秒又投上，不换
            env.casting = false;
            tick(env);
            env.casting = true;
            for (int i = 0; i < 3; i++) tick(env);
            drawAt(root, 1920, 1080);
            assertTrue("1 秒内又投上：还是投屏版", qv.isCastLayout());
            // 会话真的结束了：第一次看到不在投屏开始数，满 2 秒换版
            env.casting = false;
            tick(env);
            tick(env);
            drawAt(root, 1920, 1080);
            assertTrue("才 1 秒：不换", qv.isCastLayout());
            tick(env);
            drawAt(root, 1920, 1080);
            assertFalse("连续 2 秒不在投屏：换成 T52", qv.isCastLayout());
            assertEquals("码挪到 T52 的大卡", 851, qv.visibleQr().getMeasuredWidth());
            assertTrue(qv.fromText(), qv.fromText().startsWith("来自「iQOO 12」 · 还剩 "));
            assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
            assertFalse(a.isFinishing());
            c.pause().stop().destroy();
        } finally {
            QrPairHub.install(null);
        }
    }

    private static int stageColor(QrPairActivity a) {
        try {
            Field f = QrPairActivity.class.getDeclaredField("stage");
            f.setAccessible(true);
            android.graphics.drawable.Drawable d = ((View) f.get(a)).getBackground();
            return d instanceof android.graphics.drawable.ColorDrawable
                    ? ((android.graphics.drawable.ColorDrawable) d).getColor() : android.graphics.Color.TRANSPARENT;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static QrPairView findView(QrPairActivity a) {
        try {
            Field f = QrPairActivity.class.getDeclaredField("view");
            f.setAccessible(true);
            return (QrPairView) f.get(a);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void drawAt(View v, int w, int h) {
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, w, h);
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        v.draw(new android.graphics.Canvas(bmp));
    }

    /** 酷开 hdpi 桌面和升一档取图的启动器都要拿到 192px 版，不能只按图片内容去重。 */
    @Test
    @Config(sdk = {19, 21, 34})
    @GraphicsMode(GraphicsMode.Mode.NATIVE) // 34 用原生解码，19、21 由 Robolectric 回退到旧图形实现
    public void launcherAndBannerSelectOriginalDensities() throws IOException {
        checkDensity(160, 48);
        checkDensity(240, 192);
        checkDensity(320, 192);
        checkDensity(480, 144);
        checkDensity(640, 192);
    }

    private static void checkDensity(int dpi, int launcher) throws IOException {
        // 19、21 的 Drawable 缓存键不含请求密度。480 和 640 共用同一张横幅，必须各用自己的显示配置。
        Configuration config = new Configuration();
        config.densityDpi = dpi;
        Resources r = ctx().createConfigurationContext(config).getResources();
        assertEquals(dpi, r.getDisplayMetrics().densityDpi);
        checkImage(r, R.drawable.ic_launcher, dpi, dpi, launcher, launcher);
        int selected = Math.min(dpi, 480);
        checkImage(r, R.drawable.banner, dpi, selected, selected * 2, selected * 9 / 8);
        checkImage(r, R.drawable.ic_notify, dpi, selected, selected * 3 / 20, selected * 3 / 20);
    }

    private static void checkImage(Resources r, int id, int dpi, int selected, int width, int height) throws IOException {
        String name = r.getResourceEntryName(id);
        String label = name + "@" + dpi;
        TypedValue value = new TypedValue();
        ctx().getResources().getValueForDensity(id, dpi, value, true);
        assertEquals(label, selected, value.density);
        assertTrue(label, value.string.toString().endsWith("/" + name + ".png"));

        // 先核对请求选中的原文件，再单独检查解码到目标屏幕后的图。640dpi 的横幅原图为 960×540，显示为 1280×720。
        TypedValue source = new TypedValue();
        Bitmap raw;
        try (InputStream in = r.openRawResource(id, source)) {
            assertEquals(label, selected, source.density);
            assertEquals(label, value.string.toString(), source.string.toString());
            raw = BitmapFactory.decodeStream(in);
        }
        assertNotNull(label, raw);
        assertEquals(label, width, raw.getWidth());
        assertEquals(label, height, raw.getHeight());

        BitmapDrawable drawable = (BitmapDrawable) r.getDrawableForDensity(id, dpi);
        Bitmap bitmap = drawable.getBitmap();
        assertEquals(label, dpi, bitmap.getDensity());
        assertEquals(label, width * dpi / selected, bitmap.getWidth());
        assertEquals(label, height * dpi / selected, bitmap.getHeight());
        assertEquals(label, bitmap.getWidth(), drawable.getIntrinsicWidth());
        assertEquals(label, bitmap.getHeight(), drawable.getIntrinsicHeight());
        // 直接从流解码一份像素参照，不经过 Drawable 缓存。
        Bitmap expected = raw;
        if (selected != dpi) {
            try (InputStream in = r.openRawResource(id, source)) {
                expected = BitmapFactory.decodeResourceStream(r, source, in, null, null);
            }
        }
        assertTrue(label + " 显示像素", bitmap.sameAs(expected));
    }
}
