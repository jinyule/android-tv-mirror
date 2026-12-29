package com.jinyule.mirror.sender;

import static org.junit.Assume.assumeTrue;

import android.app.Dialog;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ScrollView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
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
 * V54–V61 的渲染图（Robolectric，Android 36 原生排版，384 dp 宽；不是真机截图，只用来自查布局和配色；WP-P1-UI-B）。
 * 只在设了环境变量 {@code VD_SHOTS_DIR} 时运行：
 * {@code VD_SHOTS_DIR=<目录> ./gradlew :sender:testDebugUnitTest --tests '*VdHelperShotsTest'}。
 * 文件名 {@code <截图名>[-<变体>]-{day,night}.png}（截图名按 IMPL-SPEC §12.10.11）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class VdHelperShotsTest {
    private static final String[][] CASES = {
            {"V54", null, "vd-in-consent"}, {"V54", "checked", "vd-in-consent"}, {"V54", "working", "vd-in-consent"},
            {"V54", "system", "vd-in-consent"}, {"V54", "unverified", "vd-in-consent"},
            {"V55", "unverified", "vd-in-manage"},
            {"V55", null, "vd-in-manage"}, {"V55", "stopped", "vd-in-manage"}, {"V55", "unpaired", "vd-in-manage"},
            {"V55", "repair", "vd-in-manage"}, {"V55", "shizuku", "vd-in-manage"}, {"V55", "preparing", "vd-in-manage"},
            {"V55", "refused", "vd-in-manage"}, {"V55", "on", "vd-in-manage"}, {"V55", "system", "vd-in-manage"},
            {"V55", "failed", "vd-in-manage"}, {"V55", "revoke-pending", "vd-in-manage"},
            {"V55", "grant-pending", "vd-in-manage"},
            {"V56", null, "vd-in-stop-ask"}, {"V57", null, "vd-in-unpair-ask"},
            {"V58", null, "vd-in-shizuku"}, {"V58", "none", "vd-in-shizuku"}, {"V58", "grant", "vd-in-shizuku"},
            {"V58", "denied", "vd-in-shizuku"}, {"V58", "wait", "vd-in-shizuku"}, {"V58", "confirm", "vd-in-shizuku"},
            {"V59", null, "vd-in-helper-lost"},
            {"V60", "quiet", "vd-in-notification"}, {"V60", "found", "vd-in-notification"},
            {"V60", "code", "vd-in-notification"}, {"V60", "window", "vd-in-notification"},
            {"V60", "working", "vd-in-notification"}, {"V60", "done", "vd-in-notification"},
            {"V60", "problem", "vd-in-notification"},
            {"V60", "qr", "vd-in-notification"}, {"V60", "qr_retry", "vd-in-notification"},
            {"V60", "qr_locked", "vd-in-notification"}, {"V60", "qr_failed", "vd-in-notification"},
            {"V60", "qr_hijack", "vd-in-notification"},
            {"V61", null, "vd-in-privacy"},
            // 面板比屏幕高：另出一张滚到底的（变体 end 只在这里用，不传给夹具）
            {"V61", "end", "vd-in-privacy"},
            // 入口：「投什么」面板里的文字链接（V01 面板）
            {"V01", null, "vd-in-entry"},
    };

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
        for (String[] c : CASES) {
            Intent intent = new Intent().putExtra("vd_state", c[0]);
            boolean scrollEnd = "end".equals(c[1]);
            if (c[1] != null && !scrollEnd) intent.putExtra("vd_reason", c[1]);
            ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class, intent);
            controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
            controller.setup();
            // 面板入场动画、轻提示都走完（不超过 3 秒的轻提示时长）
            ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
            String name = c[2] + (c[1] == null ? "" : "-" + c[1]) + (night ? "-night" : "-day") + ".png";
            write(render(controller.get(), scrollEnd), new File(out, name));
            controller.pause().stop().destroy();
            for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) d.dismiss();
            ShadowLooper.idleMainLooper();
        }
    }

    /** 活动窗口 + 上面所有对话框窗口（按打开顺序叠，遮罩按各自的 dimAmount）。 */
    private static Bitmap render(MainActivity a, boolean scrollEnd) {
        View decor = a.getWindow().getDecorView();
        int w = decor.getWidth();
        int h = decor.getHeight();
        if (w <= 0 || h <= 0) {
            w = a.getResources().getDisplayMetrics().widthPixels;
            h = a.getResources().getDisplayMetrics().heightPixels;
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
            if (scrollEnd) scrollToEnd(dv);
            dv.draw(canvas);
        }
        return bmp;
    }

    private static void scrollToEnd(View v) {
        if (v instanceof ScrollView) {
            ScrollView sv = (ScrollView) v;
            if (sv.getChildCount() > 0) sv.scrollTo(0, sv.getChildAt(0).getHeight());
        } else if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) scrollToEnd(g.getChildAt(i));
        }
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
