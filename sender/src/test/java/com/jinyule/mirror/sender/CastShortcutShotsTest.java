package com.jinyule.mirror.sender;

import static org.junit.Assume.assumeTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.view.View;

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
import org.robolectric.shadows.ShadowLooper;

/**
 * day4-shortcut 的渲染图（Robolectric，不是真机截图，只用来自查布局和配色）。只在设了环境变量
 * {@code SHORTCUT_SHOTS_DIR} 时运行。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h1400dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class CastShortcutShotsTest {
    private static final String ID = "7f3a41c8-0000-4000-8000-000000000001";

    @Test public void day() throws Exception {
        shoot("day");
    }

    @Test @Config(qualifiers = "+night") public void night() throws Exception {
        shoot("night");
    }

    @Test @Config(qualifiers = "w320dp-h1900dp-night-xhdpi") public void narrowLargeFont() throws Exception {
        RuntimeEnvironment.setFontScale(1.5f);
        shoot("narrow-large");
    }

    private void shoot(String suffix) throws Exception {
        String dir = System.getenv("SHORTCUT_SHOTS_DIR");
        assumeTrue("没设 SHORTCUT_SHOTS_DIR，跳过渲染图", dir != null && !dir.isEmpty());
        File out = new File(dir);
        if (!out.isDirectory() && !out.mkdirs()) throw new IOException("建不了目录 " + out);
        Context app = RuntimeEnvironment.getApplication();
        shadowOf(app.getSystemService(ShortcutManager.class)).setIsRequestPinShortcutSupported(true);
        app.getSharedPreferences("shortcut", Context.MODE_PRIVATE).edit().putBoolean("castOnce", true).apply();
        DeviceHistory.remember(app, "示例电视", "10.0.0.8", 27183, ID);
        CastShortcuts.Ref ref = CastShortcuts.Ref.of(DeviceHistory.load(app).get(0));
        for (HomeShortcut.Kind kind : HomeShortcut.Kind.values()) {
            HomeShortcut.post(kind, ref, "示例电视-7F3A");
            ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class, new Intent()).setup();
            ShadowLooper.idleMainLooper(700, TimeUnit.MILLISECONDS);
            write(render(c.get()), new File(out, "home-" + kind.name().toLowerCase(java.util.Locale.ROOT) + "-" + suffix + ".png"));
            c.pause().stop().destroy();
            HomeShortcut.clear();
        }
        FakeLan.get().hold();
        ActivityController<CastShortcutActivity> e = Robolectric.buildActivity(CastShortcutActivity.class,
                CastShortcuts.intent(app, ref)).setup();
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS);
        write(render(e.get()), new File(out, "finding-" + suffix + ".png"));
        Drawable icon = app.getDrawable(R.drawable.ic_shortcut_cast);
        Bitmap b = Bitmap.createBitmap(288, 288, Bitmap.Config.ARGB_8888);
        icon.setBounds(0, 0, 288, 288);
        icon.draw(new Canvas(b));
        write(b, new File(out, "icon.png"));
    }

    private static Bitmap render(Activity a) {
        View decor = a.getWindow().getDecorView();
        int w = a.getResources().getDisplayMetrics().widthPixels;
        int h = a.getResources().getDisplayMetrics().heightPixels;
        for (int i = 0; i < 2; i++) {
            decor.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            decor.layout(0, 0, w, h);
            ShadowLooper.idleMainLooper();
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(PhoneColors.of(a).bg);
        decor.draw(canvas);
        return bmp;
    }

    private static void write(Bitmap bmp, File file) throws IOException {
        try (OutputStream os = new FileOutputStream(file)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
        }
    }
}
