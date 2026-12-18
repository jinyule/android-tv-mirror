package com.local.mirror.sender;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Matrix;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.local.mirror.proto.Protocol;
import com.local.mirror.sender.vd.ShizukuClient;
import com.local.mirror.sender.vd.ShizukuStatus;
import com.local.mirror.sender.vd.VirtualDisplaySource;

/**
 * debug 构建专用的虚拟屏调试入口（WP-V 第 1 轮，不依赖主界面；只在 src/debug 的清单里声明，release 没有）。
 * 检查 Shizuku → 授权 → 建虚拟屏并在里面启动应用 → 编码后投到电视；下方预览可点按（触控注入到虚拟屏）。
 *
 * <p>adb 用法（debug 包）：
 * {@code adb shell am start -n com.local.mirror.sender/.VdDebugActivity --es host <电视IP> --es pkg tv.danmaku.bili --ez autostart true}
 */
@android.annotation.SuppressLint({"SetTextI18n", "ClickableViewAccessibility"}) // 调试页：文案不做资源化，预览只接触控
public final class VdDebugActivity extends Activity implements ShizukuClient.Listener {
    private static final String PREFS = "vd_debug";
    private static final int REQUEST_CODE = 0x5644;

    private final Handler main = new Handler(Looper.getMainLooper());
    /** 注入在单独的线程上按顺序做（binder 调用不放主线程，触控事件也不能乱序）。 */
    private HandlerThread injectThread;
    private Handler inject;
    private ShizukuClient client;
    private TextView shizukuText;
    private TextView statusText;
    private EditText hostEdit;
    private EditText pkgEdit;
    private CheckBox audioBox;
    private CheckBox qualityBox;
    private SurfaceView preview;
    private volatile boolean previewOn;
    private volatile String previewNote = "预览：未接";

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            updateTexts();
            ensurePreview();
            main.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        client = ShizukuClient.get(this);
        injectThread = new HandlerThread("镜投-虚拟屏注入");
        injectThread.start();
        inject = new Handler(injectThread.getLooper());
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("镜投 · 虚拟屏调试（WP-V，仅 debug）");
        title.setTextSize(18);
        root.addView(title);

        shizukuText = new TextView(this);
        root.addView(shizukuText);
        root.addView(button("授权 Shizuku", v -> {
            if (!client.requestPermission(REQUEST_CODE)) updateTexts();
        }));

        hostEdit = edit("电视 IP", sp.getString("host", ""));
        hostEdit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        root.addView(hostEdit);
        pkgEdit = edit("应用包名", sp.getString("pkg", "tv.danmaku.bili"));
        root.addView(pkgEdit);
        audioBox = new CheckBox(this);
        audioBox.setText("投声音（只采集该应用，手机不外放）");
        audioBox.setChecked(sp.getBoolean("audio", true));
        root.addView(audioBox);
        qualityBox = new CheckBox(this);
        qualityBox.setText("流畅优先 / 勾选为画质优先（quality）");
        qualityBox.setChecked(sp.getBoolean("quality", false));
        root.addView(qualityBox);

        root.addView(row(button("开始投屏", v -> startCast()), button("停止（关闭应用）", v -> stopCast(false)),
                button("移回手机", v -> stopCast(true))));
        root.addView(row(button("返回", v -> tap(KeyEvent.KEYCODE_BACK)),
                button("播放/暂停", v -> tap(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)),
                button("确认", v -> tap(KeyEvent.KEYCODE_DPAD_CENTER))));

