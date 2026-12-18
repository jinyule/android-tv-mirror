package com.local.mirror.sender;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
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
 * 主界面（第 1 轮：行为接线，外观沿用旧版，第 2 轮按方案 2 影院暗场换肤）。所有状态文字来自 {@link SessionUi}。
 * <ul>
 *   <li>A19：点电视只选中，主按钮「开始投屏 · 电视名」；没手动选时默认选中上次用过的。</li>
 *   <li>A21：回前台自动搜（10 秒节流），「重新搜索」不节流；广播 + 单播历史地址。</li>
 *   <li>A22 / A23：「找不到？输入电视地址」面板，就地报错。</li>
 *   <li>A20：投屏中列表收起成「换一台电视」，点另一台确认后切换；切换中有「取消切换」。</li>
 *   <li>A25–A27：自己停止只弹轻提示；其他结束留结果卡（被拒倒数、编码出错用 720p 重试）。</li>
 *   <li>A28：没有声音时常驻「去开启」，授权后回到这里本次中途接上声音。</li>
 * </ul>
 *
 * <p>便于 adb 自动化（<b>只在 debug 构建里生效</b>，release 构建忽略这些 extra，见 {@link TestExtras}）：{@code am start -n com.local.mirror.sender/.MainActivity --es host 192.168.6.238
 * --es mode low_latency --ez autostart true}；投屏中再次带 {@code --es mode quality} 启动即切换模式，
 * 带 {@code --ez stop true} 即停止，带 {@code --es res 720|1080} 选清晰度，带 {@code --es fit contain|cover|stretch} 选画面填充，带 {@code --ez autocrop false|true}
 * 切换"自动裁掉黑边"（都和界面选项同步、持久保存）；投屏中带 {@code --es switch 地址} 切换到另一台电视（A20，不弹确认）。
 */
