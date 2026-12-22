package com.local.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;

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
import java.util.Random;
import java.util.concurrent.TimeUnit;

/** 第 51 节的电视界面真实排版：长名字不碰到码、面板放得下。设了 RENDER_OUT 时另存 PNG。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class FirstVisitRenderTest {
    private static final String LONG = "客厅里那台特别特别长名字的手机，后面还有一大串字母 ABCDEFG";

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private static void show(View v, String name) throws Exception {
        attach(v);
        save(v, name);
    }

    private static void attach(View v) {
        android.app.Activity a = Robolectric.buildActivity(android.app.Activity.class).setup().get();
        a.setContentView(v, new ViewGroup.LayoutParams(1920, 1080));
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
    }

    private static void save(View v, String name) throws Exception {
        v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, 1920, 1080);
        String dir = System.getenv("RENDER_OUT");
        if (dir == null || dir.isEmpty()) return;
        new File(dir).mkdirs();
        Bitmap b = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888);
        v.draw(new Canvas(b));
        try (OutputStream o = new FileOutputStream(new File(dir, name + ".png"))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, o);
        }
    }

    private static FirstVisitView page(String phone) {
        FirstVisitView v = new FirstVisitView(ctx());
        v.setQr(com.local.mirror.proto.DiscoveryQr.build(Collections.singletonList("10.0.0.98"), 27183,
                com.local.mirror.proto.DiscoveryQr.newToken(new Random(1))));
        v.ask(phone, 96000);
        return v;
    }

    private static void noOverlap(FirstVisitView v) {
        ViewGroup c = v.content;
        View text = c.getChildAt(0);
        View qr = c.getChildAt(1);
        assertTrue("文字 " + text.getRight() + " 碰到码 " + qr.getLeft(), text.getRight() + 40 <= qr.getLeft());
        assertTrue(text.getTop() >= 54 && text.getBottom() <= 1026);
        assertTrue(qr.getTop() >= 54 && qr.getBottom() <= 1026 && qr.getRight() <= 1920);
    }

    @Test
    public void ask() throws Exception {
        show(page("小明的手机").content, "first-ask-unarmed");
        FirstVisitView v = page("小明的手机");
        v.setArmed(true);
        show(v.content, "first-ask");
        noOverlap(v);
        FirstVisitView early = page("小明的手机");
        early.setEarly(true);
        show(early.content, "first-ask-early");
        noOverlap(early);
        FirstVisitView wrong = page("小明的手机");
        wrong.setArmed(true);
        wrong.setWrongKey();
        show(wrong.content, "first-ask-wrong-key");
        noOverlap(wrong);
    }

    /** Robolectric 的 TextUtils.ellipsize 按「一个字 1 像素」算，图里名字由控件自己省略、没有右引号；真机按宽度截，引号在。 */
    @Test
    public void askLongName() throws Exception {
        FirstVisitView v = page(LONG);
        show(v.content, "first-ask-long");
        noOverlap(v);
    }

    @Test
    public void askNoNameNoQr() throws Exception {
        FirstVisitView v = new FirstVisitView(ctx());
        v.setQr(null);
        v.ask("", 5000);
        show(v.content, "first-ask-noname");
        assertNull(v.qrContent());
    }

    @Test
    public void allowed() throws Exception {
        FirstVisitView v = page("小明的手机");
        v.allowed("小明的手机");
        show(v.content, "first-allowed");
    }

    private static View help(boolean ask, String name) throws Exception {
        TrustStore t = new TrustStore(new TextStorage.Memory(), "tv-test-1");
        for (int i = 0; i < 12; i++) t.remember("phone-" + i, "手机", "", 0);
        MirrorHub.useTrustStore(t);
        WaitingView w = new WaitingView(ctx());
        WaitingView.State st = new WaitingView.State();
        st.page = WaitingView.Page.WAITING;
        st.tvName = "客厅电视";
        st.ips = Collections.singletonList("10.0.0.98");
        w.bind(st);
        w.forget.opened();
        w.showHelp(true);
        // 先挂到窗口上再按键：挂上去会触发「面板打开、从头来」，反过来就画不到二次确认
        attach(w.content);
        if (ask) w.forget.onKey(PlayerKeys.Key.DOWN, 0, null);
        assertEquals(ask, w.forget.asking());
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS);
        save(w.content, name);
        return w.forget.view;
    }

    @Test
    public void helpPanelFits() throws Exception {
        for (boolean ask : new boolean[] {false, true}) {
            View row = help(ask, ask ? "help-forget-ask" : "help-forget");
            ViewGroup panel = (ViewGroup) row.getParent();
            assertTrue("底行 " + row.getBottom() + " 超出面板 " + panel.getHeight(),
                    row.getBottom() <= panel.getHeight() - panel.getPaddingBottom());
            View before = panel.getChildAt(panel.indexOfChild(row) - 1);
            assertTrue("至少留点空", before.getHeight() >= 16);
        }
    }

    @Test
    public void playerStripAndPrompt() throws Exception {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("小明的手机", false, false, 0);
        m.setFirstTrusted(true);
        m.onFirstFrame(0);
        PlayerModel.Snapshot s = m.snapshot(500, TakeoverPolicy.Prompt.NONE, 500000L);
        assertEquals("已记住这台手机，下次不再问", s.strip.subText());
        PlayerOverlays o = new PlayerOverlays(ctx());
        attach(o.content);
        o.bind(s, null, 500, 1920, 864);
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        save(o.content, "strip-remembered");

        TakeoverPolicy.Prompt p = new TakeoverPolicy.Prompt(true, "手机B", 1000000L, -1, 10000000L, 1);
        p.willRemember = true;
        PlayerOverlays o2 = new PlayerOverlays(ctx());
        attach(o2.content);
        o2.bind(m.snapshot(13000, p, 13000000L), null, 13000, 1920, 864);
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        save(o2.content, "prompt-new-phone");
    }
}
