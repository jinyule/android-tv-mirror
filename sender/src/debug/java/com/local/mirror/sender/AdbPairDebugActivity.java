package com.local.mirror.sender;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.text.InputType;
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

import com.local.mirror.sender.adb.AdbKeyUnreadableException;
import com.local.mirror.sender.adb.AdbLog;
import com.local.mirror.sender.adb.AdbPairingCoordinator;
import com.local.mirror.sender.adb.AndroidAdb;
import com.local.mirror.sender.adb.PairingCode;
import com.local.mirror.sender.vd.IVdService;
import com.local.mirror.sender.vd.VdHelperConnector;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * debug 构建专用的「App 内无线调试配对 + shell 助手」调试页（WP-POC-inapp-adb，只在 src/debug 的清单里声明，release 没有）。
 * 上面是配对（通知填码 / App 内手填），中间是助手的启动、停止和「连起 N 次」，下面是只读诊断和日志。
 *
 * <p>adb 自动化入口（协调者从电脑驱动 POC-2 / POC-5，不用点屏幕）：{@code --es action <动作>}，onCreate 和 onNewIntent 都读。
 * 每个动作的结果都写 AdbLog（tag「镜投.调试页」），用
 * {@code adb logcat -s 镜投.调试页 镜投.助手连接 镜投.助手 镜投.配对} 看。
 * <ul>
 * <li>{@code adb shell am start -n com.local.mirror.sender/.AdbPairDebugActivity --es action loop10 --ei count 10}：连起 N 次（默认 10），最后写汇总</li>
 * <li>{@code --es action start_helper} / {@code stop_helper}：启动 / 停止助手</li>
 * <li>{@code --es action status}：把助手、配对、钥匙状态写进日志</li>
 * <li>{@code --es action begin_pair} / {@code end_pair}：开始 / 停止配对</li>
 * <li>{@code --es action read_timeout}：settings get global adb_allowed_connection_time</li>
 * <li>{@code --es action dumpsys_adb}：dumpsys adb（日志只记前 2000 字）</li>
 * <li>{@code --es action exec --es cmd "getprop ro.build.version.sdk"}：任意命令（只用于调试，经本机 adbd 的 exec: 跑）</li>
 * <li>{@code --es action autorestart --ez on false}：看门狗自动重起开关</li>
 * <li>{@code --es action variant --es name NOHUP}：换助手启动命令变体（MIKA、NOHUP、MIKA_HOLD_2S、NOHUP_HOLD_2S），下次启动生效</li>
 * </ul>
 * 只读：本页不提供任何写系统设置的按钮。
 */
