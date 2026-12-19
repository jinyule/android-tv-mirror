package com.local.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.res.Resources;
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
}
