package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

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
import java.io.OutputStream;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

/** 「记住的手机」真实排版：各种台数、长名字都放得下、不压字。设了 RENDER_OUT 时另存 1920 × 1080 和 1280 × 720 的 PNG。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class PhonesRenderTest {
    private static final String LONG = "客厅里那台特别特别长名字的手机，后面还有一大串字母 ABCDEFG";
    private static final long NOW = System.currentTimeMillis();
    private static final long HOUR = 3600000L;
    private static final Runnable NOTHING = new Runnable() {
        @Override
        public void run() {
        }
    };

    private WaitingView w;
    private TvViews.Stage stage;

    private void open(String... names) {
        TrustStore t = new TrustStore(new TextStorage.Memory(), "tv-test-1");
        for (int i = names.length - 1; i >= 0; i--) t.remember("phone-" + i, names[i], "", NOW - i * i * 5 * HOUR);
        open(t, NOW);
    }

    /** nowWall = 0：电视现在的时间不可信。 */
    private void open(TrustStore t, long nowWall) {
        MirrorHub.useTrustStore(t);
        Context c = RuntimeEnvironment.getApplication();
        w = new WaitingView(c);
        stage = new TvViews.Stage(c);
        stage.addView(w.content, new FrameLayout.LayoutParams(-1, -1));
        android.app.Activity a = Robolectric.buildActivity(android.app.Activity.class).setup().get();
        a.setContentView(stage, new ViewGroup.LayoutParams(1920, 1080));
        WaitingView.State st = new WaitingView.State();
        st.page = WaitingView.Page.WAITING;
        st.tvName = "客厅电视";
        st.ips = Collections.singletonList("10.0.0.98");
        st.wallMs = nowWall;
        w.bind(st);
        w.showHelp(true);
    }

    private static String[] many(int n) {
        String[] s = new String[n];
        for (int i = 0; i < n; i++) s[i] = i % 7 == 3 ? LONG : "手机 " + (i + 1);
        return s;
    }

    private void press(PlayerKeys.Key... keys) {
        for (PlayerKeys.Key k : keys) w.phones.onKey(k, 0, android.os.SystemClock.uptimeMillis(), NOTHING);
    }

    private void armed() {
        ShadowLooper.idleMainLooper(PhonesPage.ARM_MS, TimeUnit.MILLISECONDS);
    }

    private void save(String name) throws Exception {
        ShadowLooper.idleMainLooper(300, TimeUnit.MILLISECONDS);
        for (int width : new int[] {1280, 1920}) {
            int height = width * 9 / 16;
            stage.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            stage.layout(0, 0, width, height);
            String dir = System.getenv("RENDER_OUT");
            if (dir == null || dir.isEmpty()) continue;
            new File(dir).mkdirs();
            Bitmap b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            stage.draw(new Canvas(b));
            try (OutputStream o = new FileOutputStream(new File(dir, name + "-" + height + ".png"))) {
                b.compress(Bitmap.CompressFormat.PNG, 100, o);
            }
        }
        View page = w.phones.view.getVisibility() == View.VISIBLE ? w.phones.view : (View) w.phones.entry.getParent();
        fits(page, page, 0, 0);
    }

    /** 看得见的字都在这一页的左右边距和上下边距以内，一行放得下（手机名除外，它可以省略）。滚动区里的行另有单测。 */
    private static void fits(View v, View page, int x, int y) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof TextView && ((TextView) v).length() > 0) {
            String s = ((TextView) v).getText().toString();
            assertTrue(s + " 右边 " + (x + v.getWidth()), x + v.getWidth() <= page.getWidth() - page.getPaddingRight());
            assertTrue(s + " 底 " + (y + v.getHeight()), y + v.getHeight() <= page.getHeight() - page.getPaddingBottom());
            boolean name = s.startsWith("客厅里") || s.startsWith("已忘掉");
            TextView t = (TextView) v;
            assertTrue(s + " 被截断", name || t.getPaint().measureText(s)
                    <= t.getWidth() - t.getCompoundPaddingLeft() - t.getCompoundPaddingRight() + 1);
        }
        if (!(v instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) v;
        boolean scroll = g instanceof LinearLayout && g.getParent() instanceof FrameLayout && g.getHeight() > ((View) g.getParent()).getHeight();
        if (scroll) return;
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            fits(c, page, x + c.getLeft(), y + c.getTop());
        }
    }

    @Test
    public void few() throws Exception {
        open("小明的手机", "平板", "小明的手机", LONG);
        save("phones-help");
        View entry = w.phones.entry;
        ViewGroup panel = (ViewGroup) entry.getParent();
        assertTrue("至少留点空", panel.getChildAt(panel.indexOfChild(entry) - 1).getHeight() >= 16);
        press(PlayerKeys.Key.DOWN);
        save("phones-4");
        press(PlayerKeys.Key.DOWN, PlayerKeys.Key.DOWN, PlayerKeys.Key.CONFIRM);
        save("phones-ask-dim");
        armed();
        save("phones-ask");
        press(PlayerKeys.Key.CONFIRM);
        save("phones-4-forgot");
        press(PlayerKeys.Key.DOWN, PlayerKeys.Key.CONFIRM, PlayerKeys.Key.CONFIRM);
        save("phones-ask-long-early");
        armed();
        press(PlayerKeys.Key.CONFIRM);
        save("phones-forgot-long");
        press(PlayerKeys.Key.DOWN, PlayerKeys.Key.CONFIRM);
        armed();
        save("phones-ask-all");
    }

    @Test
    public void oneAndNone() throws Exception {
        open("小明的手机");
        press(PlayerKeys.Key.DOWN);
        save("phones-1");
        press(PlayerKeys.Key.CONFIRM);
        armed();
        press(PlayerKeys.Key.CONFIRM);
        save("phones-0");
        press(PlayerKeys.Key.BACK);
        save("phones-0-help");
    }

    /** 同名、同一分钟、带年份（电视时间不可信时都这样写）：「同名第几台」不能被截掉，十几台也一样。 */
    @Test
    public void twinsWithYear() throws Exception {
        TrustStore t = new TrustStore(new TextStorage.Memory(), "tv-test-1");
        for (int i = 0; i < 12; i++) t.remember("phone-" + i, "小明的手机", "", 1797940800000L);
        open(t, 0);
        press(PlayerKeys.Key.DOWN);
        save("phones-twins-year");
        press(PlayerKeys.Key.UP, PlayerKeys.Key.CONFIRM);
        save("phones-twins-year-ask");
        press(PlayerKeys.Key.BACK);
        for (int i = 0; i < 11; i++) press(PlayerKeys.Key.DOWN);
        save("phones-twins-year-12");
        for (TextView v : whenRows()) {
            String s = v.getText().toString();
            assertTrue(s, s.contains("同名第 "));
            assertTrue(s + " 被截断", v.getPaint().measureText(s) <= v.getWidth() + 1);
        }
    }

    /** 名单里每台的第二行字。 */
    private java.util.List<TextView> whenRows() {
        java.util.List<TextView> out = new java.util.ArrayList<TextView>();
        ViewGroup rows = org.robolectric.util.ReflectionHelpers.getField(w.phones, "rows");
        for (int i = 0; i < rows.getChildCount() - 1; i++) out.add((TextView) ((ViewGroup) rows.getChildAt(i)).getChildAt(1));
        return out;
    }

    @Test
    public void twenty() throws Exception {
        open(many(20));
        press(PlayerKeys.Key.DOWN);
        save("phones-20-top");
        for (int i = 0; i < 10; i++) press(PlayerKeys.Key.DOWN);
        save("phones-20-mid");
        for (int i = 0; i < 9; i++) press(PlayerKeys.Key.DOWN);
        save("phones-20-last-phone");
        press(PlayerKeys.Key.DOWN);
        save("phones-20-end");
    }
}
