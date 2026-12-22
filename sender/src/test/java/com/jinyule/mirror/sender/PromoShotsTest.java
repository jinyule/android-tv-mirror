package com.jinyule.mirror.sender;

import static org.junit.Assume.assumeTrue;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.View;
import android.view.WindowInsets;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.sender.VdBuiltinUi.Helper;
import com.jinyule.mirror.sender.vd.VdRoute.Wd;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.util.ReflectionHelpers;

/**
 * 宣传页用的手机界面图（真界面代码渲染，整屏 780 px 宽，状态栏和底部手势条是画上去的）。平时跳过，只在设了环境变量
 * {@code PROMO_OUT}（输出目录）时运行；一般由 {@code tools/promo/build.sh} 调。{@code PROMO_SCAN_BG} 是扫码那张的取景画面。
 * 电视名、地址、App 都是示例，App 图标是这里自己画的。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w412dp-h945dp-303dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class PromoShotsTest {
    private static final int W = 780, H = 1789;
    private static final int STATUS_DP = 34, NAV_DP = 18;
    /** 不带电视编号：带了名字后面会多出「-3F2A」这样的短号，宣传图里不需要。 */
    private static final DeviceDiscovery.Found LIVING = new DeviceDiscovery.Found("客厅", "10.0.0.11", 27183, null);
    private static final DeviceDiscovery.Found BEDROOM = new DeviceDiscovery.Found("卧室", "10.0.0.12", 27183, null);
    private static final VdBuiltinUi.State READY = new VdBuiltinUi.Builder().paired(true).helper(Helper.READY).build();

    private File out;

    @Before public void setUp() throws IOException {
        String dir = System.getenv("PROMO_OUT");
        assumeTrue("没设 PROMO_OUT，跳过宣传图", dir != null && !dir.isEmpty());
        out = new File(dir);
        if (!out.isDirectory() && !out.mkdirs()) throw new IOException("建不了目录 " + out);
    }

    @After public void tearDown() {
        VdBuiltinUi.override = null;
        ScanActivity.fakePreview = null;
        ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
    }

    @Test public void home() throws IOException {
        shot("phone-home", READY, a -> { });
    }

    @Test public void homeDark() throws IOException {
        RuntimeEnvironment.setQualifiers("+night");
        shot("phone-home-dark", READY, a -> { });
    }

    @Test public void app() throws IOException {
        // 「视频 App」那一组按包名认，这里借一个包名，名字和图标都是示例
        install("org.videolan.vlc", "视频", 0);
        install("com.example.photos", "相册", 1);
        install("com.example.slides", "幻灯片", 2);
        install("com.example.music", "音乐", 3);
        install("com.example.docs", "文档", 4);
        install("com.example.map", "地图", 5);
        Application app = RuntimeEnvironment.getApplication();
        // 上次投过的时间写成昨天和三天前，免得和状态栏的时间对不上
        long day = 86_400_000L, now = System.currentTimeMillis();
        app.getSharedPreferences("virtual_display", Application.MODE_PRIVATE).edit()
                .putLong("recent:org.videolan.vlc", now - day).putLong("recent:com.example.photos", now - 3 * day).apply();
        VdUi.rememberSelection(app, "org.videolan.vlc");
        shot("phone-app", READY, a -> {
            VdPages pages = ReflectionHelpers.getField(a, "vdPages");
            pages.openApps(false, null, "");
            settle(); // 名单和图标在后台线程读
            // 展开「其他 App」
            View more = withText(a.getWindow().getDecorView(), Copy.VD_APPS_MORE);
            while (!more.hasOnClickListeners()) more = (View) more.getParent();
            more.performClick();
        });
    }

    @Test public void casting() throws Exception {
        MirrorSession.Env env = (MirrorSession.Env) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {MirrorSession.Env.class}, (p, m, args) -> m.getReturnType() == long.class ? 0L
                        : m.getReturnType() == int.class ? 0 : m.getReturnType() == boolean.class ? false : null);
        MirrorSession s = new MirrorSession(env, Target.of(LIVING.name, LIVING.host, LIVING.port),
                Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080, true, null);
        ReflectionHelpers.setField(s, "current", connection());
        AudioSlot.Capture sound = (AudioSlot.Capture) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {AudioSlot.Capture.class}, (p, m, args) -> null);
        ReflectionHelpers.setField(s, "audio", new AudioSlot(sound));
        com.jinyule.mirror.proto.KeyValues caps = ReflectionHelpers.getField(s, "caps");
        caps.put("maxFps", "60");
        ReflectionHelpers.setField(s, "castingSinceWallMs", System.currentTimeMillis() - 743_000);
        ReflectionHelpers.setStaticField(MirrorService.class, "session", s);
        shot("phone-casting", READY, MainActivity::refreshStatus);
    }

    @Test public void setup() throws IOException {
        shot("phone-setup", new VdBuiltinUi.Builder().build(), a -> {
            VdPages pages = ReflectionHelpers.getField(a, "vdPages");
            pages.openBuiltinSetup(false);
        });
    }

    @Test public void scan() throws IOException {
        String bg = System.getenv("PROMO_SCAN_BG");
        assumeTrue("没设 PROMO_SCAN_BG，跳过", bg != null && !bg.isEmpty());
        Bitmap b = BitmapFactory.decodeFile(bg);
        if (b == null) throw new IOException("读不了 " + bg);
        ScanActivityTest.grantCamera();
        ScanActivity.fakePreview = new BitmapDrawable(RuntimeEnvironment.getApplication().getResources(), b);
        ActivityController<ScanActivity> c = Robolectric.buildActivity(ScanActivity.class).setup();
        settle();
        write(c.get(), "phone-scan", true);
        c.pause().stop().destroy();
    }

    private void shot(String name, VdBuiltinUi.State state, Consumer<MainActivity> act) throws IOException {
        HermeticTestApp.resetDiscoveryState();
        FakeLan.get().answer(LIVING, BEDROOM);
        // 投过客厅：一打开就选中它
        Application app = RuntimeEnvironment.getApplication();
        DeviceHistory.remember(app, BEDROOM.name, BEDROOM.host, BEDROOM.port, BEDROOM.tvId);
        DeviceHistory.remember(app, LIVING.name, LIVING.host, LIVING.port, LIVING.tvId);
        VdBuiltinUi.override = true;
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class, new Intent());
        MainActivity a = c.get();
        c.create();
        VdPages pages = ReflectionHelpers.getField(a, "vdPages");
        pages.sdkOverride = 36;
        pages.useEngine(new VdBuiltinUi.Fake(state), new VdBuiltinUi.Sys(false, false, Wd.OFF));
        c.start().resume().visible();
        settle();
        act.accept(a);
        settle();
        write(a, name, false);
        c.pause().stop().destroy();
        settle();
    }

    private static View withText(View v, String text) {
        if (v instanceof android.widget.TextView && text.contentEquals(((android.widget.TextView) v).getText())) return v;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View hit = withText(g.getChildAt(i), text);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    /** 只要「连着」这个状态，不真的连：各样东西都是空的。 */
    private static Connection connection() throws ReflectiveOperationException {
        java.lang.reflect.Constructor<?> c = Connection.class.getDeclaredConstructors()[0];
        c.setAccessible(true);
        Class<?>[] types = c.getParameterTypes();
        Object[] args = new Object[types.length];
        for (int i = 0; i < types.length; i++) if (types[i] == int.class) args[i] = 0;
        return (Connection) c.newInstance(args);
    }

    /** 主线程的活和后台线程（读 App 名单、图标）交替做完。 */
    private static void settle() {
        for (int i = 0; i < 10; i++) {
            ShadowLooper.idleMainLooper(60, TimeUnit.MILLISECONDS);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    private void write(Activity a, String name, boolean lightIcons) throws IOException {
        View decor = a.getWindow().getDecorView();
        float d = a.getResources().getDisplayMetrics().density;
        WindowInsets in = new WindowInsets.Builder()
                .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, Math.round(STATUS_DP * d), 0, 0))
                .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, Math.round(NAV_DP * d))).build();
        for (int i = 0; i < 3; i++) { // 底部按钮的高度要排过一遍才传得到上面的列表
            decor.dispatchApplyWindowInsets(in);
            decor.measure(View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY));
            decor.layout(0, 0, W, H);
            settle();
        }
        Bitmap b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        // 按真手机的办法画：直接 draw 到位图上不会按卡片的圆角裁，选中的行会露出直角
        String key = "robolectric.pixelCopyRenderMode";
        String old = System.getProperty(key);
        System.setProperty(key, "hardware");
        try {
            PixelCopy.request(a.getWindow(), b, r -> { }, new Handler(Looper.getMainLooper()));
        } finally {
            if (old == null) System.clearProperty(key);
            else System.setProperty(key, old);
        }
        Canvas c = new Canvas(b);
        bars(c, d, lightIcons ? 0xFFFFFFFF : PhoneColors.of(a).text1);
        VdSetupShotsTest.write(b, new File(out, name + ".png"));
    }

    /** 状态栏（时间、Wi-Fi、电量）和底部手势条。 */
    private static void bars(Canvas c, float d, int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setTextSize(14.5f * d);
        p.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        float cy = STATUS_DP * d * 0.56f;
        c.drawText("20:30", 24 * d, cy + 5.2f * d, p);

        float right = W - 24 * d;
        RectF body = new RectF(right - 25 * d, cy - 6 * d, right - 3 * d, cy + 6 * d);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.3f * d);
        c.drawRoundRect(body, 3.4f * d, 3.4f * d, p);
        p.setStyle(Paint.Style.FILL);
        c.drawRoundRect(body.left + 2.3f * d, body.top + 2.3f * d, body.right - 6 * d, body.bottom - 2.3f * d, 1.6f * d, 1.6f * d, p);
        c.drawRoundRect(right - 1.8f * d, cy - 2.2f * d, right, cy + 2.2f * d, d, d, p);

        float wx = body.left - 17 * d, wy = cy + 5.6f * d;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(1.9f * d);
        for (float r : new float[] {4.6f, 8.2f, 11.8f}) {
            c.drawArc(wx - r * d, wy - r * d, wx + r * d, wy + r * d, 225, 90, false, p);
        }
        p.setStyle(Paint.Style.FILL);
        c.drawCircle(wx, wy - 0.8f * d, 1.6f * d, p);

        p.setAlpha(150);
        c.drawRoundRect(W / 2f - 54 * d, H - 9.5f * d, W / 2f + 54 * d, H - 5.5f * d, 2 * d, 2 * d, p);
    }

    private static void install(String pkg, String label, int kind) {
        Application app = RuntimeEnvironment.getApplication();
        ShadowPackageManager pm = Shadows.shadowOf(app.getPackageManager());
        PackageInfo info = new PackageInfo();
        info.packageName = pkg;
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = pkg;
        info.applicationInfo.nonLocalizedLabel = label;
        pm.installPackage(info);
        ComponentName main = new ComponentName(pkg, pkg + ".Main");
        pm.addActivityIfNotPresent(main);
        IntentFilter f = new IntentFilter(Intent.ACTION_MAIN);
        f.addCategory(Intent.CATEGORY_LAUNCHER);
        pm.addIntentFilterForActivity(main, f);
        pm.setApplicationIcon(pkg, new BitmapDrawable(app.getResources(), icon(kind)));
    }

    /** 自己画的示例图标：渐变圆角底 + 一个简单图形。 */
    private static Bitmap icon(int kind) {
        int[][] bg = {{0xFFF58A5B, 0xFFD9503F}, {0xFF7CC6A4, 0xFF2F8F83}, {0xFFF7C566, 0xFFE58F2A},
                {0xFFB58BE0, 0xFF6D4BB5}, {0xFF7FB2EC, 0xFF3B6FC4}, {0xFFA9CF74, 0xFF5E9A3E}};
        Bitmap b = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, 192, 192, bg[kind][0], bg[kind][1], Shader.TileMode.CLAMP));
        c.drawRoundRect(0, 0, 192, 192, 56, 56, p);
        p.setShader(null);
        p.setColor(0xFFFFFFFF);
        Path path = new Path();
        switch (kind) {
            case 0: // 播放
                path.moveTo(74, 56);
                path.lineTo(138, 96);
                path.lineTo(74, 136);
                path.close();
                p.setStrokeJoin(Paint.Join.ROUND);
                p.setStrokeWidth(12);
                p.setStyle(Paint.Style.FILL_AND_STROKE);
                c.drawPath(path, p);
                break;
            case 1: // 山和太阳
                c.drawCircle(130, 68, 15, p);
                path.moveTo(36, 142);
                path.lineTo(82, 78);
                path.lineTo(108, 114);
                path.lineTo(124, 96);
                path.lineTo(156, 142);
                path.close();
                c.drawPath(path, p);
                break;
            case 2: // 幕布和柱状图
                c.drawRoundRect(42, 50, 150, 124, 10, 10, p);
                c.drawRect(91, 124, 101, 148, p);
                p.setColor(bg[kind][1]);
                c.drawRect(66, 88, 80, 110, p);
                c.drawRect(89, 74, 103, 110, p);
                c.drawRect(112, 64, 126, 110, p);
                break;
            case 3: // 音符
                c.drawCircle(74, 132, 18, p);
                c.drawRect(82, 56, 92, 132, p);
                c.drawCircle(128, 120, 18, p);
                c.drawRect(136, 46, 146, 120, p);
                path.moveTo(82, 56);
                path.lineTo(146, 42);
                path.lineTo(146, 64);
                path.lineTo(82, 78);
                path.close();
                c.drawPath(path, p);
                break;
            case 4: // 一页字
                c.drawRoundRect(56, 42, 136, 150, 10, 10, p);
                p.setColor(bg[kind][1]);
                for (int i = 0; i < 4; i++) c.drawRoundRect(72, 66 + i * 19, i == 3 ? 100 : 120, 74 + i * 19, 4, 4, p);
                break;
            default: // 地图针
                path.moveTo(96, 154);
                path.cubicTo(64, 112, 58, 100, 58, 82);
                path.arcTo(new RectF(58, 44, 134, 120), 180, 180, false);
                path.cubicTo(134, 100, 128, 112, 96, 154);
                path.close();
                c.drawPath(path, p);
                p.setColor(bg[kind][1]);
                c.drawCircle(96, 82, 15, p);
        }
        return b;
    }
}