@SuppressLint("SetTextI18n") // 调试页：文案不做资源化
public final class AdbPairDebugActivity extends Activity
        implements VdHelperConnector.Listener, AdbPairingCoordinator.Listener {
    static final String TAG = "镜投.调试页";
    private static final int REQUEST_NOTIFY = 0x4144;
    /** AdbLog 里一次命令输出最多记这么多字（dumpsys 很长，页面上显示全部）。 */
    private static final int LOG_OUTPUT_MAX = 2000;
    private static final long EXEC_TIMEOUT_MS = 30_000L;
    private static final long LOOP_START_TIMEOUT_MS = 120_000L;
    private static final long LOOP_STOP_WAIT_MS = 10_000L;
    /** 日志区超过这么多行就按 AdbLog 现存的重排一次，免得越积越多。 */
    private static final int LOG_VIEW_MAX_LINES = 600;

    /** 「连起 N 次」同一时间只跑一轮；跟着进程走，页面重建也不重复起。 */
    private static final AtomicBoolean LOOPING = new AtomicBoolean();
    /** 页面上勾的看门狗开关（连接器没有读回的接口，默认开，和连接器一致）。 */
    private static volatile boolean autoRestart = true;

    private final Handler main = new Handler(Looper.getMainLooper());
    /** binder 调用、命令、钥匙检查都放这条后台线程，按顺序做。 */
    private ExecutorService bg;
    private VdHelperConnector helper;
    private AdbPairingCoordinator pairing;

    private TextView infoText;
    private TextView pairText;
    private TextView helperText;
    private TextView outText;
    private TextView logText;
    private EditText codeEdit;
    private EditText pairPortEdit;
    private EditText connectPortEdit;
    private EditText cmdEdit;
    private CheckBox autoRestartBox;
    private int logLines;

    private final AdbLog.Listener logListener = line -> main.post(() -> appendLog(line));

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            refreshPair();
            refreshHelper();
            main.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        bg = Executors.newSingleThreadExecutor(r -> new Thread(r, "镜投-调试页"));
        helper = VdHelperConnector.get(this);
        pairing = AdbPairingCoordinator.get(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("镜投 · 内置配对调试（仅 debug）");
        title.setTextSize(18);
        root.addView(title);
        infoText = new TextView(this);
        root.addView(infoText);

        // —— 配对 ——
        root.addView(section("配对"));
        TextView hint = new TextView(this);
        hint.setText("点「开始配对」后去 设置 › 开发者选项 › 无线调试 › 使用配对码配对设备，"
                + "在顶部弹出的镜投通知里填 6 位配对码；通知不弹就下拉通知栏找。也可以分屏在下面手填。");
        root.addView(hint);
        root.addView(row(button("开始配对", v -> beginPair()), button("停止配对", v -> endPair())));
        codeEdit = edit("6 位配对码", InputType.TYPE_CLASS_NUMBER);
        root.addView(codeEdit);
        pairPortEdit = edit("配对端口（可不填）", InputType.TYPE_CLASS_NUMBER);
        root.addView(pairPortEdit);
        root.addView(row(button("配对", v -> manualPair()), button("忘记配对", v -> forget())));
        CheckBox autoHelperBox = new CheckBox(this);
        autoHelperBox.setText("配对后自动启动助手");
        autoHelperBox.setChecked(pairing.autoStartHelper());
        autoHelperBox.setOnCheckedChangeListener((b, on) -> {
            pairing.setAutoStartHelper(on);
            AdbLog.i(TAG, "配对后自动启动助手：" + (on ? "开" : "关"));
        });
        root.addView(autoHelperBox);
        pairText = selectable();
        root.addView(pairText);

        // —— 助手 ——
        root.addView(section("shell 助手"));
        root.addView(row(button("启动助手", v -> startHelper()), button("停止助手", v -> stopHelper())));
        autoRestartBox = new CheckBox(this);
        autoRestartBox.setText("看门狗自动重起（就绪后助手死了自动再起）");
        autoRestartBox.setChecked(autoRestart);
        autoRestartBox.setOnCheckedChangeListener((b, on) -> {
            if (on != autoRestart) setAutoRestart(on);
        });
        root.addView(autoRestartBox);
        connectPortEdit = edit("手填连接端口（无线调试页上 IP:端口 的端口，空=不用）", InputType.TYPE_CLASS_NUMBER);
        root.addView(connectPortEdit);
        root.addView(row(button("设置连接端口", v -> setManualPort()), button("连起 10 次", v -> loop(10))));
        helperText = selectable();
        root.addView(helperText);

        // —— 只读诊断（POC-5） ——
        root.addView(section("只读诊断"));
        root.addView(row(button("读授权超时设置", v -> runExec("settings get global adb_allowed_connection_time", "读授权超时设置")),
                button("dumpsys adb", v -> runExec("dumpsys adb", "dumpsys adb"))));
        cmdEdit = edit("任意命令（debug 专用，经本机 adbd 执行）", InputType.TYPE_CLASS_TEXT);
        root.addView(cmdEdit);
        root.addView(button("执行", v -> {
            String cmd = cmdEdit.getText().toString().trim();
            if (cmd.isEmpty()) outText.setText("先填命令");
            else runExec(cmd, "执行");
        }));
        outText = selectable();
        outText.setTypeface(Typeface.MONOSPACE);
        root.addView(outText);

        // —— 日志 ——
        root.addView(section("日志（AdbLog）"));
        logText = selectable();
        logText.setTypeface(Typeface.MONOSPACE);
        logText.setTextSize(11);
        root.addView(logText);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            scroll.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return insets;
            });
        }
        setContentView(scroll);

        resetLog();
        AdbLog.addListener(logListener);
        helper.addListener(this);
        pairing.addListener(this);
        refreshInfo();
        requestNotifyPermission();
        // 页面重建（savedInstanceState 非空）时不重做上一次的 adb 动作
        if (savedInstanceState == null) handleAction(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAction(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        main.post(refresh);
        refreshInfo();
    }

    @Override
    protected void onPause() {
        super.onPause();
        main.removeCallbacks(refresh);
    }

    @Override
    protected void onDestroy() {
        AdbLog.removeListener(logListener);
        helper.removeListener(this);
        pairing.removeListener(this);
        main.removeCallbacksAndMessages(null);
        bg.shutdown();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != REQUEST_NOTIFY) return;
        boolean ok = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        AdbLog.i(TAG, "通知权限：" + (ok ? "已允许" : "没允许（配对通知发不出去）"));
    }

    @Override
    public void onHelperState(VdHelperConnector.State state, String detail) {
        // 状态变化连接器自己记了日志（镜投.助手连接），这里只刷新显示
        refreshHelper();
    }

    @Override
    public void onPairingState(AdbPairingCoordinator.State state, String detail) {
        refreshPair();
        refreshInfo();
    }

    // —— adb 自动化 ——

    private void handleAction(Intent i) {
        if (i == null) return;
        String action = i.getStringExtra("action");
        if (action == null) return;
        // 用过就去掉：页面重建、再次 onNewIntent 不重做
        i.removeExtra("action");
        AdbLog.i(TAG, "adb 动作：" + action);
        switch (action) {
            case "start_helper":
                startHelper();
                break;
            case "stop_helper":
                stopHelper();
                break;
            case "loop10":
                loop(i.getIntExtra("count", 10));
                break;
            case "status":
                logStatus();
                break;
            case "begin_pair":
                beginPair();
                break;
            case "end_pair":
                endPair();
                break;
            case "read_timeout":
                runExec("settings get global adb_allowed_connection_time", "读授权超时设置");
                break;
            case "dumpsys_adb":
                runExec("dumpsys adb", "dumpsys adb");
                break;
            case "exec": {
                String cmd = i.getStringExtra("cmd");
                if (cmd == null || cmd.trim().isEmpty()) AdbLog.w(TAG, "exec 要带 --es cmd \"<命令>\"");
                else runExec(cmd.trim(), "执行");
                break;
            }
            case "autorestart":
                setAutoRestart(i.getBooleanExtra("on", true));
                break;
            case "variant": {
                // POC-2 对照：--es name MIKA|NOHUP|MIKA_HOLD_2S|NOHUP_HOLD_2S，下一次启动助手起生效
                String name = i.getStringExtra("name");
                try {
                    com.local.mirror.sender.vd.VdHelperConnector.get(this)
                            .setVariant(com.local.mirror.sender.vd.VdHelperHandoff.Variant.valueOf(String.valueOf(name).trim()));
                } catch (IllegalArgumentException e) {
                    AdbLog.w(TAG, "不认识的变体：" + name + "（可用 MIKA、NOHUP、MIKA_HOLD_2S、NOHUP_HOLD_2S）");
                }
                break;
            }
            default:
                AdbLog.w(TAG, "不认识的动作：" + action + "（可用 start_helper、stop_helper、loop10、status、begin_pair、end_pair、"
                        + "read_timeout、dumpsys_adb、exec、autorestart、variant）");
        }
    }

    // —— 配对 ——

    private void beginPair() {
        pairing.begin();
        AdbLog.i(TAG, "已开始配对：" + pairing.state() + "；请去 设置 › 开发者选项 › 无线调试 › 使用配对码配对设备");
        refreshPair();
    }

    private void endPair() {
        pairing.end();
        AdbLog.i(TAG, "已停止配对");
        refreshPair();
    }

    private void manualPair() {
        String raw = codeEdit.getText().toString();
        String portText = pairPortEdit.getText().toString().trim();
        Integer port = PairingCode.port(portText);
        if (!portText.isEmpty() && port == null) {
            pairText.setText("配对端口要是 1–65535 的数字，或者不填");
            return;
        }
        // 配对码不留在输入框里（也不写日志）
        codeEdit.setText("");
        if (pairing.submit(raw, port) == null) {
            AdbLog.i(TAG, "手填的配对码不是 6 位数字（或系统不支持），没配对");
            pairText.setText("要填 6 位数字，再填一次\n" + pairing.describe());
        } else {
            AdbLog.i(TAG, "手填配对码已提交（" + (port != null ? "端口 " + port : "没填端口") + "）");
            refreshPair();
        }
    }

    private void forget() {
        Context app = getApplicationContext();
        bg.execute(() -> {
            AndroidAdb.forget(app);
            AdbLog.i(TAG, "已忘记配对（删了钥匙、已配对标记、端口缓存）");
            main.post(this::refreshInfo);
        });
    }

    // —— 助手 ——

    private void startHelper() {
        helper.start();
        AdbLog.i(TAG, "已调用启动助手，当前状态 " + helper.state());
        refreshHelper();
    }

    private void stopHelper() {
        helper.stop();
        AdbLog.i(TAG, "已调用停止助手，当前状态 " + helper.state());
        refreshHelper();
    }

    private void setAutoRestart(boolean on) {
        autoRestart = on;
        helper.setAutoRestart(on);
        if (autoRestartBox.isChecked() != on) autoRestartBox.setChecked(on);
        AdbLog.i(TAG, "看门狗自动重起：" + (on ? "开" : "关"));
    }

    private void setManualPort() {
        String text = connectPortEdit.getText().toString().trim();
        Integer port = PairingCode.port(text);
        if (!text.isEmpty() && port == null) {
            helperText.setText("连接端口要是 1–65535 的数字，或者留空表示不用");
            return;
        }
        helper.setManualPort(port);
        AdbLog.i(TAG, "手填连接端口：" + (port != null ? port : "不用"));
    }

    /** 连起 N 次：每轮停 → 等助手不在 → 起 → 等就绪或失败（最长 120 秒），最后写成功率。 */
    private void loop(int count) {
        int n = count <= 0 ? 10 : Math.min(count, 100);
        if (!LOOPING.compareAndSet(false, true)) {
            AdbLog.i(TAG, "「连起」已在跑，这次不重复起");
            return;
        }
        Context app = getApplicationContext();
        Thread t = new Thread(() -> runLoop(app, n), "镜投-连起循环");
        t.setDaemon(true);
        t.start();
    }

    private static void runLoop(Context app, int n) {
        Handler ui = new Handler(Looper.getMainLooper());
        VdHelperConnector c = VdHelperConnector.get(app);
        LinkedBlockingQueue<VdHelperConnector.State> events = new LinkedBlockingQueue<>();
        VdHelperConnector.Listener l = (st, d) -> events.offer(st);
        c.addListener(l);
        int ok = 0;
        long okMs = 0;
        long minMs = Long.MAX_VALUE;
        long maxMs = 0;
        StringBuilder fails = new StringBuilder();
        int done = 0;
        try {
            AdbLog.i(TAG, "连起 " + n + " 次：开始");
            for (int i = 1; i <= n; i++) {
                onMain(ui, c::stop);
                long w0 = SystemClock.elapsedRealtime();
                while (c.state() == VdHelperConnector.State.READY && SystemClock.elapsedRealtime() - w0 < LOOP_STOP_WAIT_MS) {
                    Thread.sleep(200);
                }
                // 助手不在了再等 1 秒，让 adbd 和系统把上一轮收拾干净
                Thread.sleep(1000);
                events.clear();
                long t0 = SystemClock.elapsedRealtime();
                onMain(ui, c::start);
                VdHelperConnector.State end = null;
                while (end == null) {
                    long left = t0 + LOOP_START_TIMEOUT_MS - SystemClock.elapsedRealtime();
                    if (left <= 0) break;
                    VdHelperConnector.State st = events.poll(Math.min(left, 1000), TimeUnit.MILLISECONDS);
                    if (st == VdHelperConnector.State.READY || st == VdHelperConnector.State.FAILED) {
                        end = st;
                    } else if (c.state() == VdHelperConnector.State.READY) {
                        // 兜底：回调走主线程，主线程忙时可能晚到；READY 不会是上一轮留下的（上面等过它不在）
                        end = VdHelperConnector.State.READY;
                    }
                }
                long ms = SystemClock.elapsedRealtime() - t0;
                boolean success = end == VdHelperConnector.State.READY;
                done = i;
                if (success) {
                    ok++;
                    okMs += ms;
                    minMs = Math.min(minMs, ms);
                    maxMs = Math.max(maxMs, ms);
                    // 带上连接器的状态文本：能看出这一轮里自动重试了几次
                    AdbLog.i(TAG, "连起第 " + i + "/" + n + " 轮：成功，用时 " + sec(ms) + " 秒；" + c.describe().replace('\n', '；'));
                } else {
                    String why = end == VdHelperConnector.State.FAILED ? "失败" : "超时（" + LOOP_START_TIMEOUT_MS / 1000 + " 秒没就绪）";
                    fails.append(fails.length() == 0 ? "" : "、").append(i);
                    AdbLog.w(TAG, "连起第 " + i + "/" + n + " 轮：" + why + "，用时 " + sec(ms) + " 秒；"
                            + c.describe().replace('\n', '；'));
                }
            }
        } catch (InterruptedException e) {
            AdbLog.w(TAG, "「连起」被打断（做完 " + done + " 轮）");
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "「连起」出错（做完 " + done + " 轮）", e);
        } finally {
            c.removeListener(l);
            String summary = "连起 " + n + " 次汇总：做完 " + done + " 轮，成功 " + ok + "/" + done
                    + (done > 0 ? String.format(Locale.ROOT, "（%.0f%%）", 100.0 * ok / done) : "");
            if (ok > 0) summary += "；成功的用时 平均 " + sec(okMs / ok) + " 秒，最短 " + sec(minMs) + " 秒，最长 " + sec(maxMs) + " 秒";
            if (fails.length() > 0) summary += "；没成的轮次：" + fails;
            AdbLog.i(TAG, summary);
            LOOPING.set(false);
        }
    }

    /** 连接器的 start/stop 在主线程调（它的回调也在主线程），等它返回。 */
    private static void onMain(Handler ui, Runnable r) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        ui.post(() -> {
            try {
                r.run();
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(10, TimeUnit.SECONDS)) AdbLog.w(TAG, "主线程 10 秒没执行完启动 / 停止");
    }

    // —— 只读诊断 ——

    /** 经本机 adbd 的 exec: 跑一条命令；页面显示全部输出，AdbLog 只记前 2000 字。 */
    private void runExec(String cmd, String label) {
        outText.setText("$ " + cmd + "\n执行中…");
        VdHelperConnector c = helper;
        bg.execute(() -> {
            long t0 = SystemClock.elapsedRealtime();
            String out;
            try {
                out = c.exec(cmd, EXEC_TIMEOUT_MS);
                if (out == null) out = "";
            } catch (IOException e) {
                out = "出错：" + e;
            } catch (InterruptedException e) {
                out = "被打断";
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                out = "出错：" + e;
            }
            String took = sec(SystemClock.elapsedRealtime() - t0);
            String logged = out.length() > LOG_OUTPUT_MAX
                    ? out.substring(0, LOG_OUTPUT_MAX) + "…（共 " + out.length() + " 字，日志只记前 " + LOG_OUTPUT_MAX + " 字）"
                    : out;
            AdbLog.i(TAG, label + "（" + cmd + "，用时 " + took + " 秒）：\n" + logged);
            String shown = "$ " + cmd + "（" + took + " 秒）\n" + out;
            main.post(() -> {
                if (!isDestroyed()) outText.setText(shown);
            });
        });
    }

    // —— 状态显示 ——

    /** 把助手、配对、钥匙状态都写进日志（adb 的 status 动作）。 */
    private void logStatus() {
        VdHelperConnector c = helper;
        AdbPairingCoordinator p = pairing;
        Context app = getApplicationContext();
        bg.execute(() -> {
            String text = "状态：\n" + info(app) + "\n" + c.describe() + serviceInfo(c) + "\n" + p.describe();
            AdbLog.i(TAG, text);
        });
    }

    private void refreshInfo() {
        Context app = getApplicationContext();
        bg.execute(() -> {
            String text = info(app);
            main.post(() -> {
                if (!isDestroyed()) infoText.setText(text);
            });
        });
    }

    /** 系统版本是否支持、是否已配对、钥匙状态（钥匙检查可能读 Keystore，放后台线程）。 */
    private static String info(Context app) {
        boolean supported = AndroidAdb.supported();
        boolean paired = AndroidAdb.paired(app);
        String key;
        if (!paired) {
            key = "未配对，不检查";
        } else {
            try {
                AndroidAdb.identity(app);
                key = "可读";
            } catch (AdbKeyUnreadableException e) {
                key = "读不出（要重新配对）";
            } catch (RuntimeException e) {
                key = "检查出错：" + e;
            }
        }
        return "系统：Android " + Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT + "），"
                + (supported ? "支持内置配对" : "不支持（需要 Android 12，API 31+）")
                + "\n已配对：" + (paired ? "是" : "否") + "\n钥匙：" + key;
    }

    private void refreshPair() {
        pairText.setText(pairing.describe());
    }

    private void refreshHelper() {
        VdHelperConnector c = helper;
        String text = "看门狗自动重起：" + (autoRestart ? "开" : "关") + (LOOPING.get() ? "；「连起」进行中" : "") + "\n" + c.describe();
        helperText.setText(text);
        if (c.state() != VdHelperConnector.State.READY) return;
        // READY 时附上助手自己报的状态（binder 调用放后台线程）
        bg.execute(() -> {
            String extra = serviceInfo(c);
            main.post(() -> {
                if (!isDestroyed()) helperText.setText(text + extra);
            });
        });
    }

    private static String serviceInfo(VdHelperConnector c) {
        if (c.state() != VdHelperConnector.State.READY) return "";
        IVdService s = c.service();
        if (s == null) return "\n（READY 但 service() 为空）";
        try {
            return "\n助手 version=" + s.version() + "，uid=" + s.uid() + "\nstatus()：" + s.status();
        } catch (RemoteException | RuntimeException e) {
            return "\n读助手状态出错：" + e;
        }
    }

    private void resetLog() {
        StringBuilder sb = new StringBuilder();
        logLines = 0;
        for (String line : AdbLog.lines()) {
            if (logLines++ > 0) sb.append('\n');
            sb.append(line);
        }
        logText.setText(sb);
    }

    private void appendLog(String line) {
        if (isDestroyed()) return;
        if (logLines >= LOG_VIEW_MAX_LINES) {
            // AdbLog 里已经有这一行了
            resetLog();
            return;
        }
        if (logLines++ > 0) logText.append("\n");
        logText.append(line);
    }

    private void requestNotifyPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            AdbLog.i(TAG, "还没允许通知，请求通知权限（配对码要在通知里填）");
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFY);
        }
    }

    private static String sec(long ms) {
        return String.format(Locale.ROOT, "%.1f", ms / 1000.0);
    }

    // —— 纯代码建 View ——

    private TextView section(String text) {
        TextView t = new TextView(this);
        t.setText("—— " + text + " ——");
        t.setTextSize(16);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        int top = (int) (12 * getResources().getDisplayMetrics().density);
        t.setPadding(0, top, 0, 0);
        return t;
    }

    private TextView selectable() {
        TextView t = new TextView(this);
        t.setTextIsSelectable(true);
        return t;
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

    private EditText edit(String hint, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setInputType(inputType);
        return e;
    }
}
