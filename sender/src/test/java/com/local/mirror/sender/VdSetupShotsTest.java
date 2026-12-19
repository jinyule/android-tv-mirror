package com.local.mirror.sender;

import static org.junit.Assume.assumeTrue;

import android.app.Dialog;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.view.View;
import android.view.WindowManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;

/**
 * V37–V53、V10、V01、V02 的渲染图（Robolectric，Android 36 原生排版，384 dp 宽；不是真机截图，只用来自查布局和配色；
 * WP-P1-UI-A）。只在设了环境变量 {@code VD_SHOTS_DIR} 时运行：
 * {@code VD_SHOTS_DIR=<目录> ./gradlew :sender:testDebugUnitTest --tests '*VdSetupShotsTest'}。
 * 文件名 {@code <截图名>[-<变体>]-{day,night}.png}（截图名按 IMPL-SPEC §12.10.11；变体按 {@link VdSetupFixtures#reasons}）。
 * 长页另出一张 {@code -full}（整页内容高度，看折行用）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class VdSetupShotsTest {
    static final Map<String, String> NAMES = new LinkedHashMap<>();
    static {
        NAMES.put("V37", "vd-home-preparing");
        NAMES.put("V38", "vd-home-need-step");
        NAMES.put("V39", "vd-in-setup-dev");
        NAMES.put("V40", "vd-in-setup-wd");
        NAMES.put("V41", "vd-in-pair-start");
        NAMES.put("V42", "vd-in-pair-waiting");
        NAMES.put("V43", "vd-in-pair-found");
        NAMES.put("V44", "vd-in-pair-working");
        NAMES.put("V45", "vd-in-pair-error");
        NAMES.put("V46", "vd-in-pair-notif");
        NAMES.put("V47", "vd-in-pair-manual");
        NAMES.put("V48", "vd-in-preparing");
        NAMES.put("V49", "vd-in-prepare-failed");
        NAMES.put("V50", "vd-in-recover-wd");
        NAMES.put("V51", "vd-in-recover-wifi");
        NAMES.put("V52", "vd-in-repair");
        NAMES.put("V53", "vd-in-recover-dev");
        // DESIGN-qr-pairing §3.9（Q3）
        NAMES.put("V62", "vd-in-qr-start");
        NAMES.put("V63", "vd-in-qr-asking");
        NAMES.put("V64", "vd-in-qr-waiting");
        NAMES.put("V65", "vd-in-qr-working");
        NAMES.put("V66", "vd-in-qr-error");
        NAMES.put("V67", "vd-in-qr-pip");
        NAMES.put("V68", "vd-in-qr-pick");
        NAMES.put("V10", "vd-setup-done");
        NAMES.put("V01", "vd-in-options");
        NAMES.put("V02", "vd-no-wireless");
    }

    @Test public void day() throws IOException {
        shoot(false);
    }

    @Test public void night() throws IOException {
        shoot(true);
    }

    private void shoot(boolean night) throws IOException {
        String dir = System.getenv("VD_SHOTS_DIR");
        assumeTrue("没设 VD_SHOTS_DIR，跳过渲染图", dir != null && !dir.isEmpty());
        File out = new File(dir);
        if (!out.isDirectory() && !out.mkdirs()) throw new IOException("建不了目录 " + out);
        if (night) RuntimeEnvironment.setQualifiers("+night");
        // VD_SHOTS_FONT=1.5：大字号抽查；VD_SHOTS_ONLY=V62,V66/tvoff：只拍这几个（不写变体 = 全部变体）
        String font = System.getenv("VD_SHOTS_FONT");
        float scale = font == null || font.isEmpty() ? 1f : Float.parseFloat(font);
        if (scale != 1f) RuntimeEnvironment.setFontScale(scale);
        String only = System.getenv("VD_SHOTS_ONLY");
        java.util.List<String> picks = only == null || only.isEmpty() ? null : java.util.Arrays.asList(only.split(","));
        String suffix = scale == 1f ? "" : "-x" + font;
        VdBuiltinUi.override = true;
        try {
            for (Map.Entry<String, String> e : NAMES.entrySet()) {
                TestExtras.VdCase c = TestExtras.VdCase.valueOf(e.getKey());
                for (String r : VdSetupFixtures.reasons(c)) {
                    if (picks != null && !picks.contains(c.name()) && !picks.contains(c.name() + "/" + r)) continue;
                    if (c == TestExtras.VdCase.V67) shootPip(r, e.getValue(), night, out, suffix);
                    else shootOne(c, r, e.getValue(), night, out, suffix);
                }
            }
        } finally {
            VdBuiltinUi.override = null;
        }
    }

    /** V67 画中画小窗：按 2 : 1、宽 240 dp 渲染（§3.9；真机上大小由系统定）。 */
    private static void shootPip(String reason, String base, boolean night, File out, String suffix) throws IOException {
        VdSetupFixtures.Fixture f = VdSetupFixtures.of(TestExtras.VdCase.V67, reason);
        QrPairPipActivity.testEngine = f.engine;
        QrPairPipActivity.testNow = f.clock;
        QrPairPipActivity.testPipResult = true;
        try {
            ActivityController<QrPairPipActivity> controller = Robolectric.buildActivity(QrPairPipActivity.class);
            controller.setup();
            QrPairPipActivity a = controller.get();
            float density = a.getResources().getDisplayMetrics().density;
            int w = Math.round(240 * density);
            int h = w / 2;
            View decor = a.getWindow().getDecorView();
            layout(decor, w, h);
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            canvas.drawColor(PhoneColors.of(a).bg);
            decor.draw(canvas);
            String name = base + (reason.isEmpty() ? "" : "-" + reason) + suffix + (night ? "-night" : "-day");
            write(bmp, new File(out, name + ".png"));
            controller.pause().stop().destroy();
        } finally {
            QrPairPipActivity.testEngine = null;
            QrPairPipActivity.testNow = 0;
            QrPairPipActivity.testPipResult = null;
        }
    }

    private static void shootOne(TestExtras.VdCase c, String reason, String base, boolean night, File out, String suffix)
            throws IOException {
        Intent intent = new Intent().putExtra("vd_state", c.name());
        if (!reason.isEmpty()) intent.putExtra("vd_reason", reason);
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class, intent);
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.setup();
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
        String name = base + (reason.isEmpty() || c == TestExtras.VdCase.V02 ? "" : "-" + reason) + suffix
                + (night ? "-night" : "-day");
        MainActivity a = controller.get();
        write(render(a, 0), new File(out, name + ".png"));
        int full = contentHeight(a);
        if (full > a.getResources().getDisplayMetrics().heightPixels && !dialogShown()) {
            write(render(a, full), new File(out, name + "-full.png"));
        }
        controller.pause().stop().destroy();
        for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) d.dismiss();
        ShadowLooper.idleMainLooper();
    }

    private static boolean dialogShown() {
        for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) return true;
        return false;
    }

    /** 页面里最高的滚动内容加上它上面的部分（没有滚动区时为 0）。 */
    private static int contentHeight(MainActivity a) {
        View decor = a.getWindow().getDecorView();
        int[] best = {0};
        scan(decor, decor, best);
        return best[0];
    }

    private static void scan(View root, View v, int[] best) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof android.widget.ScrollView && ((android.widget.ScrollView) v).getChildCount() > 0) {
            View child = ((android.widget.ScrollView) v).getChildAt(0);
            int extra = child.getHeight() - v.getHeight();
            if (extra > 0) best[0] = Math.max(best[0], root.getHeight() + extra);
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) scan(root, g.getChildAt(i), best);
        }
    }

    /** 活动窗口 + 上面所有对话框窗口（按打开顺序叠，遮罩按各自的 dimAmount）；height > 0 时按这个高度重新排整页。 */
    private static Bitmap render(MainActivity a, int height) {
        View decor = a.getWindow().getDecorView();
        int w = decor.getWidth();
        int h = decor.getHeight();
        if (w <= 0 || h <= 0) {
            w = a.getResources().getDisplayMetrics().widthPixels;
            h = a.getResources().getDisplayMetrics().heightPixels;
            layout(decor, w, h);
        }
        int origH = h;
        if (height > 0) {
            h = height;
            layout(decor, w, h);
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(PhoneColors.of(a).bg);
        decor.draw(canvas);
        for (Dialog d : ShadowDialog.getShownDialogs()) {
            if (!d.isShowing() || d.getWindow() == null) continue;
            WindowManager.LayoutParams lp = d.getWindow().getAttributes();
            if ((lp.flags & WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0) {
                canvas.drawColor(Color.argb(Math.round(255 * lp.dimAmount), 0, 0, 0));
            }
            View dv = d.getWindow().getDecorView();
            layout(dv, w, h);
            dv.draw(canvas);
        }
        if (height > 0) layout(decor, w, origH);
        return bmp;
    }

    private static void layout(View v, int w, int h) {
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, w, h);
    }

    private static void write(Bitmap bmp, File file) throws IOException {
        try (OutputStream os = new FileOutputStream(file)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
        }
    }
}