        preview = new SurfaceView(this);
        preview.setBackgroundColor(Color.TRANSPARENT);
        int w = getResources().getDisplayMetrics().widthPixels - 2 * pad;
        preview.setLayoutParams(new LinearLayout.LayoutParams(w, w * 9 / 16));
        preview.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                previewOn = false;
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                previewOn = false;
                ensurePreview();
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                VdDebugPipeline p = VdDebugService.pipeline;
                if (p != null) p.source().setPreviewSurface(null, 0, 0);
                previewOn = false;
            }
        });
        preview.setOnTouchListener(this::onPreviewTouch);
        root.addView(preview);
        TextView hint = new TextView(this);
        hint.setText("预览需要 Android 14+；点预览画面会把触控注入到虚拟屏（没有预览时也可以盲点）。");
        root.addView(hint);

        statusText = new TextView(this);
        statusText.setTextIsSelectable(true);
        root.addView(statusText);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        if (Build.VERSION.SDK_INT >= 30) {
            scroll.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return insets;
            });
        }
        setContentView(scroll);

        client.addListener(this);
        VdDebugService.ui = text -> updateTexts();
        handleExtras(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleExtras(intent);
    }

    /** adb 联调：--es host / --es pkg / --ez audio / --es mode / --ez autostart / --ez stop。 */
    private void handleExtras(Intent i) {
        if (i == null) return;
        if (i.hasExtra("host")) hostEdit.setText(i.getStringExtra("host"));
        if (i.hasExtra("pkg")) pkgEdit.setText(i.getStringExtra("pkg"));
        if (i.hasExtra("audio")) audioBox.setChecked(i.getBooleanExtra("audio", true));
        if (i.hasExtra("mode")) qualityBox.setChecked(Protocol.MODE_QUALITY.equals(i.getStringExtra("mode")));
        if (i.getBooleanExtra("stop", false)) {
            stopCast(i.getBooleanExtra("moveToPhone", false));
        } else if (i.getBooleanExtra("autostart", false)) {
            main.postDelayed(this::startCast, 500);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        main.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(refresh);
    }

    @Override
    protected void onDestroy() {
        client.removeListener(this);
        VdDebugService.ui = null;
        injectThread.quitSafely();
        super.onDestroy();
    }

    @Override
    public void onShizukuStatus(ShizukuStatus status) {
        updateTexts();
    }

    private void startCast() {
        String host = hostEdit.getText().toString().trim();
        String pkg = pkgEdit.getText().toString().trim();
        if (host.isEmpty() || pkg.isEmpty()) {
            statusText.setText("请填电视 IP 和应用包名");
            return;
        }
        ShizukuStatus st = client.status();
        if (!st.ready()) {
            statusText.setText("Shizuku 未就绪：" + st.hint);
            if (st == ShizukuStatus.NEED_PERMISSION) client.requestPermission(REQUEST_CODE);
            return;
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("host", host).putString("pkg", pkg)
                .putBoolean("audio", audioBox.isChecked()).putBoolean("quality", qualityBox.isChecked()).apply();
        Intent i = new Intent(this, VdDebugService.class).setAction(VdDebugService.ACTION_START)
                .putExtra(VdDebugService.EXTRA_HOST, host)
                .putExtra(VdDebugService.EXTRA_PKG, pkg)
                .putExtra(VdDebugService.EXTRA_AUDIO, audioBox.isChecked())
                .putExtra(VdDebugService.EXTRA_MODE, qualityBox.isChecked() ? Protocol.MODE_QUALITY : Protocol.MODE_LOW_LATENCY);
        startForegroundService(i);
        previewOn = false;
    }

    private void stopCast(boolean moveToPhone) {
        startService(new Intent(this, VdDebugService.class).setAction(VdDebugService.ACTION_STOP)
                .putExtra(VdDebugService.EXTRA_MOVE_TO_PHONE, moveToPhone));
        previewOn = false;
    }

    private void tap(int keyCode) {
        VdDebugPipeline p = VdDebugService.pipeline;
        if (p != null) inject.post(() -> p.tapKey(keyCode));
    }

    /** 虚拟屏建好、预览 Surface 也在时，接上预览（只做一次）。 */
    private void ensurePreview() {
        if (previewOn) return;
        VdDebugPipeline p = VdDebugService.pipeline;
        SurfaceHolder h = preview.getHolder();
        if (p == null || p.vdSize() == null || h.getSurface() == null || !h.getSurface().isValid()) return;
        previewOn = true;
        int[] size = p.vdSize();
        // 预览视图是 16:9，和虚拟屏一致；按视图实际像素建镜像
        inject.post(() -> {
            boolean ok = p.source().setPreviewSurface(h.getSurface(), preview.getWidth(), preview.getHeight());
            previewNote = "预览：" + (ok ? "已接上（虚拟屏 " + size[0] + "x" + size[1] + "）" : "不支持（Android 14 以下或系统不允许）");
        });
    }

    /** 预览视图坐标 → 虚拟屏 Surface 坐标，交给虚拟屏源换成逻辑坐标并注入。 */
    private boolean onPreviewTouch(View v, MotionEvent e) {
        VdDebugPipeline p = VdDebugService.pipeline;
        int[] size = p != null ? p.vdSize() : null;
        if (size == null || v.getWidth() <= 0) return false;
        MotionEvent t = MotionEvent.obtain(e);
        Matrix m = new Matrix();
        m.setScale((float) size[0] / v.getWidth(), (float) size[1] / v.getHeight());
        t.transform(m);
        VirtualDisplaySource s = p.source();
        inject.post(() -> {
            s.injectTouch(t);
            t.recycle();
        });
        return true;
    }

    private void updateTexts() {
        shizukuText.setText("Shizuku：" + client.status().hint + "\n" + client.describe());
        VdDebugPipeline p = VdDebugService.pipeline;
        statusText.setText(p != null ? p.describe() + "\n" + previewNote : "未在投屏");
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(l);
        return b;
    }

    /** 横排一行按钮，等宽。 */
    private LinearLayout row(Button... buttons) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        for (Button b : buttons) r.addView(b, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return r;
    }

    private EditText edit(String hint, String value) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setSingleLine(true);
        return e;
    }
}
