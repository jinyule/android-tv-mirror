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
import com.local.mirror.sender.vd.TouchMapper;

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
    private VdCaptureSources previewSource;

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
                previewSource = null;
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                previewSource = null;
                ensurePreview();
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                if (previewSource != null) previewSource.setPreview(VdDebugActivity.this, null, 0, 0);
                previewSource = null;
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
        AddressParser.Result address = AddressParser.parse(host);
        if (!address.ok()) {
            statusText.setText("电视地址格式错误");
            return;
        }
        String label = pkg;
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            label = pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString();
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {}
        MirrorService.startVd(this, Target.of(null, address.host, address.port),
                qualityBox.isChecked() ? Protocol.MODE_QUALITY : Protocol.MODE_LOW_LATENCY,
                new VdUi.App(pkg, label), audioBox.isChecked());
    }

    private void stopCast(boolean moveToPhone) {
        MirrorSession s = MirrorService.session();
        if (s == null || s.vd() == null) return;
        if (moveToPhone) s.moveVdToPhone();
        else s.stopByUser("调试页停止");
    }

    private VdCaptureSources source() {
        MirrorSession s = MirrorService.session();
        return s == null ? null : s.vd();
    }

    private void tap(int keyCode) {
        VdCaptureSources source = source();
        if (source != null) source.key(keyCode);
    }

    private void ensurePreview() {
        VdCaptureSources source = source();
        if (source == previewSource) return;
        SurfaceHolder h = preview.getHolder();
        if (source == null || h.getSurface() == null || !h.getSurface().isValid()) return;
        previewSource = source;
        source.setPreview(this, h.getSurface(), preview.getWidth(), preview.getHeight());
    }

    private boolean onPreviewTouch(View v, MotionEvent event) {
        VdCaptureSources source = source();
        TouchMapper mapper = source == null ? null : source.snapshot().touch;
        if (mapper == null || v.getWidth() <= 0 || v.getHeight() <= 0) return false;
        MotionEvent touch = MotionEvent.obtain(event);
        Matrix matrix = new Matrix();
        matrix.setScale((float) mapper.surfaceW / v.getWidth(), (float) mapper.surfaceH / v.getHeight());
        touch.transform(matrix);
        inject.post(() -> {
            try {
                source.touch(touch);
            } finally {
                touch.recycle();
            }
        });
        return true;
    }

    private void updateTexts() {
        shizukuText.setText("Shizuku：" + client.status().hint + "\n" + client.describe());
        MirrorSession session = MirrorService.session();
        VdCaptureSources source = session == null ? null : session.vd();
        if (source == null) {
            statusText.setText("未在投屏");
            return;
        }
        MirrorSession.Stats stats = session.stats();
        String video = stats == null ? session.phase().name()
                : stats.size + " @ " + stats.fps + " fps，目标码率 " + stats.targetBps / 1000 + " kbps";
        inject.post(() -> {
            VdUi.Live live = source.snapshot();
            String text = source.describe() + "\n" + video + "\n预览：" + live.mask();
            main.post(() -> { if (!isDestroyed() && source == source()) statusText.setText(text); });
        });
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
