package com.local.mirror.sender;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.local.mirror.proto.Protocol;

import java.util.ArrayList;
import java.util.List;

/**
 * 主界面：设备列表（UDP 发现 + 手动输入 + 最近使用）、模式切换、开始/停止、连接状态与统计。
 *
 * <p>便于 adb 自动化（<b>只在 debug 构建里生效</b>，release 构建忽略这些 extra，见 {@link TestExtras}）：{@code am start -n com.local.mirror.sender/.MainActivity --es host 192.168.6.238
 * --es mode low_latency --ez autostart true}；投屏中再次带 {@code --es mode quality} 启动即切换模式，
 * 带 {@code --ez stop true} 即停止，带 {@code --es res 720|1080} 选清晰度，带 {@code --es fit contain|cover|stretch} 选画面填充，带 {@code --ez autocrop false|true}
 * 切换"自动裁掉黑边"（都和界面选项同步、持久保存）。
 */
public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 1;
    private static final int REQ_CAPTURE = 2;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private RadioGroup modeGroup;
    private RadioButton lowLatencyButton;
    private RadioButton qualityButton;
    private CheckBox autoCropBox;
    private RadioButton fitContainButton;
    private RadioButton fitCoverButton;
    private RadioButton fitStretchButton;
    private boolean updatingFit;
    private RadioButton res1080Button;
    private RadioButton res720Button;
    private EditText addressInput;
    private Button startStopButton;
    private Button discoverButton;
    private LinearLayout foundList;
    private LinearLayout historyList;
    private boolean updatingMode;

    /** 等待授权的目标。授权对话框期间本 Activity 可能被系统回收重建，所以要存进 onSaveInstanceState。 */
    private static final String STATE_PENDING_HOST = "pendingHost";
    private static final String STATE_PENDING_PORT = "pendingPort";
    private static final String STATE_PENDING_NAME = "pendingName";
    private String pendingHost;
    private int pendingPort;
    private String pendingName;

    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FileLog.init(this);
        buildUi();
        refreshHistory();
        if (savedInstanceState != null) {
            pendingHost = savedInstanceState.getString(STATE_PENDING_HOST);
            pendingPort = savedInstanceState.getInt(STATE_PENDING_PORT);
            pendingName = savedInstanceState.getString(STATE_PENDING_NAME);
        } else {
            // 重建时不再处理启动 Intent：系统保留的是原始 Intent（removeExtra 只改了内存里的副本），
            // 否则 autostart 会在授权对话框还没回来时再发起一次授权
            handleIntent(getIntent());
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(STATE_PENDING_HOST, pendingHost);
        out.putInt(STATE_PENDING_PORT, pendingPort);
        out.putString(STATE_PENDING_NAME, pendingName);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresher);
    }

    // ---------------- 界面 ----------------

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private TextView label(String text, int sizeSp, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(sizeSp);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(12), 0, dp(4));
        return tv;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root);
        // Android 15+ 强制全面屏（edge-to-edge），要自己让开状态栏/导航栏/输入法。这些 API 从 Android 11（API 30）才有；
        // minSdk 是 29，Android 10 上窗口本来就不是全面屏，不需要也不能调用（否则 NoSuchMethodError 崩溃，lint NewApi）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            scroll.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsets.CONSUMED;
            });
        }

        root.addView(label("镜投：把手机画面投到电视", 20, true));

        statusView = new TextView(this);
        statusView.setTypeface(Typeface.MONOSPACE);
        statusView.setTextSize(13);
        statusView.setPadding(dp(8), dp(8), dp(8), dp(8));
        statusView.setBackgroundColor(0x11000000);
        root.addView(statusView);

        root.addView(label("模式", 16, true));
        modeGroup = new RadioGroup(this);
        modeGroup.setOrientation(RadioGroup.HORIZONTAL);
        lowLatencyButton = new RadioButton(this);
        lowLatencyButton.setText("低延迟（演示/游戏）");
        lowLatencyButton.setId(View.generateViewId());
        qualityButton = new RadioButton(this);
        qualityButton.setText("高画质（看剧）");
        qualityButton.setId(View.generateViewId());
        modeGroup.addView(lowLatencyButton);
        modeGroup.addView(qualityButton);
        String mode = DeviceHistory.loadMode(this, Protocol.MODE_LOW_LATENCY);
        (Protocol.MODE_QUALITY.equals(mode) ? qualityButton : lowLatencyButton).setChecked(true);
        modeGroup.setOnCheckedChangeListener((g, id) -> {
            if (updatingMode) return;
            String m = selectedMode();
            DeviceHistory.saveMode(this, m);
            MirrorService.setMode(m);
        });
        root.addView(modeGroup);

        root.addView(label("清晰度", 16, true));
        RadioGroup resGroup = new RadioGroup(this);
        resGroup.setOrientation(RadioGroup.HORIZONTAL);
        res1080Button = new RadioButton(this);
        res1080Button.setText("1080p");
        res1080Button.setId(View.generateViewId());
        res720Button = new RadioButton(this);
        res720Button.setText("720p（更省电，手机更凉）");
        res720Button.setId(View.generateViewId());
        resGroup.addView(res1080Button);
        resGroup.addView(res720Button);
        (DeviceHistory.loadResolution(this) == 720 ? res720Button : res1080Button).setChecked(true);
        resGroup.setOnCheckedChangeListener((g, id) -> {
            int res = res720Button.isChecked() ? 720 : 1080;
            DeviceHistory.saveResolution(this, res);
            MirrorService.setResolution(res);
        });
        root.addView(resGroup);

        root.addView(label("画面填充（横屏内容不是 16:9 时）", 16, true));
        RadioGroup fitGroup = new RadioGroup(this);
        fitGroup.setOrientation(RadioGroup.HORIZONTAL);
        fitContainButton = radio("完整显示");
        fitCoverButton = radio("放大铺满");
        fitStretchButton = radio("拉伸铺满");
        fitGroup.addView(fitContainButton);
        fitGroup.addView(fitCoverButton);
        fitGroup.addView(fitStretchButton);
        fitButton(DeviceHistory.loadFit(this)).setChecked(true);
        fitGroup.setOnCheckedChangeListener((g, id) -> {
            if (updatingFit) return;
            String f = selectedFit();
            DeviceHistory.saveFit(this, f);
            MirrorService.setFit(f);
        });
        root.addView(fitGroup);

        autoCropBox = new CheckBox(this);
        autoCropBox.setText("自动裁掉黑边（横屏看视频时让画面铺满电视）");
        autoCropBox.setChecked(DeviceHistory.loadAutoCrop(this));
        autoCropBox.setOnCheckedChangeListener((b, on) -> {
            DeviceHistory.saveAutoCrop(this, on);
            MirrorService.setAutoCrop(on);
        });
        root.addView(autoCropBox);

        root.addView(label("电视地址", 16, true));
        addressInput = new EditText(this);
        addressInput.setHint("例如 192.168.1.11 或 192.168.1.11:27183");
        addressInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        addressInput.setSingleLine(true);
        List<DeviceHistory.Entry> hist = DeviceHistory.load(this);
        if (!hist.isEmpty()) addressInput.setText(hist.get(0).address());
        root.addView(addressInput);

        startStopButton = new Button(this);
        startStopButton.setText("开始投屏");
        startStopButton.setOnClickListener(v -> {
            if (isRunning()) {
                MirrorService.stop(this);
            } else {
                startFromInput();
            }
        });
        root.addView(startStopButton);

        LinearLayout discRow = new LinearLayout(this);
        discRow.setOrientation(LinearLayout.HORIZONTAL);
        discRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView discLabel = label("附近的电视（同网段）", 16, true);
        discRow.addView(discLabel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        discoverButton = new Button(this);
        discoverButton.setText("搜索");
        discoverButton.setOnClickListener(v -> discover());
        discRow.addView(discoverButton);
        root.addView(discRow);
        foundList = new LinearLayout(this);
        foundList.setOrientation(LinearLayout.VERTICAL);
        root.addView(foundList);

        root.addView(label("最近使用", 16, true));
        historyList = new LinearLayout(this);
        historyList.setOrientation(LinearLayout.VERTICAL);
        root.addView(historyList);

        TextView tip = new TextView(this);
        tip.setText("提示：手机和电视不在同一网段时搜索不到，请手动输入电视 IP。"
                + "受保护的画面（如部分视频 App）投出去是黑屏，禁止被录音的应用没有声音。");
        tip.setTextSize(12);
        tip.setPadding(0, dp(16), 0, 0);
        root.addView(tip);

        setContentView(scroll);
    }

    private Button deviceButton(String text, String name, String host, int port) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setOnClickListener(v -> {
            addressInput.setText(host + ":" + port);
            if (!isRunning()) requestStart(name, host, port);
        });
        return b;
    }

    private void refreshHistory() {
        historyList.removeAllViews();
        List<DeviceHistory.Entry> list = DeviceHistory.load(this);
        if (list.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText("（暂无）");
            historyList.addView(tv);
            return;
        }
        for (DeviceHistory.Entry e : list) {
            String text = e.name.equals(e.host) ? e.address() : e.name + "  " + e.address();
            historyList.addView(deviceButton(text, e.name, e.host, e.port));
        }
    }

    private void discover() {
        discoverButton.setEnabled(false);
        discoverButton.setText("搜索中…");
        foundList.removeAllViews();
        new Thread(() -> {
            List<DeviceDiscovery.Found> found = DeviceDiscovery.discover(getApplicationContext(), 1500);
            runOnUiThread(() -> {
                discoverButton.setEnabled(true);
                discoverButton.setText("搜索");
                foundList.removeAllViews();
                if (found.isEmpty()) {
                    TextView tv = new TextView(this);
                    tv.setText("没有找到（不同网段请手动输入 IP）");
                    foundList.addView(tv);
                }
                for (DeviceDiscovery.Found f : found) {
                    foundList.addView(deviceButton(f.name + "  " + f.host + ":" + f.port, f.name, f.host, f.port));
                }
            });
        }, "镜投-发现").start();
    }

    private RadioButton radio(String text) {
        RadioButton b = new RadioButton(this);
        b.setText(text);
        b.setId(View.generateViewId());
        return b;
    }

    private RadioButton fitButton(String fit) {
        if (Protocol.FIT_COVER.equals(fit)) return fitCoverButton;
        if (Protocol.FIT_STRETCH.equals(fit)) return fitStretchButton;
        return fitContainButton;
    }

    private String selectedFit() {
        if (fitCoverButton.isChecked()) return Protocol.FIT_COVER;
        if (fitStretchButton.isChecked()) return Protocol.FIT_STRETCH;
        return Protocol.FIT_CONTAIN;
    }

    private String selectedMode() {
        return qualityButton.isChecked() ? Protocol.MODE_QUALITY : Protocol.MODE_LOW_LATENCY;
    }

    private static boolean isRunning() {
        MirrorSession s = MirrorService.session();
        return s != null && s.state() != MirrorSession.State.STOPPED;
    }

    private void refreshStatus() {
        MirrorSession s = MirrorService.session();
        boolean running = s != null && s.state() != MirrorSession.State.STOPPED;
        if (running) {
            statusView.setText(s.statusText());
            String m = s.mode();
            boolean q = Protocol.MODE_QUALITY.equals(m);
            if (q != qualityButton.isChecked()) {
                // 电视端切换了模式，同步界面
                updatingMode = true;
                (q ? qualityButton : lowLatencyButton).setChecked(true);
                updatingMode = false;
                DeviceHistory.saveMode(this, m);
            }
            String f = s.fit();
            if (!f.equals(selectedFit())) {
                // 电视端（遥控器左右键）改了画面填充方式，同步界面
                updatingFit = true;
                fitButton(f).setChecked(true);
                updatingFit = false;
            }
        } else {
            String reason = MirrorService.lastEndReason();
            statusView.setText(reason == null ? "未投屏" : "未投屏（上次：" + reason + "）");
        }
        startStopButton.setText(running ? "停止投屏" : "开始投屏");
    }

    // ---------------- 启动流程 ----------------

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        // 本页是导出的启动页：联调用的 extra 只在 debug 构建里处理，防止其他应用停止投屏或拉起授权流程
        if (!TestExtras.enabled(getApplicationInfo().flags)) return;
        if (intent.getBooleanExtra("stop", false)) {
            MirrorService.stop(this);
            return;
        }
        String mode = intent.getStringExtra("mode");
        if (mode != null && (mode.equals(Protocol.MODE_LOW_LATENCY) || mode.equals(Protocol.MODE_QUALITY))) {
            updatingMode = true;
            (Protocol.MODE_QUALITY.equals(mode) ? qualityButton : lowLatencyButton).setChecked(true);
            updatingMode = false;
            DeviceHistory.saveMode(this, mode);
            MirrorService.setMode(mode);
        }
        String fit = intent.getStringExtra("fit");
        if (DeviceHistory.isFit(fit)) {
            // adb 测试用：--es fit contain|cover|stretch（与界面选项同步）
            fitButton(fit).setChecked(true);
            intent.removeExtra("fit");
        }
        String res = intent.getStringExtra("res");
        if ("720".equals(res) || "1080".equals(res)) {
            // adb 测试用：--es res 720|1080（与界面选项同步）
            ("720".equals(res) ? res720Button : res1080Button).setChecked(true);
            intent.removeExtra("res");
        }
        if (intent.hasExtra("autocrop")) {
            // adb 测试用：--ez autocrop true|false（与界面开关同步）
            autoCropBox.setChecked(intent.getBooleanExtra("autocrop", true));
            intent.removeExtra("autocrop");
        }
        String host = intent.getStringExtra("host");
        if (host != null) addressInput.setText(host);
        if (intent.getBooleanExtra("autostart", false) && !isRunning()) {
            intent.removeExtra("autostart");
            startFromInput();
        }
    }

    private void startFromInput() {
        String text = addressInput.getText().toString().trim();
        if (text.isEmpty()) {
            Toast.makeText(this, "请输入电视的 IP 地址", Toast.LENGTH_SHORT).show();
            return;
        }
        String host = text;
        int port = Protocol.DEFAULT_PORT;
        int colon = text.lastIndexOf(':');
        if (colon > 0 && text.indexOf(':') == colon) {
            host = text.substring(0, colon).trim();
            try {
                port = Integer.parseInt(text.substring(colon + 1).trim());
            } catch (NumberFormatException e) {
                Toast.makeText(this, "端口格式不对", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        if (host.isEmpty() || port <= 0 || port > 65535) {
            Toast.makeText(this, "地址格式不对", Toast.LENGTH_SHORT).show();
            return;
        }
        requestStart(null, host, port);
    }

    private void requestStart(String name, String host, int port) {
        pendingName = name;
        pendingHost = host;
        pendingPort = port;
        List<String> perms = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!perms.isEmpty()) {
            requestPermissions(perms.toArray(new String[0]), REQ_PERMISSIONS);
        } else {
            requestCapture();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSIONS) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "没有录音权限：只投画面，不投声音", Toast.LENGTH_LONG).show();
        }
        requestCapture();
    }

    private void requestCapture() {
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        Intent i;
        if (Build.VERSION.SDK_INT >= 34) {
            // 只允许整屏采集（单应用采集的尺寸会随应用窗口变化，这里不支持）
            i = mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay());
        } else {
            i = mpm.createScreenCaptureIntent();
        }
        startActivityForResult(i, REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "没有获得屏幕采集授权", Toast.LENGTH_SHORT).show();
            return;
        }
        if (pendingHost == null) {
            // 兜底：目标丢失（不应发生，pending 已存进 onSaveInstanceState）
            Toast.makeText(this, "投屏目标丢失，请重新点一次开始投屏", Toast.LENGTH_LONG).show();
            return;
        }
        DeviceHistory.remember(this, pendingName, pendingHost, pendingPort);
        refreshHistory();
        MirrorService.start(this, pendingHost, pendingPort, selectedMode(), resultCode, data);
    }
}