public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 1;
    private static final int REQ_CAPTURE = 2;
    private static final int REQ_AUDIO = 3;
    /** A21：回前台自动搜索的节流。 */
    private static final long AUTO_DISCOVER_THROTTLE_MS = 10_000;
    private static final int DISCOVER_WINDOW_MS = 1500;

    // ---- 进程内保持的状态（Activity 重建不丢） ----
    /**
     * A19：用户手动选中的电视，保持到进程结束或下一次投屏开始。存整项而不只是 key（检视 m8）：
     * 它这次没应答也留在列表里（标「没找到」），不会悄悄换回历史第一条。
     */
    private static TvList.Item manualItem;
    /** adb 的 host extra 选中的、不在列表里的地址。 */
    private static Target extraTarget;
    private static List<DeviceDiscovery.Found> lastFound = new ArrayList<>();
    /** 本进程里至少完成过一次搜索（之前显示「正在找…」而不是「没找到」）。 */
    private static boolean searchedOnce;
    private static boolean discovering;
    private static int discoveryGen;
    private static long lastDiscoverStartMs = -AUTO_DISCOVER_THROTTLE_MS;
    private static boolean noNetwork;
    /** 轻提示看到哪了：放在进程级，Activity 重建不重放（检视 m6）。 */
    private static MirrorSession seenNoticeSession;
    private static int seenNoticeSeq;
    /** 轻提示只显示产生后这么久以内的（检视 m6）。 */
    private static final long NOTICE_MAX_AGE_MS = 5_000;
    /** A28 b：上一次在 App 内申请录音权限的时刻（检视 m10）。 */
    private long audioRequestAtMs;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private LinearLayout resultBox;
    private TextView resultText;
    private Button resultAction;
    private LinearLayout audioRow;
    private RadioButton lowLatencyButton;
    private RadioButton qualityButton;
    private CheckBox autoCropBox;
    private RadioButton fitContainButton;
    private RadioButton fitCoverButton;
    private RadioButton fitStretchButton;
    private boolean updatingFit;
    private RadioButton res1080Button;
    private RadioButton res720Button;
    private Button primaryButton;
    private Button secondaryStopButton;
    private TextView listTitle;
    private Button discoverButton;
    private TextView netHint;
    private LinearLayout deviceList;
    private boolean updatingMode;
    /** A20.1：投屏中「换一台电视」是否展开。 */
    private boolean expanded;
    private String renderedListKey;
    private EndReason seenEnd;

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
            // 检视 m11：「没有连接网络」时网络回来了（快捷面板开 Wi-Fi 不触发 onResume）→ 自动搜一次
            if (noNetwork && !discovering && DeviceDiscovery.hasNetwork(MainActivity.this)) discover();
            refreshStatus();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FileLog.init(this);
        seenEnd = MirrorService.lastEnd();
        buildUi();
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
        // A21：距离上一次开始搜索超过 10 秒就自动搜一次（授权 / 权限对话框、通知栏回来都会触发 onResume）
        if (SystemClock.elapsedRealtime() - lastDiscoverStartMs > AUTO_DISCOVER_THROTTLE_MS) discover();
        // A28 c：从设置 / 权限对话框回来，已授权录音 → 本次中途接上声音（只试一次，由会话判定）
        maybeEnableAudio();
        renderedListKey = null;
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

        // A25–A27 结果卡
        resultBox = new LinearLayout(this);
        resultBox.setOrientation(LinearLayout.VERTICAL);
        resultBox.setPadding(dp(8), dp(8), dp(8), dp(8));
        resultBox.setBackgroundColor(0x22FF8800);
        resultText = new TextView(this);
        resultBox.addView(resultText);
        LinearLayout resultButtons = new LinearLayout(this);
        resultButtons.setOrientation(LinearLayout.HORIZONTAL);
        resultAction = new Button(this);
        resultAction.setAllCaps(false);
        resultAction.setOnClickListener(v -> onResultAction());
        resultButtons.addView(resultAction);
        Button resultClose = new Button(this);
        resultClose.setText("知道了");
        resultClose.setOnClickListener(v -> {
            MirrorService.dismissLastEnd();
            refreshStatus();
        });
        resultButtons.addView(resultClose);
        resultBox.addView(resultButtons);
        resultBox.setVisibility(View.GONE);
        root.addView(resultBox);

        // A28 b：没有声音 · 去开启
        audioRow = new LinearLayout(this);
        audioRow.setOrientation(LinearLayout.HORIZONTAL);
        audioRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView audioText = new TextView(this);
        audioText.setText("没有声音（没有录音权限）");
        audioRow.addView(audioText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        Button audioFix = new Button(this);
        audioFix.setText("去开启");
        audioFix.setOnClickListener(v -> fixAudioPermission());
        audioRow.addView(audioFix);
        audioRow.setVisibility(View.GONE);
        root.addView(audioRow);

        primaryButton = new Button(this);
        primaryButton.setAllCaps(false);
        primaryButton.setOnClickListener(v -> onPrimary());
        root.addView(primaryButton);
        secondaryStopButton = new Button(this);
        secondaryStopButton.setText("停止投屏");
        secondaryStopButton.setOnClickListener(v -> MirrorService.stop(this));
        secondaryStopButton.setVisibility(View.GONE);
        root.addView(secondaryStopButton);

        root.addView(label("模式", 16, true));
        RadioGroup modeGroup = new RadioGroup(this);
        modeGroup.setOrientation(RadioGroup.HORIZONTAL);
        lowLatencyButton = radio("低延迟（演示/游戏）");
        qualityButton = radio("高画质（看剧）");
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
        res1080Button = radio("1080p");
        res720Button = radio("720p（更省电，手机更凉）");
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

        LinearLayout listRow = new LinearLayout(this);
        listRow.setOrientation(LinearLayout.HORIZONTAL);
        listRow.setGravity(Gravity.CENTER_VERTICAL);
        listTitle = label("电视", 16, true);
        listTitle.setOnClickListener(v -> {
            if (isRunning()) {
                expanded = !expanded;
                renderedListKey = null;
                refreshStatus();
            }
        });
        listRow.addView(listTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        discoverButton = new Button(this);
        discoverButton.setOnClickListener(v -> discover());
        listRow.addView(discoverButton);
        root.addView(listRow);
        netHint = new TextView(this);
        netHint.setText("没有连接网络");
        netHint.setVisibility(View.GONE);
        root.addView(netHint);
        deviceList = new LinearLayout(this);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        root.addView(deviceList);

        Button manual = new Button(this);
        manual.setAllCaps(false);
        manual.setText("找不到？输入电视地址");
        manual.setOnClickListener(v -> showAddressPanel());
        root.addView(manual);

        TextView tip = new TextView(this);
        tip.setText("提示：锁屏会停止投屏。受保护的画面（如部分视频 App）投出去是黑屏，禁止被录音的应用没有声音。");
        tip.setTextSize(12);
        tip.setPadding(0, dp(16), 0, 0);
        root.addView(tip);

        setContentView(scroll);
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

    private static SessionStatus runningStatus() {
        MirrorSession s = MirrorService.session();
        if (s == null) return null;
        SessionStatus st = s.status();
        return st.running() ? st : null;
    }

    private static boolean isRunning() {
        return runningStatus() != null;
    }

    // ---------------- 电视列表（A19 / A20 / A21） ----------------

    private List<TvList.Item> items() {
        List<TvList.Item> list = TvList.merge(DeviceHistory.load(this), lastFound);
        if (extraTarget != null && !TvList.contains(list, extraTarget.key())) {
            list.add(new TvList.Item(extraTarget, null, false, false));
        }
        TvList.Item m = TvList.keepManual(list, manualItem);
        if (m != null) manualItem = m;
        return list;
    }

    private TvList.Item selected(List<TvList.Item> list) {
        return TvList.select(list, manualItem == null ? null : manualItem.key());
    }

    /** A20.5：地址相同，或双方都有 tvId 且相同，都算「就是当前电视」。 */
    private static boolean isCurrentTv(Target t, String tvId, SessionStatus st) {
        if (t.sameAddress(st.target)) return true;
        MirrorSession s = MirrorService.session();
        String cur = s == null ? null : s.targetTvId();
        return tvId != null && tvId.equals(cur);
    }

    private String presence(TvList.Item it) {
        if (it.found) return "";
        if (discovering && !searchedOnce) return "  · 正在找…";
        if (!searchedOnce) return "";
        return "  · 没找到，可能没开机或不在同一网络";
    }

    private void renderList(SessionStatus st) {
        List<TvList.Item> list = items();
        TvList.Item sel = st == null ? selected(list) : null;
        StringBuilder key = new StringBuilder();
        key.append(st == null ? "idle" : "run:" + st.target.key() + ":" + (st.switching != null ? st.switching.to.key() + st.onlyCandidateLeft() : ""))
                .append(expanded).append(discovering).append(searchedOnce).append(sel == null ? "" : sel.key());
        for (TvList.Item it : list) key.append('|').append(it.key()).append(it.target.name).append(it.found);
        String k = key.toString();
        if (k.equals(renderedListKey)) return;
        renderedListKey = k;
        deviceList.removeAllViews();
        if (st != null) {
            // A20.1：投屏中列表收起成一行「换一台电视」，点开展开
            listTitle.setText(expanded ? "换一台电视（收起）" : "换一台电视（点开）");
            if (!expanded) return;
        } else {
            listTitle.setText("电视");
        }
        if (list.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText(discovering ? "正在找…" : "（没有找到电视，可以输入电视地址）");
            deviceList.addView(tv);
            return;
        }
        for (TvList.Item it : list) {
            Button b = new Button(this);
            b.setAllCaps(false);
            b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            String addr = it.target.nameIsAddress() ? "" : "  " + it.target.address();
            String text = it.target.name + addr + presence(it);
            if (st != null) {
                boolean isCurrent = isCurrentTv(it.target, it.tvId, st);
                boolean isCandidate = st.switching != null && it.target.sameAddress(st.switching.to);
                if (isCurrent && st.onlyCandidateLeft()) {
                    // 检视 m7：只剩候选时旧电视已经断开，不再标「正在投」
                    text = "○ " + text + "  · 已断开";
                    b.setEnabled(false);
                } else if (isCurrent) {
                    text = "● " + text + "  · 正在投";
                    b.setEnabled(false);
                } else if (isCandidate) {
                    text = "→ " + text + "  · 正在切换";
                    b.setEnabled(false);
                } else {
                    b.setOnClickListener(v -> confirmSwitch(it.target));
                }
            } else {
                if (sel != null && sel.key().equals(it.key())) text = "● " + text + "  · 已选中";
                b.setOnClickListener(v -> {
                    // A19：点电视只选中，不直接开始
                    manualItem = it;
                    renderedListKey = null;
                    refreshStatus();
                });
            }
            b.setText(text);
            deviceList.addView(b);
        }
    }

    /** A21：同一时刻最多一个搜索；代次号丢弃过期结果；开始时不清空上一次的结果。 */
    private void discover() {
        if (discovering) return;
        if (!DeviceDiscovery.hasNetwork(this)) {
            // 检视 m11：没网时不占 10 秒节流；网络回来时由 refresher 自动再搜
            noNetwork = true;
            refreshStatus();
            return;
        }
        lastDiscoverStartMs = SystemClock.elapsedRealtime();
        noNetwork = false;
        discovering = true;
        final int gen = ++discoveryGen;
        List<String> hosts = new ArrayList<>();
        for (DeviceHistory.Entry e : DeviceHistory.load(this)) {
            if (!hosts.contains(e.host)) hosts.add(e.host);
        }
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            List<DeviceDiscovery.Found> found = DeviceDiscovery.discover(app, DISCOVER_WINDOW_MS, hosts);
            // A19 tvId 规则：带 tvId 的应答更新历史（换了 IP 的电视地址跟着走）
            for (DeviceDiscovery.Found f : found) {
                if (f.tvId != null) DeviceHistory.onDiscovered(app, f.host, f.tvId, f.name);
            }
            handler.post(() -> {
                if (gen != discoveryGen) return;
                discovering = false;
                searchedOnce = true;
                lastFound = found;
                renderedListKey = null;
                if (!isFinishing() && !isDestroyed()) refreshStatus();
            });
        }, "镜投-发现").start();
        refreshStatus();
    }

    // ---------------- 状态刷新 ----------------

    private void refreshStatus() {
        MirrorSession s = MirrorService.session();
        SessionStatus st = runningStatus();
        showNotices(s);
        if (st != null) {
            String stats = s.statsText();
            SessionUi.Screen scr = SessionUi.sessionScreen(st, System.currentTimeMillis());
            statusView.setText(scr.eyebrow + "\n" + scr.title + (scr.sub == null ? "" : "\n" + scr.sub) + (stats.isEmpty() ? "" : "\n" + stats));
            boolean q = Protocol.MODE_QUALITY.equals(st.mode);
            if (q != qualityButton.isChecked()) {
                // 电视端 / 通知切换了模式，同步界面
                updatingMode = true;
                (q ? qualityButton : lowLatencyButton).setChecked(true);
                updatingMode = false;
                DeviceHistory.saveMode(this, st.mode);
            }
            if (!st.fit.equals(selectedFit())) {
                // 电视端（遥控器左右键）改了画面填充方式，同步界面
                updatingFit = true;
                fitButton(st.fit).setChecked(true);
                updatingFit = false;
            }
            primaryButton.setText(SessionUi.sessionDock(st).label);
            primaryButton.setEnabled(true);
            secondaryStopButton.setVisibility(st.switching != null && !st.onlyCandidateLeft() ? View.VISIBLE : View.GONE);
            audioRow.setVisibility(st.audio == SessionStatus.Audio.NO_PERMISSION && !s.audioRetryTried()
                    ? View.VISIBLE : View.GONE);
            resultBox.setVisibility(View.GONE);
        } else {
            statusView.setText("");
            TvList.Item sel = selected(items());
            primaryButton.setText(sel == null ? Copy.P_CTA_START : Copy.P_CTA_START + " · " + sel.target.name);
            primaryButton.setEnabled(sel != null);
            secondaryStopButton.setVisibility(View.GONE);
            audioRow.setVisibility(View.GONE);
            expanded = false;
            showResultCard();
        }
        discoverButton.setText(discovering ? "正在搜索…" : "重新搜索");
        discoverButton.setEnabled(!discovering);
        netHint.setVisibility(noNetwork ? View.VISIBLE : View.GONE);
        renderList(st);
    }

    /** 轻提示：A20 切换结果、A28 c 声音（会话里的 Notice），A25 自己停止。 */
    private void showNotices(MirrorSession s) {
        if (s != null) {
            if (s != seenNoticeSession) {
                seenNoticeSession = s;
                seenNoticeSeq = 0;
            }
            // 检视 m6：按序号逐条显示（两次轮询之间的多条不漏），只显示近 5 秒内的（回到前台不重放很早的提示）
            for (MirrorSession.Notice n : s.notices(seenNoticeSeq, NOTICE_MAX_AGE_MS)) {
                Toast.makeText(this, n.text, Toast.LENGTH_LONG).show();
            }
            seenNoticeSeq = Math.max(seenNoticeSeq, s.lastNoticeSeq());
        }
        EndReason end = MirrorService.lastEnd();
        if (end != null && end != seenEnd) {
            seenEnd = end;
            if (end.byLocalUser()) Toast.makeText(this, SessionUi.localStopSnack(end), Toast.LENGTH_LONG).show();
        }
    }

    private void showResultCard() {
        EndReason end = MirrorService.lastEnd();
        SessionUi.Card card = MirrorService.lastEndDismissed() ? null
                : SessionUi.resultCard(end, DeviceHistory.loadResolution(this), SystemClock.elapsedRealtime());
        if (card == null) {
            resultBox.setVisibility(View.GONE);
            return;
        }
        String text = card.title + "\n" + card.body + (card.extra == null ? "" : "\n" + card.extra);
        resultText.setText(text);
        String label = card.buttons.isEmpty() ? null : card.buttons.get(0).label;
        resultAction.setVisibility(label == null || end.target == null ? View.GONE : View.VISIBLE);
        if (label != null) resultAction.setText(label);
        resultBox.setVisibility(View.VISIBLE);
    }

    /** A27：用 720p 重试 / 再试一次（新的一次投屏，会弹系统录屏授权）。 */
    private void onResultAction() {
        EndReason end = MirrorService.lastEnd();
        SessionUi.Card card = SessionUi.resultCard(end, DeviceHistory.loadResolution(this), SystemClock.elapsedRealtime());
        if (card == null || end.target == null) return;
        if (card.firstAction() == SessionUi.CardAction.RETRY_720) {
            res720Button.setChecked(true); // 监听器保存 720
            DeviceHistory.saveResolution(this, 720);
        }
        requestStart(end.target);
    }

    private void onPrimary() {
        SessionStatus st = runningStatus();
        if (st != null) {
            if (st.switching != null && !st.onlyCandidateLeft()) {
                MirrorService.cancelSwitch();
            } else if (st.switching != null) {
                MirrorService.cancelSwitch(); // 只剩候选：= 停止投屏（n4）
            } else {
                MirrorService.stop(this);
            }
            return;
        }
        TvList.Item sel = selected(items());
        if (sel != null) requestStart(sel.target);
    }

    /** A20.1：投屏中点另一台 → 确认后切换（首次连接中则改为投到它）。 */
    private void confirmSwitch(Target to) {
        SessionStatus st = runningStatus();
        if (st == null) {
            requestStart(to);
            return;
        }
        if (isCurrentTv(to, null, st)) return;
        new AlertDialog.Builder(this)
                .setMessage(SessionUi.ask(st, to).title)
                .setPositiveButton(st.firstConnection() ? "改投" : "切换", (d, w) -> {
                    MirrorService.switchTo(to);
                    expanded = false;
                    renderedListKey = null;
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** A22：手填地址面板，就地红字报错；提交即开始（投屏中走 A20 切换确认）。 */
    private void showAddressPanel() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        EditText input = new EditText(this);
        input.setHint("例如 192.168.1.11 或 192.168.1.11:27183");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_GO);
        input.setText(DeviceHistory.loadManualAddress(this));
        input.setSelection(input.getText().length());
        box.addView(input);
        TextView error = new TextView(this);
        error.setTextColor(0xFFD32F2F);
        error.setVisibility(View.GONE);
        box.addView(error);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("输入电视地址")
                .setView(box)
                .setPositiveButton("连接", null)
                .setNegativeButton("取消", null)
                .create();
        Runnable submit = () -> {
            AddressParser.Result r = AddressParser.parse(input.getText().toString());
            if (!r.ok()) {
                error.setText(r.error);
                error.setVisibility(View.VISIBLE);
                return;
            }
            DeviceHistory.saveManualAddress(this, r.normalized);
            dialog.dismiss();
            Target t = Target.of(null, r.host, r.port);
            if (isRunning()) {
                confirmSwitch(t);
            } else {
                requestStart(t);
            }
        };
        input.setOnEditorActionListener((v, actionId, ev) -> {
            submit.run();
            return true;
        });
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> submit.run()));
        dialog.show();
    }

    // ---------------- 声音（A28） ----------------

    private void maybeEnableAudio() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            SessionStatus st = runningStatus();
            if (st != null && st.audio == SessionStatus.Audio.NO_PERMISSION) MirrorService.enableAudio();
        }
    }

    /** A28 b「去开启」：系统还允许弹权限对话框就在 App 内弹，否则跳应用详情设置页。 */
    private void fixAudioPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            MirrorService.enableAudio();
            return;
        }
        if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                || !DeviceHistory.audioPermissionAsked(this)) {
            DeviceHistory.setAudioPermissionAsked(this);
            audioRequestAtMs = SystemClock.elapsedRealtime();
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
            return;
        }
        openAppSettings();
    }

    private void openAppSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "请在系统设置里给镜投开启录音权限", Toast.LENGTH_LONG).show();
        }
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
        String sw = intent.getStringExtra("switch");
        if (sw != null) {
            // adb 测试用：投屏中 --es switch 地址（A20，不弹确认）
            intent.removeExtra("switch");
            AddressParser.Result r = AddressParser.parse(sw);
            if (r.ok()) MirrorService.switchTo(Target.of(null, r.host, r.port));
        }
        String host = intent.getStringExtra("host");
        if (host != null) {
            AddressParser.Result r = AddressParser.parse(host);
            if (r.ok()) {
                extraTarget = Target.of(null, r.host, r.port);
                manualItem = new TvList.Item(extraTarget, null, false, false);
                renderedListKey = null;
            }
        }
        if (intent.getBooleanExtra("autostart", false) && !isRunning()) {
            intent.removeExtra("autostart");
            TvList.Item sel = selected(items());
            if (sel != null) requestStart(sel.target);
        }
    }

    private void requestStart(Target t) {
        pendingName = t.nameIsAddress() ? null : t.name;
        pendingHost = t.host;
        pendingPort = t.port;
        List<String> perms = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.RECORD_AUDIO);
            DeviceHistory.setAudioPermissionAsked(this);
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
        if (requestCode == REQ_AUDIO) {
            // 授权后的中途接声音只在 onResume 里做（对话框关闭后马上会 onResume）：此刻 Activity 还是 paused，
            // 只试一次的机会不用在这里（检视给真机的观察点 3）
            boolean granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            boolean noDialog = SystemClock.elapsedRealtime() - audioRequestAtMs < 500;
            if (!granted && noDialog && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                // 检视 m10：之前版本里已经永久拒绝过，系统没弹框直接回了拒绝 → 当场跳设置页
                openAppSettings();
            }
            return;
        }
        if (requestCode != REQ_PERMISSIONS) return;
        // 没有录音权限时只投画面：投屏页常驻「没有声音 · 去开启」（A28 b），不再弹 Toast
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
        // 历史写入时机不变：录屏授权通过时（A22）。下一次投屏开始后清掉手动选择（A19）
        DeviceHistory.remember(this, pendingName, pendingHost, pendingPort);
        manualItem = null;
        extraTarget = null;
        renderedListKey = null;
        MirrorService.start(this, Target.of(pendingName, pendingHost, pendingPort), selectedMode(), resultCode, data);
    }
}
