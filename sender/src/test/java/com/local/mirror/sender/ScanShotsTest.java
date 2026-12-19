package com.local.mirror.sender;

import static org.junit.Assume.assumeTrue;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.view.View;

import com.local.mirror.proto.DiscoveryQr;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import org.junit.After;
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
 * WP-SCAN 的渲染图（Robolectric，Android 36 原生排版，384 dp 宽；不是真机截图，只用来自查布局和配色）。
 * 只在设了环境变量 {@code SCAN_SHOTS_DIR} 时运行：
 * {@code SCAN_SHOTS_DIR=<目录> ./gradlew :sender:testDebugUnitTest --tests '*ScanShotsTest'}。
 * 相机画面用深色渐变代替。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ScanShotsTest {
    @After public void tearDown() throws Exception {
        ScanActivity.fakePreview = null;
        ScanAdded.clear();
        setStatic("searchedOnce", false);
        setStatic("manualItem", null);
    }

    @Test public void day() throws Exception {
        shoot(false);
    }

    @Test public void night() throws Exception {
        shoot(true);
    }

    private void shoot(boolean night) throws Exception {
        String dir = System.getenv("SCAN_SHOTS_DIR");
        assumeTrue("没设 SCAN_SHOTS_DIR，跳过渲染图", dir != null && !dir.isEmpty());
        File out = new File(dir);
        if (!out.isDirectory() && !out.mkdirs()) throw new IOException("建不了目录 " + out);
        if (night) RuntimeEnvironment.setQualifiers("+night");
        String sfx = night ? "-night" : "-day";

        // 首页：搜不到电视（空态把扫码放第一条 + 按钮）
        homeState();
        ActivityController<MainActivity> home = Robolectric.buildActivity(MainActivity.class, new Intent()).setup();
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
        write(render(home.get()), new File(out, "home-empty-scan" + sfx + ".png"));
        home.pause().stop().destroy();

        // 扫码页：权限说明 / 被拒绝
        ActivityController<ScanActivity> ask = Robolectric.buildActivity(ScanActivity.class).setup();
        write(render(ask.get()), new File(out, "scan-ask" + sfx + ".png"));
        ask.get().onRequestPermissionsResult(11, new String[] {android.Manifest.permission.CAMERA},
                new int[] {android.content.pm.PackageManager.PERMISSION_DENIED});
        write(render(ask.get()), new File(out, "scan-denied" + sfx + ".png"));
        ask.get().showState(ScanActivity.State.CAMERA_FAILED);
        write(render(ask.get()), new File(out, "scan-failed" + sfx + ".png"));
        ask.pause().stop().destroy();

        // 扫码页：取景（假预览）、扫到配对码、扫到别的码
        ScanActivityTest.grantCamera();
        ScanActivity.fakePreview = ScanActivity.fakePreviewDrawable();
        ActivityController<ScanActivity> cam = Robolectric.buildActivity(ScanActivity.class).setup();
        write(render(cam.get()), new File(out, "scan-camera" + sfx + ".png"));
        cam.get().onScanned("WIFI:T:ADB;S:ADB_WIFI_x;P:123456;;");
        write(render(cam.get()), new File(out, "scan-camera-wrong-pair" + sfx + ".png"));
        cam.get().onScanned("https://example.com/");
        write(render(cam.get()), new File(out, "scan-camera-wrong-other" + sfx + ".png"));
        // 扫到发现码 → 回首页（选中 + 轻提示）
        cam.get().onScanned(DiscoveryQr.build(Arrays.asList("10.0.0.96"), 27183,
                "11111111-1111-1111-1111-111111111111", "示例电视", "ABCD2345"));
        cam.pause().stop().destroy();
        ScanActivity.fakePreview = null;

        homeState();
        ActivityController<MainActivity> back = Robolectric.buildActivity(MainActivity.class, new Intent()).setup();
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
        write(render(back.get()), new File(out, "home-scanned" + sfx + ".png"));
        back.pause().stop().destroy();
        ScanAdded.clear();
        setStatic("manualItem", null);
    }

    /** 不真的去搜：当作刚搜完、没搜到。 */
    private static void homeState() throws Exception {
        setStatic("searchedOnce", true);
        setStatic("discovering", false);
        setStatic("noNetwork", false);
        setStatic("lastFound", new ArrayList<DeviceDiscovery.Found>());
        setStatic("lastDiscoverStartMs", SystemClock.elapsedRealtime() - 1);
    }

    private static void setStatic(String name, Object v) throws Exception {
        Field f = MainActivity.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(null, v);
    }

    private static Bitmap render(Activity a) {
        View decor = a.getWindow().getDecorView();
        int w = a.getResources().getDisplayMetrics().widthPixels;
        int h = a.getResources().getDisplayMetrics().heightPixels;
        decor.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, w, h);
        // FinderView 在 onLayout 里才算出说明文字的位置，再排一次
        ShadowLooper.idleMainLooper();
        decor.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, w, h);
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
