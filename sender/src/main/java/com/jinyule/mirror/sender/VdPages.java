package com.jinyule.mirror.sender;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.jinyule.mirror.sender.vd.ShizukuClient;
import com.jinyule.mirror.sender.vd.ShizukuStartWatch;
import com.jinyule.mirror.sender.vd.ShizukuStatus;
import com.jinyule.mirror.sender.vd.VdRoute;
import com.jinyule.mirror.sender.vd.VdRoute.Route;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** 选投屏内容、设置 Shizuku 和选 App。 */
final class VdPages {
    private static final int REQ_SHIZUKU = 42;
    private static final String SHIZUKU_SITE = "https://shizuku.rikka.app/download/";
    /** 只认新版「配对好了」，不再读语义不同的 visited_pairing（m6）。 */
    private static final String PAIRED = "pair_done_v2";
    /** 进程标识决定恢复时能否沿用进页时的 Binder 计数，新进程从 0 比（R2）。 */
    private static final String PROCESS = java.util.UUID.randomUUID().toString();
    private enum Page { NONE, SETUP, REACTIVATE, PAIR, APPS, LIVE_APPS, BUILTIN }
    /** AOSP 设置里「无线调试」页（非公开入口，打不开就回退，见 {@link #wirelessDebugging}）。 */
    private static final String WIRELESS_DEBUGGING = "com.android.settings.Settings$WirelessDebuggingActivity";
    /** AOSP 设置的「高亮这一项」参数：开发者选项里「无线调试」那一行的 key。 */
    private static final String FRAGMENT_ARGS_KEY = ":settings:fragment_args_key";
    private static final String WIRELESS_KEY = "toggle_adb_wireless";

    private final MainActivity activity;
    private final PhoneUi ui;
    private final ShizukuClient shizuku;
    private final ShizukuClient.Listener listener = state -> statusChanged();
    /** 「让镜投帮你点」状态变了（主线程）：重画设置页上的卡。 */
    private final com.jinyule.mirror.sender.a11y.A11yAssist.Listener assistListener = this::statusChanged;
    private Page page = Page.NONE;
    /** 配对页是从哪一页（第一次设置 / 重新激活）进来的，返回时回到那一页。 */
    private Page pairParent = Page.NONE;
    /** 打开配对页时进程里已经收到过几次 binder；之后又收到了 = 这期间 Shizuku 起来过（检视 M5）。 */
    private int pairMark;
    /** 启动判定的阶段到点会变（确认 2.5 秒、超时 10 秒），到点重画一次。 */
    private final Runnable tick = this::statusChanged;
    private Target next;
    private boolean fromOptions;
    private boolean resumed;
    private Object drawnState;
    private TestExtras.VdCase test;
    private EditText search;
    /** V08 的示意授权框（debug 夹具）；切到别的状态时要关掉（dev-verify-4 D5）。 */
    private AlertDialog testDialog;

    VdPages(MainActivity activity, PhoneUi ui) {
        this.activity = activity;
        this.ui = ui;
        shizuku = ShizukuClient.get(activity);
        builtin = new VdSetupPages(this, activity, ui);
    }

    // ---------------- Android 12+ 内置路径（IMPL-SPEC §12.10；P1-UI-A）----------------

    /** 内置路径的页面（首次设置、恢复各页、手动填码面板）。 */
    final VdSetupPages builtin;
    private VdBuiltinUi.Engine real;
    /** debug 夹具：内置状态（null = 这个夹具是 Shizuku 那套，内置不可用）。 */
    private VdSetupFixtures.Fixture fixture;
    private final Runnable engineListener = this::statusChanged;
    /** 点了开始、镜投助手还在准备：就绪后接着连这台电视（§12.5「开始」：正在准备时按开始 = 等就绪后接着连）。 */
    private Target prepTarget;
    /** 点开始时是「这一轮失败」：已经自动再试了一轮；这一轮也失败就进 V49 一步页。 */
    private boolean prepRetried, prepSawLaunching;
    /** 集成检视 M2：点了开始最多等这么久，还没准备好就按当时的路线进页（没有对应页进 V49），不无限等。 */
    static final long PREP_WAIT_MS = 120_000;
    private final Runnable prepGiveUp = this::prepTimedOut;
    /** 上一次因为选路自动调过「准备」的路线（同一路线不反复调；路线变了才再调）。 */
    private Route autoPrepared;
    private static final VdBuiltinUi.Engine LEGACY = new VdBuiltinUi.Fake(new VdBuiltinUi.Builder().romBlocked(true).build());

    VdBuiltinUi.Engine engine() {
        if (test != null) return fixture == null ? LEGACY : fixture.engine;
        if (!VdBuiltinUi.enabled()) return LEGACY;
        if (real == null) real = new VdBuiltinUi.Real(activity);
        return real;
    }

    boolean testing() { return test != null; }

    private static final java.util.concurrent.ExecutorService NAMES_LOADER = loader("镜投-设置叫法");
    private SettingsNames names = SettingsNames.DEFAULT;
    private boolean namesAsked;

    /** 系统叫法首次在后台读资源表，有差异时重画。读取前和 debug 截图总用默认值。 */
    SettingsNames names() {
        if (testing()) return SettingsNames.DEFAULT;
        if (!namesAsked) {
            namesAsked = true;
            android.content.Context app = activity.getApplicationContext();
            NAMES_LOADER.execute(() -> {
                SettingsNames read = SettingsNames.read(app);
                if (read.known()) main.post(() -> namesRead(read));
            });
        }
        return names;
    }

    private void namesRead(SettingsNames read) {
        if (activity.isDestroyed()) return;
        names = read;
        if (page == Page.PAIR) renderPair();
        else statusChanged();
    }

    /** 单测用：换成假引擎、固定系统开关（不走 debug 夹具，按正式流程跑）。 */
    void useEngine(VdBuiltinUi.Engine e, VdBuiltinUi.Sys sys) {
        real = e;
        sysOverride = sys;
    }

    private VdBuiltinUi.Sys sysOverride;

    /** 系统开关（Wi‑Fi、开发者选项、无线调试）；夹具用固定值。 */
    VdBuiltinUi.Sys sys() {
        if (fixture != null) return fixture.sys;
        if (test == null && sysOverride != null) return sysOverride;
        if (test != null) return new VdBuiltinUi.Sys(true, true, VdRoute.Wd.ON);
        return new VdBuiltinUi.Sys(wifiConnected(), flag(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED), wireless());
    }

    /** 连着 Wi‑Fi（不要求能上网，所以不只看默认网络）。 */
    @SuppressWarnings("deprecation")
    private boolean wifiConnected() {
        android.net.ConnectivityManager cm = activity.getSystemService(android.net.ConnectivityManager.class);
        if (cm == null) return false;
        for (android.net.Network n : cm.getAllNetworks()) {
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) return true;
        }
        return false;
    }

    /** 无线调试开关：键不存在（读不到）= 未知（§12.10.2：按开着处理）。 */
    private VdRoute.Wd wireless() {
        try {
            return Settings.Global.getInt(activity.getContentResolver(), "adb_wifi_enabled") == 1
                    ? VdRoute.Wd.ON : VdRoute.Wd.OFF;
        } catch (Settings.SettingNotFoundException | SecurityException e) {
            return VdRoute.Wd.UNKNOWN;
        }
    }

    /** 一次渲染的输入。路由、准备文案与当前步骤看同一次发布，不能各自重读系统开关或跨过确认边界。 */
    private final class Inputs {
        final ShizukuClient.Snapshot z;
        final VdBuiltinUi.State state;
        final VdBuiltinUi.Sys system;
        final Route route;

        Inputs(ShizukuClient.Snapshot z) {
            this.z = z;
            VdBuiltinUi.Engine e = engine();
            boolean available = e.available();
            state = e.state();
            system = sys();
            route = VdRoute.of(VdBuiltinUi.input(sdk(), available, state, system, z.status, z.phase));
        }

        VdSetupPages.Model setupModel() {
            return new VdSetupPages.Model(state, system, route, fixture != null ? fixture.shizukuWasReady : wasReady(),
                    fixture != null ? fixture.shizukuInstalled : test == null && shizukuInstalled(), qrTvs(),
                    fixture != null ? TestExtras.PHONE_NAME : test != null ? "" : MirrorSessionAndroid.deviceName(activity));
        }
    }

    Route route() { return new Inputs(snapshot()).route; }

    VdSetupPages.Model builtinModel() { return new Inputs(snapshot()).setupModel(); }

    // ---------------- 第 3 步 · 二维码版要的东西（DESIGN-qr-pairing §2.1、§3.1、§3.3、§3.4）----------------

    /** 新鲜的、能显示二维码的电视（排好序）；夹具用固定名单。 */
    List<VdBuiltinUi.QrTv> qrTvs() {
        if (fixture != null) return fixture.qrTvs;
        if (qrTvsOverride != null) return qrTvsOverride;
        if (test != null) return java.util.Collections.emptyList();
        return activity.qrTvs();
    }

    /** 倒计时用的时钟（{@code elapsedRealtime}）；夹具用固定时刻，渲染图里的倒计时不随运行快慢变。 */
    long clock() { return fixture != null ? fixture.clock : android.os.SystemClock.elapsedRealtime(); }

    /** 单测用：固定「能显示二维码的电视」名单（null = 按发现结果）。 */
    List<VdBuiltinUi.QrTv> qrTvsOverride;

    /** 「找电视」：立即发一轮发现（不受 10 秒节流），结束后回报找没找到能显示二维码的电视。 */
    void findQrTv(java.util.function.Consumer<Boolean> done) {
        if (test != null || qrTvsOverride != null) {
            done.accept(!qrTvs().isEmpty());
            return;
        }
        TvDelete.showAgain(); // 用户自己点的「找电视」：刚删掉的也可以再出现
        activity.discoverNow(() -> done.accept(!qrTvs().isEmpty()));
    }

    /** V68 选电视面板。 */
    void pickQrTv() {
        activity.showVdQrPick(builtin.qrPickPanel(qrTvs(), activity::closeVdQrPick));
    }

    /** 上次拉起画中画小窗的时刻（它进小窗后镜投会短暂回到前台，这一会儿不当作「用户自己回来了」）。 */
    private long pipLaunchedAt = Long.MIN_VALUE / 2;
    static final long PIP_SETTLE_MS = 2500;

    /** V67 进入小窗，失败也要在 0.5 秒后打开无线调试。V64 reopen 回去扫码不换码。 */
    void openQrPip(boolean reopen) {
        if (test != null) return;
        pipLaunchedAt = android.os.SystemClock.elapsedRealtime();
        QrPairPipActivity.launch(activity);
        main.postDelayed(() -> {
            if (activity.isFinishing() || activity.isDestroyed() || !QrPairSettingsActivity.waiting(engine().state())) return;
            try {
                activity.startActivity(new Intent(activity, QrPairSettingsActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (ActivityNotFoundException | SecurityException e) {
                wirelessDebugging();
            }
        }, 500);
    }

    /** 设置页开着、第 1 / 2 步当前，或第 3 步当前还没开会话：MainActivity 每 10 秒发一轮发现（§2.1「提前找」）。 */
    boolean wantsQrDiscovery() {
        if (test != null || page != Page.BUILTIN || builtin.flow == null || sdk() < 31) return false;
        VdSetupPages.Model m = builtinModel();
        VdSetupFlow.Step st = builtin.currentStep(m);
        return st == VdSetupFlow.Step.DEV || st == VdSetupFlow.Step.WD
                || st == VdSetupFlow.Step.PAIR && m.s().pair == VdBuiltinUi.Pair.NONE;
    }

    void qrDiscoveryFinished() {
        if (test == null && page == Page.BUILTIN && builtin.flow != null) {
            builtin.qrDiscoveryFinished(builtinModel());
        }
    }

    private boolean shizukuInstalled() {
        return activity.getPackageManager().getLaunchIntentForPackage(ShizukuClient.MANAGER_PACKAGE) != null;
    }

    /** 引擎此刻真在准备镜投助手（集成检视 M2：「正在准备」的文案以它为准，不从路线推）。 */
    boolean helperBusy() { return engine().state().helper.launching(); }

    /** 点了开始、等镜投助手准备好的那台电视（首页银幕卡副文用 vd_hr_connecting_prep）。 */
    Target preparingTarget() { return prepTarget; }

    boolean hasNext() { return next != null; }

    void refreshBuiltin() { statusChanged(); }

    /** V51「改投整个屏幕」：同 vd_snack_toscreen。 */
    void toScreen() {
        if (test == null) VdUi.setSingle(activity, false);
        close();
        activity.refreshStatus();
    }

    /** 打开内置路径的整页（首次设置 / 恢复页）。 */
    private void openBuiltin(VdSetupFlow.Flow flow, boolean fromOptions, Target continuation) {
        openBuiltin(flow, fromOptions, continuation, null);
    }

    private void openBuiltin(VdSetupFlow.Flow flow, boolean fromOptions, Target continuation, VdSetupPages.Model model) {
        if (activity.vdSheetOpen()) activity.closeVdOptionsNow();
        page = Page.BUILTIN;
        this.fromOptions = fromOptions;
        next = continuation;
        prepTarget = null;
        builtin.open(flow);
        drawnState = null;
        builtin.render(model == null ? builtinModel() : model);
    }

    /** V55「去设置」和「重新配对」入口。后者即使还有钥匙也再配一次。 */
    void openBuiltinSetup(boolean repair) {
        openBuiltinSetup(repair, new Inputs(snapshot()));
    }

    private void openBuiltinSetup(boolean repair, Inputs inputs) {
        Route r = inputs.route;
        VdSetupFlow.Flow byRoute = VdSetupFlow.flowFor(r);
        VdSetupFlow.Flow flow = repair ? VdSetupFlow.Flow.REPAIR : byRoute != null ? byRoute : VdSetupFlow.Flow.SETUP;
        // 集成检视 m10：从 V10 / V52 等内置页进 V55 再点过来时，保留「接着投屏」（从「开始投屏」进来的做完接着连电视）
        boolean keep = page == Page.BUILTIN;
        openBuiltin(flow, keep && fromOptions, keep ? next : null, inputs.setupModel());
        if (repair && r != Route.REPAIR) {
            builtin.repairByUser();
            refreshBuiltin();
        }
    }

    /**
     * 点配对通知回到镜投（冷启动时等配对会话读回来再定）：已经在首次设置 / 重新配对页就留在原页；
     * 会话还开着（或刚出错）→ 回到配对那一步（已配对的当重新配对）；会话已经结束（多半是 N7–N9：配好了）→ 按选路走，
     * 不当重新配对：准备中 / 要启动停在首次设置第 4 步，助手没起来进 V49，已就绪只给轻提示（检视 M3）。
     */
    void openFromPairingNotif() {
        if (sdk() < 31) return;
        engine().whenPairingRestored(this::openFromPairingNotifNow);
    }

    private void openFromPairingNotifNow() {
        Inputs inputs = new Inputs(snapshot());
        Route r = inputs.route;
        if (!builtinUi(r)) return;
        if (page == Page.BUILTIN && builtin.flow != null && builtin.flow.endsWithDone()) {
            refreshBuiltin();
            return;
        }
        VdBuiltinUi.Pair pair = inputs.state.pair;
        boolean pairing = pair.live() || pair.error();
        if (!pairing && r == Route.READY_HELPER) {
            activity.showSnack(CopyVdSetup.VD_HR_SNACK_READY, "check", 3000);
            activity.refreshStatus();
            return;
        }
        openBuiltinSetup(pairing && r != Route.SETUP, inputs);
    }

    /** V47 手动填码面板。 */
    void openManual() {
        VdBuiltinUi.State s = engine().state();
        activity.showVdManual(builtin.manualPanel(s.askPort, activity::closeVdManual, activity::closeVdManual));
    }

    void permissionResult(int requestCode, boolean granted) {
        if (requestCode != VdSetupPages.REQ_PAIR_NOTIF) return;
        // ENG-B 靠这个分出「被永久拒绝」（P5a：之后按钮改成打开通知设置）
        if (test == null) {
            com.jinyule.mirror.sender.adb.AdbPairingNotifCheck.markAsked(activity);
            engine().refreshNotif();
        }
        builtin.permissionResult(granted);
    }

    /** 首次设置 / 恢复页开着（UI-B 的 V58 授权 Shizuku 成功后用来收掉它；检视 m8）。 */
    boolean builtinOpen() {
        return page == Page.BUILTIN;
    }

    /** 内置页做完（V10 主按钮 / 恢复页全部做完）：关页，从「开始投屏」进来的接着开始。 */
    void builtinDone() {
        Target continuation = next;
        boolean pick = fromOptions && selected() == null;
        boolean recovered = page == Page.BUILTIN && builtin.flow != null && !builtin.flow.endsWithDone();
        if (test == null && fromOptions && selected() != null) VdUi.setSingle(activity, true);
        close();
        if (test != null) {
            activity.refreshStatus();
            return;
        }
        if (recovered) activity.showSnack(CopyVdSetup.VD_HR_SNACK_READY, "check", 3000);
        if (continuation != null) continueCast(continuation);
        else if (pick || !recovered && selected() == null) {
            openApps(false, null, "");
        } else if (!recovered) {
            VdUi.setSingle(activity, true);
            activity.showSnack(Copy.f(Copy.VD_SNACK_PICKED, selected().label), "check", 3000);
        }
        activity.refreshStatus();
    }

    /** 回前台、选 App 或开始投屏时按路线准备。同一路线只触发一次，引擎仍须幂等（§12.10.2）。 */
    private boolean autoPrepare(Route r, VdBuiltinActions.Trigger why) {
        if (test != null) return false;
        if (r != Route.LAUNCH && r != Route.AUTO_ENABLE) {
            if (!r.preparing()) autoPrepared = null;
            return false;
        }
        if (r == autoPrepared) return false;
        autoPrepared = r;
        engine().prepare(why);
        return true;
    }

    /** 上一轮因为不在 Wi‑Fi / 无线调试关着失败，现在条件有了：自动再准备一次（每次失败只一次；集成检视 M5）。 */
    private boolean causeRetried;

    private boolean retryWhenCauseGone(Inputs inputs) {
        if (!inputs.state.helper.failed()) causeRetried = false;
        if (causeRetried || !VdSetupFlow.prepareCauseGone(inputs.state, inputs.system)) return false;
        causeRetried = true;
        engine().prepare(VdBuiltinActions.Trigger.ENVIRONMENT_CHANGED);
        return true;
    }

    int sdk() {
        if (fixture != null) return fixture.sdk;
        if (sdkOverride != 0) return sdkOverride;
        return test == null ? Build.VERSION.SDK_INT : test.sdk();
    }
    /** 单测用：当成别的系统版本（0 = 按真的）。 */
    int sdkOverride;
    ShizukuStatus status() { return snapshot().status; }
    boolean wasReady() { return test == null ? VdUi.wasReady(activity) : test.wasReady(); }
    /** M1、M2：渲染、成功判定、下次唤醒使用同一次 snapshot(now)。夹具使用固定值。 */
    ShizukuClient.Snapshot snapshot() {
        if (test != null) return new ShizukuClient.Snapshot(0, test.shizuku(), test.startPhase(), -1, test.startTries(), 0);
        return shizuku.snapshot(shizuku.now());
    }
    /** 这次要投的是一个 App：选的就是它，或者正为它准备（从提醒里「改用」的，准备好了才记下投法）。 */
    boolean wantsSingle() { return single() || prepTarget != null; }

    /** 调用方先清掉待续接的目标，再读取当前应用。这样页面回调重入时不会重复开始（M3）。 */
    private void continueCast(Target target) {
        VdUi.App app = selected();
        if (app == null) openApps(false, target, "");
        else startApp(target, app);
    }

    /** 真的开始投这个 App：到这一步才算选了「只投一个 App」。 */
    private void startApp(Target target, VdUi.App app) {
        if (test == null) VdUi.setSingle(activity, true);
        activity.beginStart(target, app);
    }

    boolean single() { return test == null ? VdUi.single(activity) : test.single(); }
    /** 首页每 500 ms 刷新，缓存 App 名避免反复查包。换选择或回前台（卸载、改名）时重读。 */
    VdUi.App selected() {
        if (test != null) return test.single() ? TestExtras.APP : null;
        String pkg = VdUi.selectedPackage(activity);
        if (!selectedLoaded || !java.util.Objects.equals(pkg, selectedPkg)) {
            selectedPkg = pkg;
            selectedApp = VdUi.selected(activity);
            selectedLoaded = true;
        }
        return selectedApp;
    }

    private String selectedPkg;
    private VdUi.App selectedApp;
    private boolean selectedLoaded;
    /** 按包名缓存图标，避免每次输入都重读。进程内 UI 和后台加载线程共享，回前台时清空（§7.3）。 */
    private static final java.util.Map<String, android.graphics.drawable.Drawable.ConstantState> ICONS =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 后台读 App 列表（名字）。和读图标分两个线程，免得刷新列表挡住图标。 */
    private static final java.util.concurrent.ExecutorService LIST_LOADER = loader("镜投-App列表");
    private static final java.util.concurrent.ExecutorService ICON_LOADER = loader("镜投-App图标");
    /** 上次读到的 App 列表（进程级）。打开选 App 页先用它画，后台重新读一遍，变了再重画。 */
    private static volatile List<VdUi.App> catalog;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    /** 每次画选 App 页 / 关页加一，后台结果回来时用它判断页面还是不是同一个。 */
    private int appsGen;
    /** 同一包名只排一次后台读取，成功或失败后才从进程级集合移除（m3）。 */
    private static final java.util.Set<String> ICON_LOADING = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 图标读完后交给哪个页面（弱引用，排队的任务不持有 Activity）。 */
    private static volatile java.lang.ref.WeakReference<VdPages> iconTarget = new java.lang.ref.WeakReference<>(null);
    /** 仅主线程访问。重画列表和关页清空等待者，迟到的图标只填到当前页面（m3）。 */
    private final java.util.Map<String, List<FrameLayout>> iconWaiters = new java.util.HashMap<>();

    private static java.util.concurrent.ExecutorService loader(String name) {
        return java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
    }

    private android.graphics.drawable.Drawable appIcon(String pkg)
            throws android.content.pm.PackageManager.NameNotFoundException {
        android.graphics.drawable.Drawable.ConstantState cached = ICONS.get(pkg);
        if (cached != null) return cached.newDrawable(activity.getResources());
        android.graphics.drawable.Drawable d = activity.getPackageManager().getApplicationIcon(pkg);
        android.graphics.drawable.Drawable.ConstantState state = d.getConstantState();
        if (state != null) ICONS.put(pkg, state);
        return d;
    }
    boolean open() { return page != Page.NONE; }

    /** 清掉进程级的图标缓存：回到前台时（图标可能换了），以及 Activity 销毁 / 内存紧张时（补检视 n6）。 */
    static void clearIconCache() {
        synchronized (ICONS) {
            iconGen++;
            ICONS.clear();
        }
    }

    /** 与 ICONS 同锁。后台任务开始时记下代次，写回时若缓存已清理就丢弃旧结果（m5）。 */
    private static int iconGen;

    void resume() {
        resumed = true;
        selectedLoaded = false;
        clearIconCache();
        shizuku.addListener(listener);
        engine().addListener(engineListener);
        if (test == null) com.jinyule.mirror.sender.a11y.A11yAssist.get(activity).addListener(assistListener);
        autoPrepared = null;
        if (test == null && sdk() >= 31 && VdBuiltinUi.enabled()) {
            // 通知能不能用：带 Activity 读一次、回报引擎并缓存（P5a 永久拒绝要 Activity 才分得出；m9 不在每次重画时读）
            engine().refreshNotif();
        }
        if (test == null && single()) autoPrepare(route(), VdBuiltinActions.Trigger.FOREGROUND);
        // 回到配对那一步：10 分钟滑动窗口重新计时（§12.10.6 P4）
        if (test == null && page == Page.BUILTIN && builtin.flow != null
                && builtin.currentStep(builtinModel()) == VdSetupFlow.Step.PAIR) engine().touchPairing();
        // 镜投回到前台就收起小窗。配对成功的返回不用等刚进小窗的过渡期（§3.3）。
        if (test == null && (QrPairPipActivity.returningAfterPairing()
                || android.os.SystemClock.elapsedRealtime() - pipLaunchedAt > PIP_SETTLE_MS)) {
            QrPairPipActivity.closeIfOpen();
        }
        if (test == null) {
            // B7：回到前台复查一次（binder 断了但死亡通知没送到时按断开处理，顺带刷新授权），再记下回到前台的时间。
            // 复查在后台线程做，结果经监听回来（复检 R3）
            shizuku.recheck();
            shizuku.watch().resumed(shizuku.now());
        }
        statusChanged();
    }

    void pause() {
        resumed = false;
        shizuku.removeListener(listener);
        engine().removeListener(engineListener);
        if (test == null) com.jinyule.mirror.sender.a11y.A11yAssist.get(activity).removeListener(assistListener);
        main.removeCallbacks(tick);
    }

    void save(Bundle out) {
        out.putString("vdPage", page.name());
        out.putString("vdPairParent", pairParent.name());
        if (test == null && guide()) {
            // 检视 m1：进程被回收后恢复未完成的引导，带上这次尝试的起点
            out.putLong("vdTryAt", shizuku.watch().tryAt());
            out.putInt("vdTries", shizuku.watch().tries());
            out.putInt("vdPairMark", pairMark);
            out.putString("vdProcess", PROCESS);
        }
        out.putBoolean("vdFromOptions", fromOptions);
        if (page == Page.BUILTIN && builtin.flow != null) {
            out.putString("vdFlow", builtin.flow.name());
            out.putBoolean("vdWdAck", builtin.wdAck);
            out.putBoolean("vdRepairAgain", builtin.repairAgain);
            // 检视 M3「相关」：和 repairAgain 一起存，配对期间被回收后恢复，配好了也能清掉 repairAgain
            out.putBoolean("vdRepairSeen", builtin.repairSessionSeen);
            out.putBoolean("vdRepairVoluntary", builtin.repairVoluntary);
            out.putBoolean("vdCodeChosen", builtin.codeChosen);
            out.putBoolean("vdPairingInteracted", builtin.pairingInteracted);
        }
        saveTarget(out, "vdPrep", prepTarget);
        if (prepTarget != null) out.putBoolean("vdPrepRetried", prepRetried);
        saveTarget(out, "vd", next);
        if (search != null) out.putString("vdSearch", search.getText().toString());
    }

    private static void saveTarget(Bundle out, String prefix, Target target) {
        if (target == null) return;
        out.putString(prefix + "Host", target.host);
        out.putString(prefix + "Name", target.name);
        out.putInt(prefix + "Port", target.port);
        out.putString(prefix + "TvId", target.tvId);
    }

    private static Target readTarget(Bundle state, String prefix) {
        String host = state.getString(prefix + "Host");
        return host == null ? null : Target.of(state.getString(prefix + "Name"), host, state.getInt(prefix + "Port"))
                .withId(state.getString(prefix + "TvId"));
    }

    void restore(Bundle state) {
        Target saved = readTarget(state, "vd");
        if (saved != null) next = saved;
        fromOptions = state.getBoolean("vdFromOptions");
        page = Page.valueOf(state.getString("vdPage", Page.NONE.name()));
        pairParent = Page.valueOf(state.getString("vdPairParent", Page.NONE.name()));
        if (test == null && guide()) {
            shizuku.watch().restoreTry(state.getLong("vdTryAt", -1), state.getInt("vdTries", 0), shizuku.now());
            // 复检 R2：同一进程沿用进页时的计数（重建期间收到的 binder 还算「这期间起来过」）；新进程里收到的
            // binder 都是保存以后的事，从 0 比（收到过活的 → 回原页按启动判定显示；没收到过 → 留在配对页）
            pairMark = PROCESS.equals(state.getString("vdProcess")) ? state.getInt("vdPairMark", 0) : 0;
        }
        Target prep = readTarget(state, "vdPrep");
        if (prep != null) {
            prepTarget = prep;
            prepRetried = state.getBoolean("vdPrepRetried");
            main.removeCallbacks(prepGiveUp);
            main.postDelayed(prepGiveUp, PREP_WAIT_MS);
        }
        if (page == Page.BUILTIN) {
            String flow = state.getString("vdFlow");
            if (flow == null) {
                page = Page.NONE;
                return;
            }
            builtin.open(VdSetupFlow.Flow.valueOf(flow));
            builtin.wdAck = state.getBoolean("vdWdAck");
            builtin.repairAgain = state.getBoolean("vdRepairAgain");
            builtin.repairSessionSeen = state.getBoolean("vdRepairSeen");
            builtin.repairVoluntary = state.getBoolean("vdRepairVoluntary");
            builtin.codeChosen = state.getBoolean("vdCodeChosen");
            builtin.pairingInteracted = state.getBoolean("vdPairingInteracted");
            builtin.render(builtinModel());
            return;
        }
        if (page == Page.APPS || page == Page.LIVE_APPS) renderApps(state.getString("vdSearch", ""));
        else if (page == Page.PAIR) renderPair();
        else renderSetup(snapshot());
    }

    /** 当前开着的是 Shizuku 引导（第一次设置、重新激活、配对页）。 */
    private boolean guide() {
        return page == Page.SETUP || page == Page.REACTIVATE || page == Page.PAIR;
    }

    /** 关掉整个覆盖层（不管开了几层）；夹具切换用（检视 m5），用户按返回仍只退一层。 */
    void closeAll() {
        if (page == Page.NONE) return;
        close();
        activity.refreshStatus();
    }

    void test(TestExtras.VdCase sample) {
        closeAll();
        if (testDialog != null) {
            testDialog.dismiss();
            testDialog = null;
        }
        test = sample;
        fixture = null;
        prepTarget = null;
        if (sample == null) return;
        fixture = VdSetupFixtures.of(sample, activity.vdReason());
        if (fixture != null) {
            if (fixture.options) activity.showVdOptions();
            if (fixture.open != null) {
                openBuiltin(fixture.open, false, fixture.fromStart ? TestExtras.TV : null);
                builtin.wdAck = fixture.wdAck;
                builtin.codeChosen = fixture.codeChosen;
                builtin.invalidate();
                builtin.render(builtinModel());
            }
            if (fixture.prepTarget) prepTarget = TestExtras.TV;
            if (fixture.manual) activity.root().post(() -> {
                if (test == sample) openManual();
            });
            if (fixture.qrPick) activity.root().post(() -> {
                if (test == sample) pickQrTv();
            });
            if (fixture.pip) {
                // V67：小窗读这个夹具的假引擎（只在 debug 夹具里）
                QrPairPipActivity.testEngine = fixture.engine;
                QrPairPipActivity.testNow = fixture.clock;
                QrPairPipActivity.launch(activity);
            }
            return;
        }
        switch (sample) {
            case V01, V02 -> activity.showVdOptions();
            case V05, V06, V07, V08, V09, V10, V31, V36 -> {
                setup(false, false, null);
                if (sample == TestExtras.VdCase.V08) {
                    testDialog = new AlertDialog.Builder(activity).setTitle(Copy.VD_TEST_GRANT_TITLE)
                            .setMessage(Copy.VD_TEST_GRANT_BODY)
                            .setPositiveButton(Copy.VD_TEST_ALLOW, null)
                            .setNegativeButton(Copy.VD_TEST_DENY, null).show();
                }
            }
            case V11, V32, V33, V34, V35 -> {
                setup(true, false, null);
                if (sample == TestExtras.VdCase.V34) openPair();
            }
            case V12, V13, V14 -> openApps(false, null, sample == TestExtras.VdCase.V13 ? Copy.VD_TEST_QUERY
                    : sample == TestExtras.VdCase.V14 ? Copy.VD_TEST_NO_QUERY : "");
        }
    }

    boolean back() {
        if (page == Page.NONE) return false;
        // 内置页返回 = 回首页，选择不变；配对码会话不取消（§12.10.4）。二维码会话开着时返回 = 取消：电视马上撤码、
        // 手机撤通知（协调者 12-19 裁定 5；离开镜投去系统设置、进画中画不经过这里，不算取消）
        if (page == Page.BUILTIN && test == null) {
            VdBuiltinUi.Pair p = engine().state().pair;
            if (p.qr() && p.live()) {
                engine().cancelPairing();
                QrPairPipActivity.closeIfOpen();
            }
        }
        if (page == Page.PAIR) leavePairPage();
        else close();
        activity.refreshStatus();
        return true;
    }

    /** 配对页回到进来的那一页（第一次设置 / 重新激活）；没有上级才回首页。 */
    private void leavePairPage() {
        if (pairParent == Page.SETUP || pairParent == Page.REACTIVATE) {
            page = pairParent;
            drawnState = null;
            renderSetup(snapshot());
        } else close();
    }

    void close() {
        if (search != null) {
            activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(), 0);
            search = null;
        }
        // 检视 m1：离开引导，这次启动尝试作废（再进来不显示旧结论）
        if (test == null && guide()) shizuku.watch().cancelTry();
        if (page == Page.BUILTIN) {
            builtin.forget();
            // 检视 m1：离开内置页，看过的配对结果清掉（会话开着、正在准备助手时不动）
            engine().acknowledgePairing();
        }
        page = Page.NONE;
        pairParent = Page.NONE;
        main.removeCallbacks(tick);
        pageRoot = null;
        appsGen++;
        iconWaiters.clear();
        next = null;
        fromOptions = false;
        drawnState = null;
        activity.showVdOverlay(null);
    }

    void start(Target target) {
        ShizukuClient.Snapshot s = snapshot();
        if (wantsSingle() && VdUi.supported(sdk())) {
            Route r = new Inputs(s).route;
            if (r == Route.NO_WIRELESS) {
                // 这台手机没有无线调试，带用户去「投什么」改投整个屏幕，面板已打开时也要提示。
                activity.showVdOptions();
                activity.showSnack(CopyHome.HM_APP_CANT, "info", 4000);
                return;
            }
            if (r != Route.SHIZUKU_LEGACY) {
                startBuiltin(target, r);
                return;
            }
        }
        startLegacy(target, false, s);
    }

    /** M3：确认期间暂存目标，稳定后自动继续，又停了留在引导页重试。提醒里改投时到真正开始才记下投法。 */
    private void startLegacy(Target target, boolean fromReminder, ShizukuClient.Snapshot s) {
        VdUi.App app = selected();
        switch (VdUi.start(fromReminder || single(), sdk(), s.status, wasReady(), app != null, s.phase)) {
            case SCREEN -> activity.beginStart(target, null);
            case APP -> {
                if (fromReminder) startApp(target, app);
                else activity.beginStart(target, app);
            }
            case PICK_APP -> openApps(false, target, "");
            case REACTIVATE -> setup(true, fromReminder, target);
            case SETUP -> setup(false, fromReminder, target);
        }
    }

    /** §12.10.2「路线 → 界面」里点「开始投屏」那一列；§12.5「开始」第 1 条：选路不是 READY 时不直接开始。 */
    private void startBuiltin(Target target, Route r) {
        if (r.ready()) {
            prepTarget = null;
            continueCast(target);
            return;
        }
        if (r.preparing() || r == Route.LAUNCH_FAILED && !prepRetried) {
            // 先准备（LAUNCH_FAILED 时先自动再试一轮），就绪后接着连这台电视
            prepRetried = r == Route.LAUNCH_FAILED;
            prepSawLaunching = r == Route.PREPARING;
            prepTarget = target;
            main.removeCallbacks(prepGiveUp);
            if (test == null) main.postDelayed(prepGiveUp, PREP_WAIT_MS);
            if (test == null && r != Route.PREPARING) {
                autoPrepared = r;
                engine().prepare(VdBuiltinActions.Trigger.START_CAST);
            }
            activity.refreshStatus();
            return;
        }
        VdSetupFlow.Flow flow = VdSetupFlow.flowFor(r);
        if (flow != null) openBuiltin(flow, false, target);
    }

    /** 点了开始在等准备：就绪就接着开始；这一轮又失败了进 V49 一步页；要用户做一步时进对应的页。 */
    private void followPreparing(Route r) {
        if (prepTarget == null || page != Page.NONE || test != null) return;
        Target target = prepTarget;
        if (r.preparing()) {
            if (r == Route.PREPARING) {
                prepSawLaunching = true;
                return;
            }
            // 集成检视 M2：这一轮已经开始过、引擎又空闲了，路线却还是「可以启动」（没报失败）：不再等，进 V49
            if (!prepSawLaunching) return;
            giveUpPreparing(target, VdSetupFlow.Flow.FAILED);
            return;
        }
        if (r == Route.LAUNCH_FAILED && !prepSawLaunching) return; // 再试的那一轮还没开始
        prepTarget = null;
        prepRetried = false;
        if (r.ready()) continueCast(target);
        else {
            VdSetupFlow.Flow flow = VdSetupFlow.flowFor(r);
            if (flow != null) openBuiltin(flow, false, target);
        }
    }

    private void prepTimedOut() {
        if (prepTarget == null || page != Page.NONE || test != null) return;
        if (activity.isFinishing() || activity.isDestroyed()) return;
        Route r = route();
        if (r.ready()) {
            followPreparing(r);
            return;
        }
        VdSetupFlow.Flow flow = VdSetupFlow.flowFor(r);
        giveUpPreparing(prepTarget, flow != null ? flow : VdSetupFlow.Flow.FAILED);
    }

    private void giveUpPreparing(Target target, VdSetupFlow.Flow flow) {
        prepTarget = null;
        prepRetried = false;
        main.removeCallbacks(prepGiveUp);
        openBuiltin(flow, false, target);
        activity.refreshStatus();
    }

    void reactivate() {
        ShizukuClient.Snapshot s = snapshot();
        setup(VdUi.start(true, sdk(), s.status, true, true, s.phase) == VdUi.Start.REACTIVATE, false, null);
    }

    void selectScreen() {
        // 正等着助手准备好接着投 App 时改成了整个屏幕：不等了
        prepTarget = null;
        prepRetried = false;
        main.removeCallbacks(prepGiveUp);
        if (test == null) VdUi.setSingle(activity, false);
        activity.refreshStatus();
    }

    /** 两条路径都先处理未完成的引导。已有选择时再点一次，首页不动，投屏中换 App。 */
    private void selectSingle(Runnable again) {
        if (test != null || !VdUi.supported(sdk())) return;
        ShizukuClient.Snapshot s = snapshot();
        Route r = new Inputs(s).route;
        if (r.disabled()) return;
        VdUi.App app;
        if (r == Route.SHIZUKU_LEGACY) {
            app = selected();
            VdUi.Start start = VdUi.start(true, sdk(), s.status, wasReady(), app != null, s.phase);
            if (start == VdUi.Start.SETUP || start == VdUi.Start.REACTIVATE) {
                activity.closeVdOptionsNow();
                setup(start == VdUi.Start.REACTIVATE, true, null);
                return;
            }
        } else {
            // §12.10.2：已配对时自动准备；LAUNCH_FAILED 等点开始再重试。
            if (r != Route.SETUP) {
                autoPrepared = null;
                autoPrepare(r, VdBuiltinActions.Trigger.PICK_APP);
            }
            VdSetupFlow.Flow flow = selectionFlow(r);
            if (flow != null) {
                activity.closeVdOptionsNow();
                openBuiltin(flow, true, null);
                return;
            }
            app = selected();
        }
        if (app == null) {
            activity.closeVdOptionsNow();
            openApps(false, null, "");
        } else if (VdUi.single(activity)) {
            again.run();
        } else {
            VdUi.setSingle(activity, true);
            activity.refreshStatus();
        }
    }

    private static VdSetupFlow.Flow selectionFlow(Route r) {
        return r == Route.LAUNCH_FAILED ? null : VdSetupFlow.flowFor(r);
    }

    /** 同 {@link #canSingle()}，给没有首页的入口（快捷图标）用。 */
    static boolean canSingle(android.content.Context ctx) {
        int sdk = Build.VERSION.SDK_INT;
        if (!VdUi.supported(sdk)) return false;
        VdBuiltinUi.State state = VdBuiltinUi.enabled() ? VdBuiltinUi.from(
                com.jinyule.mirror.sender.vd.builtin.VdBuiltin.get(ctx.getApplicationContext()).snapshot(), null) : LEGACY.state();
        ShizukuClient client = ShizukuClient.get(ctx);
        ShizukuClient.Snapshot s = client.snapshot(client.now());
        // Wi‑Fi、开发者选项这些只决定要不要先设置，不影响能不能用
        return !VdRoute.of(VdBuiltinUi.input(sdk, VdBuiltinUi.enabled(), state,
                new VdBuiltinUi.Sys(true, true, VdRoute.Wd.ON), s.status, s.phase)).disabled();
    }

    /** 这台手机能不能只投一个 App（Android 10 及以下、没有无线调试的不能）。 */
    boolean canSingle() {
        return VdUi.supported(sdk()) && !route().disabled();
    }

    /** 提醒中改投单个 App，等设置和选 App 完成再接着投原电视。中途退出仍投整个屏幕。 */
    void startSingle(Target target) {
        ShizukuClient.Snapshot s = snapshot();
        Route r = VdUi.supported(sdk()) ? new Inputs(s).route : Route.UNSUPPORTED;
        if (r.disabled()) {
            // 冷启动时状态可能尚未拼好。现在才知道不能单独投，不算提醒过。
            ScreenCastReminder.forget(activity);
            activity.showSnack(CopyHome.HM_APP_CANT, "info", 4000);
        } else if (r == Route.SHIZUKU_LEGACY) {
            startLegacy(target, true, s);
        } else {
            VdSetupFlow.Flow flow = selectionFlow(r);
            if (flow != null) openBuiltin(flow, true, target);
            else startBuiltin(target, r);
        }
    }

    /** 首页「投什么」两张卡要不要重画。 */
    List<Object> homeKey() {
        VdUi.App app = selected();
        List<Object> key = new ArrayList<>(optionKey());
        key.add(app == null ? null : app.label);
        return key;
    }

    /** 首页两张卡与投屏中面板共用动作。只展示当前手机支持的能力，不支持时写原因。 */
    View homeChoices(Runnable refresh) {
        boolean single = single();
        LinearLayout body = ui.vbox();
        HomePanels.Choice screen = new HomePanels.Choice();
        screen.title = CopyHome.HM_SCREEN;
        screen.icon = ui.iconBox("phone", !single, false);
        screen.selected = !single;
        screen.plain = new String[] {CopyHome.HM_SCREEN_ALL, CopyHome.HM_SCREEN_COST};
        body.addView(HomePanels.choice(ui, screen, v -> {
            selectScreen();
            refresh.run();
        }), PhoneUi.fillW());

        VdUi.App app = selected();
        Inputs inputs = VdUi.supported(sdk()) ? new Inputs(snapshot()) : null;
        Route r = inputs == null ? Route.UNSUPPORTED : inputs.route;
        HomePanels.Choice one = new HomePanels.Choice();
        one.title = Copy.VD_OPT_APP;
        one.selected = single;
        one.disabled = r.disabled();
        one.icon = app != null && !one.disabled ? icon(app, single) : ui.iconBox("vd", single && !one.disabled, false);
        if (one.disabled) {
            one.state = r == Route.UNSUPPORTED ? VdUi.optionState(sdk(), status(), wasReady(), app)
                    : VdSetupFlow.optionState(r, app, false);
        } else {
            one.good = VdUi.lockMayStop(sdk()) ? new String[] {CopyHome.HM_APP_FREE, CopyHome.HM_APP_PRIVATE}
                    : new String[] {CopyHome.HM_APP_FREE, CopyHome.HM_APP_LOCK, CopyHome.HM_APP_PRIVATE};
            if (app != null) one.picked = Copy.f(single ? CopyHome.HM_APP_PICKED : CopyHome.HM_APP_LAST, app.label);
            homeState(one, inputs, app);
        }
        body.addView(HomePanels.choice(ui, one, v -> {
            // 卡大、容易误点，下面又有「换一个 App」：已经选着就不动
            selectSingle(() -> { });
            refresh.run();
        }), ui.fillW(10));

        PhoneUi.Flow links = new PhoneUi.Flow(activity, ui.dp(8), 0);
        optionLinks(links, r, app);
        if (links.getChildCount() > 0) {
            // 链接的触摸区有 48 dp 高，下面的留白收一点，和别的区块间距一致
            LinearLayout.LayoutParams p = PhoneUi.fillW();
            p.bottomMargin = -ui.dp(14);
            body.addView(links, p);
        }
        return body;
    }

    /** 状态行：选着单独投时写还差什么；没选它时只写「第一次要设置」（其余的点了自然会带过去，不占地方）。 */
    private void homeState(HomePanels.Choice one, Inputs inputs, VdUi.App app) {
        Route r = inputs.route;
        ShizukuClient.Snapshot s = inputs.z;
        if (builtinUi(r)) {
            if (!r.ready() && (one.selected || r == Route.SETUP)) {
                one.state = VdSetupFlow.rowSub(r, sdk(), inputs.state.helper.launching());
                one.stateAmber = VdSetupFlow.rowAmber(r);
                return;
            }
        } else if (one.selected && s.phase == ShizukuStartWatch.Phase.CONFIRMING) {
            one.state = Copy.VD_STATE_CONFIRMING;
            return;
        } else if (VdUi.needsShizuku(s.status) && (one.selected || !wasReady())) {
            one.state = VdUi.rowSub(sdk(), s.status, wasReady());
            one.stateAmber = true;
            return;
        }
        if (one.selected && app == null) {
            one.state = Copy.VD_NO_SELECTED_APP;
            one.stateAmber = true;
        }
    }

    /** 「投什么」面板要不要重画（和 {@link #options} 用同样的输入，一份快照）。 */
    List<Object> optionKey() {
        VdUi.App app = selected();
        Inputs inputs = new Inputs(snapshot());
        ShizukuClient.Snapshot s = inputs.z;
        return java.util.Arrays.asList(single(), sdk(), s.status, s.phase == ShizukuStartWatch.Phase.CONFIRMING,
                wasReady(), app == null ? null : app.pkg, inputs.route, inputs.state.helper.launching());
    }

    View options(Runnable refresh, Runnable done) {
        LinearLayout body = ui.vbox();
        boolean single = single();
        body.addView(option(false, !single, null, false, () -> { selectScreen(); refresh.run(); }), PhoneUi.fillW());
        VdUi.App app = selected();
        // 复检 M3：副文按同一份快照，收到 binder 还在确认时不说「已设置好」
        ShizukuClient.Snapshot s = snapshot();
        Inputs inputs = VdUi.supported(sdk()) ? new Inputs(s) : null;
        Route r = inputs == null ? Route.UNSUPPORTED : inputs.route;
        // 投屏中的面板里，已经选着时再点一次 = 换 App
        Runnable pick = () -> {
            selectSingle(this::changeApp);
            refresh.run();
        };
        if (builtinUi(r)) {
            body.addView(builtinOption(r, single, app, inputs.state.helper.launching(), pick), ui.fillW(10));
        } else {
            String state = VdUi.optionState(sdk(), s.status, s.phase, wasReady(), app);
            boolean settled = s.status.ready() && s.phase != ShizukuStartWatch.Phase.CONFIRMING;
            body.addView(option(true, single, state, settled, pick), ui.fillW(10));
        }
        optionLinks(body, r, app);
        body.addView(ui.btn2(Copy.VD_DONE, false, v -> done.run()), ui.fillW(14));
        return body;
    }

    /** 选过 App 后仍能直接换一个，首页 Flow 使用自己的布局参数，面板链接按内容宽度排列。 */
    private void optionLinks(android.view.ViewGroup out, Route r, VdUi.App app) {
        if (VdUi.changeAppLink(r, app)) {
            addLink(out, ui.link(Copy.VD_OPT_CHANGE_APP, "apps", true, false, v -> changeApp()));
        }
        if (VdHelperUi.entryVisible(sdk(), activity.vdHelper().actions().snapshot().romBlocked)) {
            addLink(out, activity.vdHelper().entryLink());
        }
    }

    private void addLink(android.view.ViewGroup out, View link) {
        if (out instanceof LinearLayout) out.addView(link, PhoneUi.wrap());
        else out.addView(link);
    }

    /** 关面板再换 App。投屏中立即切换，否则只设为单独投并回首页。 */
    private void changeApp() {
        activity.closeVdOptionsNow();
        openApps(activity.vdLive() != null, null, "");
    }

    /** 用 12+ 内置路径的文案（内置可用、并且不是走原 Shizuku 流程）。 */
    boolean builtinUi(Route r) {
        return r == Route.NO_WIRELESS || sdk() >= 31 && engine().available() && r != Route.SHIZUKU_LEGACY
                && r != Route.UNSUPPORTED;
    }

    /** 12+ 内置路径上的单独投选项（§12.10.2：状态行按路线换；没有无线调试时置灰）。 */
    private View builtinOption(Route r, boolean selected, VdUi.App app, boolean busy, Runnable click) {
        return option(true, selected, VdSetupFlow.optionState(r, app, busy), r.ready(), click, !r.disabled(),
                VdSetupFlow.optionDesc(sdk()), VdSetupFlow.optionIcon(r, busy), r.preparing() ? ui.c.text2 : ui.c.amberText);
    }

    private View option(boolean app, boolean selected, String state, boolean done, Runnable click) {
        boolean enabled = !app || VdUi.supported(sdk());
        String desc = app ? VdUi.lockMayStop(sdk()) ? Copy.VD_OPT_APP_DESC_A12 : Copy.VD_OPT_APP_DESC
                : Copy.VD_OPT_SCREEN_DESC;
        String icon = done ? "check" : Copy.VD_STATE_REACT.equals(state) ? "power" : "info";
        return option(app, selected, state, done, click, enabled, desc, icon, ui.c.amberText);
    }

    private View option(boolean app, boolean selected, String state, boolean done, Runnable click, boolean enabled,
            String desc, String icon, int stateColor) {
        LinearLayout row = ui.topRow();
        row.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        row.addView(ui.iconBox(app ? "vd" : "phone", selected, false));
        LinearLayout texts = ui.vbox();
        texts.addView(ui.text(app ? Copy.VD_OPT_APP : Copy.VD_OPT_SCREEN, PhoneType.ROW_TITLE, ui.c.text1));
        texts.addView(ui.text(desc, PhoneType.HELP, ui.c.text2), ui.fillW(2));
        if (state != null) {
            // dev-verify-4 D1：Android 10 置灰时（.st.mute）不带图标、字重 500；有图标时图标对齐首行
            TextView label = ui.text(state, enabled ? PhoneType.VD_STATE : PhoneType.VD_STATE_MUTE,
                    enabled ? stateColor : ui.c.text3);
            LinearLayout line = statusLine(label, enabled ? ui.icon(icon, 14, stateColor) : null, 5);
            texts.addView(line, ui.fillW(8));
        }
        row.addView(texts, ui.weight1(12, 8));
        row.addView(ui.radio(selected));
        row.setSelected(selected);
        row.setEnabled(enabled);
        row.setAlpha(enabled ? 1f : .62f);
        if (enabled) ui.clickable(row, ui.rect(selected ? ui.c.amberSoft : ui.c.bg, 14,
                selected ? ui.c.amber : ui.c.line2, selected ? 2 : 1), 14, v -> click.run());
        else row.setBackground(ui.rect(ui.c.bg, 14, ui.c.line2, 1));
        return row;
    }

    /** 14 dp 图标对齐首行，长状态自然换行。 */
    LinearLayout statusLine(TextView label, View icon, int gap) {
        LinearLayout line = ui.topRow();
        if (icon != null) {
            LinearLayout.LayoutParams ip = square(14);
            ip.topMargin = Math.max(0, Math.round((label.getLineHeight() - ui.dp(14)) / 2f));
            ip.rightMargin = ui.dp(gap);
            line.addView(icon, ip);
        }
        line.addView(label, PhoneUi.weight1());
        return line;
    }

    View icon(VdUi.App app, boolean selected) { return icon(app, selected, false); }

    /** @param async 没缓存时先放空图标框，图标在后台读（选 App 页，WP-V-verify §7.3 第 2 条）。 */
    private View icon(VdUi.App app, boolean selected, boolean async) {
        FrameLayout box = ui.iconBox(app == null ? "phone" : "vd", selected, false);
        if (app == null) return box;
        android.graphics.drawable.Drawable.ConstantState cached = ICONS.get(app.pkg);
        if (async && test == null && cached == null) {
            // 读图标期间先藏起默认图标（只留空框），读不到时再显示出来（补检视 n5）
            box.getChildAt(0).setVisibility(View.INVISIBLE);
            iconWaiters.computeIfAbsent(app.pkg, k -> new ArrayList<>()).add(box);
            iconTarget = new java.lang.ref.WeakReference<>(this);
            if (ICON_LOADING.add(app.pkg)) loadIcon(activity.getApplicationContext(), app.pkg);
            return box;
        }
        try {
            showIcon(box, appIcon(app.pkg));
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            if (test != null) {
                TextView letter = ui.text(app.label.substring(0, 1), PhoneType.ROW_TITLE, ui.c.text1);
                letter.setGravity(Gravity.CENTER);
                box.removeAllViews();
                box.addView(letter, new FrameLayout.LayoutParams(-1, -1));
            }
        }
        return box;
    }

    /** 后台读一个包名的图标，读完交给 {@link #iconTarget} 当前页面里还在等这个包名的框。 */
    private static void loadIcon(android.content.Context app, String pkg) {
        android.content.pm.PackageManager pm = app.getPackageManager();
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        int gen;
        synchronized (ICONS) {
            gen = iconGen;
        }
        ICON_LOADER.execute(() -> {
            android.graphics.drawable.Drawable.ConstantState state = ICONS.get(pkg);
            android.graphics.drawable.Drawable d = null;
            if (state == null) {
                try {
                    d = pm.getApplicationIcon(pkg);
                    state = d.getConstantState();
                    if (state != null) {
                        synchronized (ICONS) {
                            if (gen == iconGen) ICONS.put(pkg, state);
                        }
                    }
                } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
                    d = null;
                }
            }
            android.graphics.drawable.Drawable.ConstantState loadedState = state;
            android.graphics.drawable.Drawable loaded = d;
            main.post(() -> {
                ICON_LOADING.remove(pkg);
                VdPages pages = iconTarget.get();
                if (pages != null) pages.iconLoaded(pkg, loadedState, loaded);
            });
        });
    }

    private void iconLoaded(String pkg, android.graphics.drawable.Drawable.ConstantState state,
                            android.graphics.drawable.Drawable d) {
        List<FrameLayout> boxes = iconWaiters.remove(pkg);
        if (boxes == null) return;
        for (FrameLayout box : boxes) {
            if (state != null) showIcon(box, state.newDrawable(activity.getResources()));
            else if (d != null) showIcon(box, d);
            else if (box.getChildCount() > 0) box.getChildAt(0).setVisibility(View.VISIBLE);
        }
    }

    private void showIcon(FrameLayout box, android.graphics.drawable.Drawable d) {
        ImageView image = new ImageView(activity);
        image.setImageDrawable(d);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        box.removeAllViews();
        box.setClipToOutline(true);
        box.addView(image, new FrameLayout.LayoutParams(-1, -1));
    }

    /**
     * 状态可能变了：读<b>一次</b>快照，渲染、成功判定、下一次唤醒都按它来（检视 M2：不会读到 CONFIRMING 去渲染、
     * 再在另一时刻算出「不用再醒」而停在没有下一步的画面）。
     */
    private void statusChanged() {
        ShizukuClient.Snapshot s = snapshot();
        // B7：收到 binder 后稳定了才算激活过（刚启动又停了的不算）
        if (test == null && VdUi.activated(s.status, s.phase)) {
            VdUi.markReady(activity);
            activity.getPreferences(0).edit().putBoolean(PAIRED, true).apply();
        }
        if (!resumed) return;
        // 复检 R1 / R3：确认到点，或引导页马上要按「激活成功」收尾、而最新事件之后还没探活过时，请后台探活；
        // 这一次先不下结论，结果经监听回到这里，再按那时的页面和续投目标处理（页面关了就什么都不做）。
        // 探活失败 = 又停了，页面留在启动那一步给重试
        if (test == null && (s.confirmDue || guide() && VdUi.activated(s.status, s.phase) && !s.verified)) {
            shizuku.requestProbe(s.gen);
        }
        scheduleTick(s);
        boolean prepare = test == null && (single() || page == Page.BUILTIN || prepTarget != null);
        Inputs inputs = VdUi.supported(sdk()) || prepare || page == Page.BUILTIN ? new Inputs(s) : null;
        Route r = inputs == null ? Route.UNSUPPORTED : inputs.route;
        if (prepare) {
            // prepare 可能同步发布新状态。只在实际发出动作后重取输入，沿用本轮排定唤醒的 Shizuku 快照。
            if (autoPrepare(r, VdBuiltinActions.Trigger.ENVIRONMENT_CHANGED)) inputs = new Inputs(s);
            if (retryWhenCauseGone(inputs) && page == Page.BUILTIN) inputs = new Inputs(s);
        }
        followPreparing(r);
        if (page == Page.BUILTIN) {
            VdSetupPages.Model m = inputs.setupModel();
            VdSetupFlow.Flow follow = VdSetupFlow.follow(builtin.flow, m.route());
            if (follow != builtin.flow) {
                openBuiltin(follow, fromOptions, next, m);
            } else if (builtin.finished(m) && test == null) {
                builtinDone();
                return;
            } else {
                builtin.render(m);
            }
            activity.refreshStatus();
            return;
        }
        if (page == Page.PAIR && test == null && VdUi.leavePair(s.received, pairMark)
                && (pairParent == Page.SETUP || pairParent == Page.REACTIVATE)) {
            // 检视 M5：配对页开着的这段时间 Shizuku 起来过（哪怕马上又停了）：配对是通的，回到进来的那一页，
            // 由那一页按这次尝试的结论展开启动那一步（又停了 → V33 / 第 4 步重试）
            activity.getPreferences(0).edit().putBoolean(PAIRED, true).apply();
            page = pairParent;
            drawnState = null;
        }
        if (page == Page.SETUP || page == Page.REACTIVATE) {
            if (test == null && VdUi.activated(s.status, s.phase) && s.verified
                    && (next != null || page == Page.REACTIVATE)) {
                Target continuation = next;
                boolean react = page == Page.REACTIVATE;
                boolean pick = fromOptions && selected() == null;
                if (fromOptions && selected() != null) VdUi.setSingle(activity, true);
                close();
                if (react) activity.showSnack(Copy.VD_SNACK_REACTIVATED, "check", 3000);
                if (continuation != null) continueCast(continuation);
                else if (pick) openApps(false, null, "");
            } else {
                renderSetup(s);
            }
        }
        activity.refreshStatus();
    }

    /** M2：前台按快照排唤醒，至少 1 ms。边界上阶段未变则按新快照再排，不能漏掉唯一一次唤醒。 */
    private void scheduleTick(ShizukuClient.Snapshot s) {
        scheduleTick(main, tick, s, test == null && resumed);
    }

    static void scheduleTick(android.os.Handler main, Runnable tick, ShizukuClient.Snapshot s, boolean active) {
        main.removeCallbacks(tick);
        if (active && s.recheckIn >= 0) main.postDelayed(tick, Math.max(1, s.recheckIn));
    }

    private void setup(boolean react, boolean fromOptions, Target continuation) {
        page = react ? Page.REACTIVATE : Page.SETUP;
        this.fromOptions = fromOptions;
        next = continuation;
        drawnState = null;
        renderSetup(snapshot());
    }

    private boolean flag(String name) { return Settings.Global.getInt(activity.getContentResolver(), name, 0) == 1; }

    private void renderSetup(ShizukuClient.Snapshot s) {
        if (page != Page.SETUP && page != Page.REACTIVATE) return;
        int current;
        boolean react = page == Page.REACTIVATE;
        boolean wireless = flag("adb_wifi_enabled");
        // 检视 m2：用过单独投的人后来关了开发者选项，重新激活页先带他打开开发者选项
        boolean developer = test != null || flag(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED);
        ShizukuStatus status = s.status;
        ShizukuStartWatch.Phase phase = s.phase;
        boolean denied = status == ShizukuStatus.PERMISSION_DENIED || test == null && shizuku.lastPermissionDenied();
        // 检视 m6：只认新版「配对好了」或本进程实际收到过 binder，不认旧版「去过设置」
        boolean paired = test == null && (activity.getPreferences(0).getBoolean(PAIRED, false) || s.received > 0);
        if (test != null) current = test.setupStep();
        else if (react) current = VdUi.reactDisplay(VdUi.reactStep(status, developer, wireless, phase), developer);
        else current = VdUi.setupStep(status, developer, paired, phase);
        Object state = java.util.Arrays.asList(page, current, denied, status, phase, developer, s.tries, names);
        if (Objects.equals(state, drawnState)) return;
        drawnState = state;

        LinearLayout content = page(react ? Copy.VD_REACT_TITLE : Copy.VD_SETUP_TITLE);
        if (current == 0) {
            content.addView(lead(VdUi.supported(sdk()) ? Copy.VD_OLD_LEAD
                    : VdUi.optionState(sdk(), status, false, null)), PhoneUi.fillW());
            if (VdUi.supported(sdk())) {
                LinearLayout group = steps();
                step(group, 1, 1, false, Copy.VD_OLD_STEP_TITLE, Copy.VD_OLD_STEP_BODY, Copy.VD_OLD_STEP_BTN, this::download);
                content.addView(group, ui.fillW(16));
            }
            return;
        }
        if (!react && current == 6) {
            content.addView(okCard(Copy.VD_OK_TITLE, Copy.VD_OK_BODY), ui.fillW(8));
            content.addView(ui.tip("shield", Copy.VD_OK_SCOPE), ui.fillW(12));
            dockButton(VdSetupFlow.doneCta(false, selected()), this::setupDoneAction);
            return;
        }

        content.addView(lead(react ? Copy.VD_REACT_LEAD : Copy.VD_SETUP_LEAD), PhoneUi.fillW());
        LinearLayout group = steps();
        int start = react ? (developer ? 2 : 3) : 4;
        if (react) {
            if (!developer) settingsStep(group, 1, current, true);
            settingsStep(group, start - 1, current, false);
        } else {
            step(group, 1, current, false, Copy.VD_STEP1_TITLE, Copy.VD_STEP1_BODY, Copy.VD_STEP1_BTN, this::download);
            settingsStep(group, 2, current, true);
            // B7：配对单独一页，第 3 步只负责把人带过去
            step(group, 3, current, false, Copy.VD_STEP3_TITLE, Copy.VD_STEP3_BODY, Copy.VD_STEP3_BTN, this::openPair);
        }
        startStep(group, start, current, phase, react ? Copy.VD_REACT2_TITLE : Copy.VD_STEP4_TITLE);
        if (!react || current == start + 1) grantStep(group, start + 1, current, denied, this::grantShizuku);
        content.addView(group, ui.fillW(16));
        // B7：重新激活先试启动，报错或 10 秒没起来再突出「重新配对」。
        if (VdUi.showRepair(phase) && (current == start || react && current < start)) {
            content.addView(repairCard(current == start && VdUi.repairEmphasized(phase, s.tries)), ui.fillW(12));
        }
        content.addView(ui.tip("info", react ? Copy.VD_REACT_TIP : Copy.VD_SETUP_WHY), ui.fillW(12));
        if (!react) content.addView(ui.tip("shield", Copy.VD_SETUP_SCOPE), ui.fillW(10));
    }

    /** 引导段：文案里 **…** 的部分加粗、用 text1（检视 m3）。 */
    TextView lead(String value) {
        return styledLead(ui.marked(value));
    }

    TextView styledLead(CharSequence value) {
        TextView lead = ui.text(value, PhoneType.VD_LEAD, ui.c.text2);
        lead.setPadding(ui.dp(4), ui.dp(2), ui.dp(4), 0);
        return lead;
    }

    /** 步骤列表容器（§12.2 .vsteps）：左右 14，分隔线不到边。 */
    LinearLayout steps() {
        LinearLayout steps = ui.group();
        steps.setPadding(ui.dp(14), ui.dp(2), ui.dp(14), ui.dp(2));
        return steps;
    }

    LinearLayout.LayoutParams square(float dp) { return PhoneUi.lp(ui.dp(dp), ui.dp(dp)); }

    FrameLayout.LayoutParams centered(float dp) {
        return new FrameLayout.LayoutParams(ui.dp(dp), ui.dp(dp), Gravity.CENTER);
    }

    private FrameLayout badge(View icon, int size, int diameter, int color) {
        FrameLayout badge = new FrameLayout(activity);
        badge.setBackground(ui.rect(color, diameter / 2f));
        badge.addView(icon, centered(size));
        return badge;
    }

    ProgressBar spinner(int color) {
        ProgressBar spin = new ProgressBar(activity);
        spin.setIndeterminate(true);
        spin.setIndeterminateTintList(ColorStateList.valueOf(color));
        return spin;
    }

    View noticeCard(String icon, LinearLayout words) {
        LinearLayout card = ui.topRow();
        card.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
        card.setBackground(ui.rect(ui.c.surface1, 14, ui.c.amberLine, 1));
        card.addView(badge(ui.icon(icon, 16, ui.c.amberText), 16, 28, ui.c.amberSoft), square(28));
        card.addView(words, ui.weight1(10, 0));
        return card;
    }

    /** V10 设置成功和 V55 助手状态同尺寸；V55 单独分组标题和副文，以免读屏吞掉卡内按钮。 */
    View okCard(String title, String body) {
        return stateCard(title, body, null, null);
    }

    View stateCard(String title, String sub, VdHelperUi.StateCard state, Runnable action) {
        LinearLayout card = ui.topRow();
        card.setPadding(ui.dp(16), ui.dp(18), ui.dp(16), ui.dp(18));
        VdHelperUi.Badge kind = state == null ? VdHelperUi.Badge.OK : state.badge;
        card.setBackground(ui.rect(ui.c.surface1, 14, kind == VdHelperUi.Badge.OK ? ui.c.amberLine : ui.c.line, 1));
        FrameLayout icon = switch (kind) {
            case OK -> badge(ui.icon("check", 18, ui.c.ink), 18, 32, ui.c.amber);
            case ATTENTION -> badge(ui.icon("info", 18, ui.c.amberText), 18, 32, ui.c.amberSoft);
            case IDLE -> badge(ui.icon("power", 18, ui.c.text2), 18, 32, ui.c.surface2);
            case BUSY -> {
                ProgressBar spin = spinner(ui.c.amber);
                spin.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                yield badge(spin, 18, 32, ui.c.surface2);
            }
        };
        card.addView(icon, square(32));
        LinearLayout labels = ui.vbox();
        labels.addView(ui.text(title, PhoneType.VD_OK_TITLE, ui.c.text1));
        int color = state == VdHelperUi.StateCard.FAILED ? ui.c.amberText : ui.c.text2;
        if (sub != null) labels.addView(ui.text(sub, PhoneType.NOTICE_BODY, color), ui.fillW(2));
        LinearLayout words = labels;
        if (state != null) {
            labels.setScreenReaderFocusable(true);
            labels.setContentDescription(sub == null ? title : title + "。" + sub);
            words = ui.vbox();
            words.addView(labels, PhoneUi.fillW());
            button(words, state.button, state.action != VdHelperUi.CardAction.PREPARE, action);
            card.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        }
        card.addView(words, ui.weight1(12, 0));
        return card;
    }

    /** V10 已选 App 就改为单独投并回首页，未选则进入选择页。 */
    private void setupDoneAction() {
        VdUi.App app = selected();
        Target continuation = next;
        if (app == null) {
            openApps(false, continuation, "");
            return;
        }
        close();
        if (test == null) {
            VdUi.setSingle(activity, true);
            activity.showSnack(Copy.f(Copy.VD_SNACK_PICKED, app.label), "check", 3000);
            if (continuation != null) activity.beginStart(continuation, app);
        }
        activity.refreshStatus();
    }

    /** 二级页底部操作坞里的主按钮（§3.1.1 CTA：高 56、圆角 28、amber 底、ink 字）。 */
    void dockButton(String label, Runnable action) {
        if (pageRoot == null) return;
        TextView cta = ui.text(label, PhoneType.CTA, ui.c.ink);
        cta.setGravity(Gravity.CENTER);
        PhoneType.singleLine(cta);
        cta.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        ui.clickable(cta, ui.rect(ui.c.amber, 28), 28, v -> action.run());
        PhoneUi.pressScale(cta);
        LinearLayout.LayoutParams p = PhoneUi.lp(-1, ui.dp(56));
        p.leftMargin = ui.dp(20);
        p.rightMargin = ui.dp(20);
        p.topMargin = ui.dp(10);
        p.bottomMargin = ui.dp(26);
        pageRoot.addView(cta, p);
    }

    /** 两条设置路径和助手页共用序号、标题、正文和按钮。V34 一次展开全部步骤，序号用中性样式。 */
    enum Stage {
        ACTIVE, DONE, NEXT, GUIDE;

        static Stage at(int index, int current) {
            return index == current ? ACTIVE : index < current ? DONE : NEXT;
        }
    }

    LinearLayout stepWords(LinearLayout group, int index, Stage stage, boolean error, String title) {
        boolean active = stage == Stage.ACTIVE;
        boolean complete = stage == Stage.DONE;
        boolean guide = stage == Stage.GUIDE;
        LinearLayout row = ui.topRow();
        row.setPadding(0, ui.dp(14), 0, ui.dp(14));
        TextView number = ui.text(complete ? "✓" : Integer.toString(index), PhoneType.ROW_ADDR,
                guide ? ui.c.text1 : complete ? ui.c.amberText : active ? error ? ui.c.red : ui.c.ink : ui.c.text2);
        number.setGravity(Gravity.CENTER);
        number.setBackground(guide ? ui.rect(ui.c.surface2, 13)
                : ui.rect(complete ? ui.c.surface2 : active && !error ? ui.c.amber : 0, 13,
                active && error ? ui.c.red : ui.c.line2, active && !error || complete ? 0 : 1.5f));
        row.addView(number, square(26));
        LinearLayout words = ui.vbox();
        if (title != null) words.addView(stepTitle(title, active || guide));
        row.addView(words, ui.weight1(12, 0));
        group.addView(row);
        return words;
    }

    TextView stepTitle(String title, boolean active) {
        return ui.text(title, active ? PhoneType.VD_STEP_TITLE : PhoneType.VD_STEP_TITLE_DIM,
                active ? ui.c.text1 : ui.c.text2);
    }

    /** 说明 → 路径 → 补充说明 → 按钮。已完成 / 未到也要显示路径（C1、C2）。 */
    void instructions(LinearLayout words, String body, String path, String note, boolean error) {
        if (body != null) words.addView(ui.text(marked(body, error ? ui.c.red : ui.c.text1),
                PhoneType.VD_STEP_BODY, error ? ui.c.red : ui.c.text2), ui.fillW(3));
        if (path != null) words.addView(breadcrumb(path), ui.fillW(6));
        if (note != null) words.addView(ui.text(note, PhoneType.VD_STEP_NOTE, ui.c.text3), ui.fillW(2));
    }

    void button(LinearLayout out, String label, boolean primary, Runnable action) {
        if (label != null) out.addView(ui.nbtn(label, primary, v -> action.run()), ui.wrap(10));
    }

    void step(LinearLayout group, int index, int current, boolean error, String title, String body,
              String label, Runnable action) {
        boolean active = index == current;
        LinearLayout words = stepWords(group, index, Stage.at(index, current), error, title);
        if (active) {
            instructions(words, body, null, null, error);
            button(words, label, true, action);
        }
    }

    private void settingsStep(LinearLayout group, int index, int current, boolean developer) {
        boolean active = index == current;
        String title = developer ? names().text(Copy.VD_STEP2_TITLE) : Copy.VD_REACT1_TITLE;
        String body = developer ? names().text(Copy.VD_STEP2_BODY) : Copy.VD_REACT1_BODY;
        LinearLayout words = stepWords(group, index, Stage.at(index, current), false, title);
        instructions(words, active ? body : null, developer ? names().buildPath() : names().wirelessPath(),
                active && developer ? buildNote() : null, false);
        if (active) button(words, developer ? Copy.VD_STEP2_BTN : Copy.VD_REACT1_BTN, true,
                developer ? this::deviceInfo : this::wirelessDebugging);
    }

    void deviceInfo() { settings(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)); }

    /** 首次设置与重新激活共用启动判定，点按钮登记「去点启动了」（B7）。 */
    private void startStep(LinearLayout group, int index, int current, ShizukuStartWatch.Phase phase, String title) {
        step(group, index, current, index == current && VdUi.startFailed(phase), title,
                VdUi.startBody(phase), VdUi.startButton(phase), this::tryStart);
    }

    void grantStep(LinearLayout group, int index, int current, boolean denied, Runnable request) {
        step(group, index, current, denied, Copy.VD_STEP5_TITLE, denied ? Copy.VD_STEP5_DENIED : Copy.VD_STEP5_BODY,
                denied ? Copy.VD_STEP5_RETRY : Copy.VD_STEP5_BTN, request);
    }

    private void grantShizuku() {
        if (test == null) shizuku.requestPermission(REQ_SHIZUKU);
    }

    /** 跳转成功才登记尝试并开始计 10 秒。超时只表示没收到成功消息，不能推断用户没点启动。 */
    private void tryStart() {
        if (test == null) tryStart(this::statusChanged);
    }

    void tryStart(Runnable changed) {
        if (!openShizuku()) {
            activity.showSnack(Copy.VD_SNACK_NO_SHIZUKU, "alert", 4000);
            return;
        }
        shizuku.watch().tryStart(shizuku.now());
        changed.run();
    }

    /** 文案里 **…** 的部分加粗（检视 m3 的标记），加粗部分用 {@code boldColor}。 */
    CharSequence marked(String value, int boldColor) {
        VdUi.Marked marked = VdUi.marked(value);
        if (marked.bold.length == 0) return marked.text;
        SpannableString text = new SpannableString(marked.text);
        for (int i = 0; i + 1 < marked.bold.length; i += 2) {
            text.setSpan(new android.text.style.TypefaceSpan(PhoneType.SEMIBOLD), marked.bold[i], marked.bold[i + 1],
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new ForegroundColorSpan(boldColor), marked.bold[i], marked.bold[i + 1],
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return text;
    }

    /** 两条 Shizuku 引导共用。启动 10 秒还没起来时按重试次数强调描边和按钮（B7）。 */
    private View repairCard(boolean emphasized) {
        LinearLayout words = ui.vbox();
        words.addView(ui.text(Copy.VD_REPAIR_TITLE, PhoneType.ROW_TITLE, ui.c.text1));
        words.addView(ui.text(Copy.VD_REPAIR_BODY, PhoneType.HELP, ui.c.text2), ui.fillW(3));
        button(words, Copy.VD_REPAIR_BTN, emphasized, this::openPair);
        return helpCard("refresh", emphasized, words);
    }

    private View helpCard(String icon, boolean emphasized, LinearLayout words) {
        LinearLayout card = ui.topRow();
        card.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        card.setBackground(ui.rect(ui.c.surface1, 14, emphasized ? ui.c.amberLine : ui.c.line, 1));
        LinearLayout.LayoutParams ip = square(18);
        ip.topMargin = ui.dp(2);
        card.addView(ui.icon(icon, 18, emphasized ? ui.c.amberText : ui.c.text2), ip);
        card.addView(words, ui.weight1(12, 0));
        return card;
    }

    /** 打开配对页（从第一次设置或重新激活页进来；返回时回到原页）。 */
    private void openPair() {
        if (page == Page.SETUP || page == Page.REACTIVATE) pairParent = page;
        if (test == null) pairMark = shizuku.watch().receivedCount();
        page = Page.PAIR;
        drawnState = null;
        renderPair();
    }

    /** V34 无法判定配对进度，五步全部展开，附通知示意图和搜索卡住时的处理办法。底部按钮去点启动。 */
    private void renderPair() {
        if (page != Page.PAIR) return;
        drawnState = Page.PAIR;
        LinearLayout content = page(pairParent == Page.REACTIVATE ? Copy.VD_PAIR_TITLE_AGAIN : Copy.VD_PAIR_TITLE);
        content.addView(lead(Copy.VD_PAIR_LEAD), PhoneUi.fillW());
        LinearLayout steps = steps();
        LinearLayout first = stepWords(steps, 1, Stage.GUIDE, false, Copy.VD_PAIR1_TITLE);
        instructions(first, Copy.VD_PAIR1_BODY, names().wirelessPath(), names().text(Copy.VD_PAIR1_NOTE), false);
        button(first, Copy.VD_PAIR1_BTN, false, this::wirelessDebugging);
        button(guide(steps, 2, Copy.VD_PAIR2_TITLE, Copy.VD_PAIR2_BODY), Copy.VD_PAIR2_BTN, false, this::openShizukuForPairing);
        guide(steps, 3, Copy.VD_PAIR3_TITLE, Copy.VD_PAIR3_BODY);
        LinearLayout fourth = guide(steps, 4, Copy.VD_PAIR4_TITLE, Copy.VD_PAIR4_BODY);
        fourth.addView(notificationSketch(ui.icon("bell", 12, ui.c.amberText), Copy.VD_SKETCH_APP, Copy.VD_SKETCH_TITLE,
                Copy.VD_SKETCH_INPUT, Copy.VD_SKETCH_FIELD, Copy.VD_SKETCH_CAP), ui.fillW(10));
        guide(steps, 5, Copy.VD_PAIR5_TITLE, Copy.VD_PAIR5_BODY);
        content.addView(steps, ui.fillW(16));
        content.addView(stuckCard(), ui.fillW(12));
        dockButton(Copy.VD_PAIR_CTA, this::pairDone);
    }

    /** 配对页底部主按钮：记下配对过了，回到原页，再去 Shizuku 点启动（回来时原页按启动判定显示）。 */
    private void pairDone() {
        if (test == null) activity.getPreferences(0).edit().putBoolean(PAIRED, true).apply();
        leavePairPage();
        tryStart();
    }

    private LinearLayout guide(LinearLayout group, int index, String title, String body) {
        LinearLayout words = stepWords(group, index, Stage.GUIDE, false, title);
        instructions(words, body, null, null, false);
        return words;
    }

    /** 「通知一直是正在搜索」卡：10 秒没变点通知解冻；超过 3 分钟停止搜索重来（B7 真机事实 3）。 */
    private View stuckCard() {
        LinearLayout words = ui.vbox();
        words.addView(ui.text(Copy.VD_PAIR_STUCK_TITLE, PhoneType.ROW_TITLE, ui.c.text1));
        for (String tip : new String[] {Copy.VD_PAIR_STUCK_10S, Copy.VD_PAIR_STUCK_BG, Copy.VD_PAIR_STUCK_3MIN}) {
            words.addView(ui.text(marked(tip, ui.c.text1), PhoneType.HELP, ui.c.text2), ui.fillW(6));
        }
        return helpCard("bell", true, words);
    }

    /** Shizuku、镜投配对和 V60 预览共用通知栏、操作和输入框。仅教学图有序号及整块读屏说明。 */
    View notificationSketch(View icon, String appName, String title, String button, String hint, String caption) {
        LinearLayout box = notificationShade();
        LinearLayout card = notificationCard(icon, appName, title);
        LinearLayout actions = ui.hbox();
        actions.addView(chip(button, true), PhoneUi.wrap());
        actions.addView(marker(1), markerLp());
        // 「停止搜索」只在搜索阶段出现，找到服务后的通知里只有「输入配对码」
        card.addView(actions, ui.fillW(8));
        LinearLayout field = ui.hbox();
        field.addView(notificationInput(hint), PhoneUi.weight1());
        field.addView(marker(2), markerLp());
        card.addView(field, ui.fillW(8));
        box.addView(card, ui.fillW(8));
        return caption(box, caption);
    }

    ImageView notificationIcon() {
        ImageView icon = new ImageView(activity);
        icon.setImageResource(R.drawable.ic_notify);
        icon.setImageTintList(ColorStateList.valueOf(ui.c.amberText));
        return icon;
    }

    LinearLayout notificationShade() {
        LinearLayout box = ui.vbox();
        box.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(12));
        box.setBackground(ui.rect(ui.c.bg, 14, ui.c.line2, 1));
        LinearLayout head = ui.hbox();
        View handle = new View(activity);
        handle.setBackground(ui.rect(ui.c.line2, 2));
        head.addView(ui.text(Copy.VD_SKETCH_HEAD, PhoneType.VD_STEP_NOTE, ui.c.text3), PhoneUi.weight1());
        head.addView(handle, PhoneUi.lp(ui.dp(28), ui.dp(4)));
        box.addView(head, PhoneUi.fillW());
        return box;
    }

    LinearLayout notificationCard(View icon, String appName, String title) {
        LinearLayout card = ui.vbox();
        card.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(12));
        card.setBackground(ui.rect(ui.c.surface2, 12));
        LinearLayout app = ui.hbox();
        app.addView(badge(icon, 12, 18, ui.c.amberSoft), square(18));
        LinearLayout.LayoutParams an = PhoneUi.wrap();
        an.leftMargin = ui.dp(6);
        app.addView(ui.text(appName, PhoneType.VD_STEP_NOTE, ui.c.text2), an);
        card.addView(app, PhoneUi.fillW());
        card.addView(ui.text(title, PhoneType.ROW_TITLE, ui.c.text1), ui.fillW(6));

        return card;
    }

    TextView chip(String label, boolean primary) {
        TextView t = ui.text(label, PhoneType.VD_STEP_NOTE, primary ? ui.c.amberText : ui.c.text2);
        t.setGravity(Gravity.CENTER);
        t.setPadding(ui.dp(10), 0, ui.dp(10), 0);
        t.setMinHeight(ui.dp(28));
        t.setBackground(primary ? ui.rect(ui.c.amberSoft, 14, ui.c.amber, 1.5f) : ui.rect(0, 14, ui.c.line2, 1));
        return t;
    }

    LinearLayout notificationInput(String hint) {
        LinearLayout field = ui.hbox();
        field.setPadding(ui.dp(10), 0, ui.dp(6), 0);
        field.setMinimumHeight(ui.dp(32));
        field.setBackground(ui.rect(ui.c.bg, 10, ui.c.amberLine, 1.5f));
        field.addView(ui.text(hint, PhoneType.VD_STEP_NOTE, ui.c.text3), PhoneUi.weight1());
        field.addView(ui.icon("chev", 16, ui.c.amberText), square(16));
        return field;
    }

    /** 示意图的内容都由说明概括，TalkBack 不再逐个读里面的装饰控件。 */
    View caption(LinearLayout box, String caption) {
        box.addView(ui.text(caption, PhoneType.VD_STEP_NOTE, ui.c.text2), ui.fillW(8));
        box.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        for (int i = 0; i < box.getChildCount(); i++) {
            box.getChildAt(i).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
        box.setScreenReaderFocusable(true);
        box.setContentDescription(caption);
        return box;
    }

    /** 示意图上的序号标记：18 dp 实心琥珀圆 + 深色数字。 */
    private View marker(int n) {
        TextView t = ui.text(Integer.toString(n), PhoneType.VD_STEP_NOTE, ui.c.ink);
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        t.setBackground(ui.rect(ui.c.amber, 9));
        return t;
    }

    private LinearLayout.LayoutParams markerLp() {
        LinearLayout.LayoutParams p = square(18);
        p.leftMargin = ui.dp(6);
        p.gravity = Gravity.CENTER_VERTICAL;
        return p;
    }

    /** 「其他品牌多叫…」只在不知道这台手机怎么叫时写。 */
    String buildNote() {
        return names().known() ? null : Copy.VD_STEP2_NOTE;
    }

    /** 路径每段单独一枚胶囊，段间用 ›，整条放不下时换行（§12.2，A4）。 */
    View breadcrumb(String value) {
        PhoneUi.Flow flow = new PhoneUi.Flow(activity, ui.dp(4), ui.dp(2));
        List<String> parts = VdUi.crumbs(value);
        for (int i = 0; i < parts.size(); i++) {
            TextView chip = ui.text(parts.get(i), PhoneType.VD_CRUMB, ui.c.text1);
            chip.setGravity(Gravity.CENTER);
            chip.setMinHeight(ui.dp(24));
            chip.setPadding(ui.dp(7), ui.dp(1), ui.dp(7), ui.dp(1));
            chip.setBackground(ui.rect(ui.c.surface2, 6));
            if (i == parts.size() - 1) {
                flow.addView(chip);
                continue;
            }
            // 「›」和前面那段绑在一起（dev-verify-4 N1）：换行只发生在「›」之后，新的一行总是以一段开头
            LinearLayout item = ui.hbox();
            item.addView(chip, PhoneUi.wrap());
            LinearLayout.LayoutParams sp = PhoneUi.wrap();
            sp.leftMargin = ui.dp(4);
            item.addView(ui.text("›", PhoneType.VD_CRUMB, ui.c.text3), sp);
            flow.addView(item);
        }
        // 补检视 m6：整条路径作为一个读屏焦点读一遍，各段和「›」不再单独聚焦；「›」读成「，」
        flow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        for (int i = 0; i < flow.getChildCount(); i++) {
            flow.getChildAt(i).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
        flow.setScreenReaderFocusable(true);
        flow.setContentDescription(TextUtils.join("，", parts));
        return flow;
    }

    /**
     * 打开「无线调试」页（B7 改进方案 B 第 1 步）。回退链：厂商可能提供的无线调试页
     * {@code Settings$WirelessDebuggingActivity}（AOSP 11 / 16 的清单里都没有导出它，只是机型可选入口；没有 / 不导出
     * 就抛异常）→ 开发者选项（带 AOSP 的高亮参数，指向「无线调试」那一行；不认这个参数的系统照常打开）→ 系统设置首页。
     * 开发者选项关着时 AOSP 的开发者选项页会提示后自己关掉、startActivity 仍返回成功，所以调用方在开发者选项关着时
     * 先引导打开它（检视 m2）。页面上一直写着 OriginOS 的路径，跳不到的时候按路径找。
     */
    void wirelessDebugging() {
        // 设置已有任务时也要重新打开目标页，不能沿用任务栈上次停留的位置。
        settings(Intent.FLAG_ACTIVITY_CLEAR_TASK, wirelessDebuggingIntents());
    }

    static Intent[] wirelessDebuggingIntents() {
        return new Intent[]{
                new Intent().setClassName("com.android.settings", WIRELESS_DEBUGGING),
                new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                        .putExtra(FRAGMENT_ARGS_KEY, WIRELESS_KEY)
        };
    }

    /**
     * 打开设置里的某一页：依次试 {@code chain}，最后回退到设置首页；全都打不开时轻提示去桌面打开「设置」（检视 m2）。
     * 设置都放在<b>自己的任务</b>里（{@link Intent#FLAG_ACTIVITY_NEW_TASK}，检视 M4）：不叠在镜投的任务上，
     * 用户回镜投、从桌面再打开镜投都不会把它弹掉，引导里写的「从最近任务切回『设置』」才找得到。
     */
    void settings(Intent... chain) {
        settings(0, chain);
    }

    private void settings(int flags, Intent... chain) {
        if (test != null) return;
        for (Intent intent : chain) if (launch(intent, flags)) return;
        if (launch(new Intent(Settings.ACTION_SETTINGS), flags)) return;
        activity.showSnack(Copy.VD_SNACK_NO_SETTINGS, "alert", 4000);
    }

    boolean launch(Intent intent, int flags) {
        return tryOpen(new Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | flags));
    }

    private void download() {
        if (!open(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + ShizukuClient.MANAGER_PACKAGE)))) {
            open(new Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_SITE)));
        }
    }

    /** 配对页第 2 步：只是打开 Shizuku 去点「配对」，不算启动尝试。 */
    private void openShizukuForPairing() {
        if (test == null && !openShizuku()) activity.showSnack(Copy.VD_SNACK_NO_SHIZUKU, "alert", 4000);
    }

    /** 打开 Shizuku；没装 / 被停用 / 打不开时返回 false。 */
    private boolean openShizuku() {
        Intent intent = activity.getPackageManager().getLaunchIntentForPackage(ShizukuClient.MANAGER_PACKAGE);
        return intent != null && launch(intent, 0);
    }

    private boolean open(Intent intent) {
        return test == null && tryOpen(intent);
    }

    private boolean tryOpen(Intent intent) {
        try {
            activity.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    void openApps(boolean live, Target continuation, String query) {
        page = live ? Page.LIVE_APPS : Page.APPS;
        next = continuation;
        renderApps(query);
    }

    /** 二级页和助手上层各持一份滚动位置，返回上层时不能覆盖下面的状态。 */
    private LinearLayout pageRoot;
    private ScrollView pageScroll;
    private Object pageScrollKey;

    LinearLayout page(String title) { return page(title, null); }

    /** 同一流程、同一步仍挂在窗口上才恢复滚动位置（例如展开「遇到问题？」）；新页从顶部开始。 */
    LinearLayout page(String title, Object keepKey) {
        int keepY = keepKey != null && keepKey.equals(pageScrollKey) && pageScroll != null
                && pageScroll.isAttachedToWindow() ? pageScroll.getScrollY() : 0;
        pageScroll = new ScrollView(activity);
        pageScrollKey = keepKey;
        return pageContent(title, pageScroll, keepY, true, false, v -> back());
    }

    /** 共用顶栏、滚动区和焦点策略。上层保留原有异步恢复时机，二级页在首次布局后恢复。 */
    LinearLayout pageContent(String title, ScrollView scroll, int keepY, boolean focus, boolean helper,
                             View.OnClickListener onBack) {
        LinearLayout root = ui.vbox();
        root.setFocusableInTouchMode(true);
        root.setBackgroundColor(ui.c.bg);
        if (helper) root.setClickable(true);
        LinearLayout top = ui.hbox();
        FrameLayout back = new FrameLayout(activity);
        back.setContentDescription(Copy.VD_PAGE_BACK);
        back.addView(ui.icon("arrowl", 22, ui.c.text1), centered(22));
        ui.clickable(back, ui.rect(0, 24), 24, onBack);
        top.addView(back, square(48));
        TextView name = ui.text(title, PhoneType.DIALOG_TITLE, ui.c.text1);
        if (helper) name.setAccessibilityHeading(true);
        PhoneType.singleLine(name);
        top.addView(name, PhoneUi.weight1());
        top.setPadding(ui.dp(8), 0, ui.dp(20), 0);
        root.addView(top, PhoneUi.lp(-1, ui.dp(56)));
        scroll.setEdgeEffectColor(ui.c.amber);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout content = ui.vbox();
        content.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(helper ? 32 : 24));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        if (helper) {
            activity.showVdTop(root);
            if (keepY > 0) scroll.post(() -> scroll.scrollTo(0, keepY));
        } else {
            if (keepY > 0) keepScroll(scroll, keepY);
            pageRoot = root;
            activity.showVdOverlay(root);
        }
        if (focus) root.requestFocus();
        return content;
    }

    /** 新内容排好以后滚到原来的位置（排版前 scrollTo 会被内容高度 0 夹回顶部）；超出新内容的部分由 ScrollView 夹住。 */
    private static void keepScroll(ScrollView scroll, int y) {
        scroll.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                v.removeOnLayoutChangeListener(this);
                scroll.scrollTo(0, y);
            }
        });
    }

    private void renderApps(String query) {
        boolean live = page == Page.LIVE_APPS;
        LinearLayout content = page(live ? Copy.VD_APPS_TITLE_LIVE : Copy.VD_APPS_TITLE);
        search = new EditText(activity);
        search.setSingleLine();
        search.setHint(Copy.VD_APPS_SEARCH);
        search.setTextColor(ui.c.text1);
        search.setHintTextColor(ui.c.text3);
        search.setBackground(null);
        search.setTextSize(PhoneType.FIELD_HINT.sp);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setPadding(ui.dp(6), 0, 0, 0);
        LinearLayout field = ui.hbox();
        field.setPadding(ui.dp(14), 0, ui.dp(4), 0);
        field.setBackground(ui.rect(ui.c.surface1, 24, ui.c.text3, 1.5f));
        field.addView(ui.icon("search", 18, ui.c.text3));
        field.addView(search, new LinearLayout.LayoutParams(0, -1, 1));
        FrameLayout clear = new FrameLayout(activity);
        clear.setContentDescription(Copy.VD_APPS_CLEAR);
        clear.addView(ui.icon("x", 18, ui.c.text2), centered(18));
        ui.clickable(clear, ui.rect(0, 20), 20, v -> search.setText(""));
        field.addView(clear, square(40));
        search.setOnFocusChangeListener((v, focused) -> field.setBackground(ui.rect(ui.c.surface1, 24,
                focused ? ui.c.amberLine : ui.c.text3, 1.5f)));
        search.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(v.getWindowToken(), 0);
            return true;
        });
        content.addView(field, PhoneUi.lp(-1, ui.dp(48)));
        LinearLayout result = ui.vbox();
        content.addView(result, PhoneUi.fillW());
        // WP-V-verify §7.3 第 2 条：不在主线程读全部 App 的名字。先用上次读到的列表画（第一次没有就画骨架），
        // 后台重新读一遍，有变化再重画；图标也在后台读（见 icon(..., true)）
        int gen = ++appsGen;
        @SuppressWarnings("unchecked")
        List<VdUi.App>[] apps = new List[] {test == null ? catalog : TestExtras.apps()};
        boolean[] expanded = {false};
        Runnable[] redraw = new Runnable[1];
        Runnable draw = () -> {
            String needle = search.getText().toString().trim();
            clear.setVisibility(search.length() == 0 ? View.INVISIBLE : View.VISIBLE);
            result.removeAllViews();
            iconWaiters.clear();
            if (apps[0] == null) {
                result.addView(skeleton(), ui.fillW(16));
                return;
            }
            // 真机走查 §6.3 第 4 条：展开 / 收起直接重画（搜索框为空时 replace(0, 0, "") 不会触发 TextWatcher）
            drawApps(result, apps[0], needle, live, expanded, () -> redraw[0].run());
        };
        redraw[0] = draw;
        search.setText(query);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { draw.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        draw.run();
        if (test == null) {
            android.content.Context app = activity.getApplicationContext();
            LIST_LOADER.execute(() -> {
                List<VdUi.App> fresh = VdUi.apps(app);
                catalog = fresh;
                main.post(() -> {
                    if (gen != appsGen || fresh.equals(apps[0])) return;
                    apps[0] = fresh;
                    draw.run();
                });
            });
        }
        content.addView(ui.tip("info", live ? Copy.VD_APPS_TIP_LIVE : Copy.VD_APPS_TIP),
                ui.fillW(12));
    }

    /** App 列表还没读到时的骨架：一组 4 行占位（图标框 + 两条灰条），不带文字。 */
    private View skeleton() {
        LinearLayout group = ui.group();
        group.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        for (int i = 0; i < 4; i++) {
            LinearLayout row = ui.hbox();
            row.setMinimumHeight(ui.dp(64));
            row.setPadding(ui.dp(14), ui.dp(10), ui.dp(12), ui.dp(10));
            View box = new View(activity);
            box.setBackground(ui.rect(ui.c.surface2, 10));
            row.addView(box, square(38));
            LinearLayout bars = ui.vbox();
            View title = new View(activity);
            title.setBackground(ui.rect(ui.c.surface2, 6));
            bars.addView(title, PhoneUi.lp(ui.dp(i % 2 == 0 ? 96 : 72), ui.dp(14)));
            View sub = new View(activity);
            sub.setBackground(ui.rect(ui.c.surface2, 5));
            bars.addView(sub, ui.topMargin(PhoneUi.lp(ui.dp(48), ui.dp(10)), 8));
            row.addView(bars, ui.weight1(14, 0));
            group.addView(row);
        }
        return group;
    }

    private void drawApps(LinearLayout out, List<VdUi.App> apps, String needle, boolean live,
            boolean[] expanded, Runnable redraw) {
        VdUi.Live active = activity.vdLive();
        VdUi.App selected = live && active != null ? active.app : selected();
        if (!needle.isEmpty()) {
            List<VdUi.App> matches = new ArrayList<>();
            for (VdUi.App app : apps) if (contains(app.label, needle) >= 0) matches.add(app);
            if (matches.isEmpty()) {
                // dev-verify-4 A5：空态放在 surface1 圆角卡片里（原型 .group > .empty）
                LinearLayout card = ui.group();
                card.addView(ui.empty(Copy.f(Copy.VD_APPS_EMPTY, needle)), PhoneUi.fillW());
                out.addView(card, ui.fillW(16));
            } else {
                appGroup(out, Copy.VD_APPS_RESULTS, Copy.f(Copy.VD_APPS_RESULTS_COUNT, matches.size()),
                        matches, selected, needle, false);
            }
            return;
        }
        List<VdUi.App> recent = new ArrayList<>();
        for (VdUi.App app : apps) if (lastUsed(app) > 0) recent.add(app);
        recent.sort(Comparator.comparingLong(this::lastUsed).reversed());
        if (recent.size() > 3) recent.subList(3, recent.size()).clear();
        List<VdUi.App> video = new ArrayList<>(), other = new ArrayList<>();
        for (VdUi.App app : apps) if (!recent.contains(app)) (app.video() ? video : other).add(app);
        if (!recent.isEmpty()) appGroup(out, Copy.VD_APPS_RECENT, Copy.VD_APPS_RECENT_NOTE, recent, selected, "", true);
        if (!video.isEmpty()) appGroup(out, Copy.VD_APPS_VIDEO, null, video, selected, "", false);
        if (!other.isEmpty()) {
            // dev-verify-4 C3：收起时也有「其他 App」分组标题；副文不截断，放不下就折行
            out.addView(ui.sectionHeader(Copy.VD_APPS_OTHER, null));
            LinearLayout group = ui.group();
            group.addView(ui.row(ui.iconBox("apps", false, false), expanded[0] ? Copy.VD_APPS_LESS : Copy.VD_APPS_MORE,
                    expanded[0] ? null : Copy.f(Copy.VD_APPS_MORE_SUB, other.size()), ui.chevron(!expanded[0]),
                    false, true, v -> { expanded[0] = !expanded[0]; redraw.run(); }));
            if (expanded[0]) for (VdUi.App app : other) group.addView(appRow(app, selected, "", false));
            out.addView(group, PhoneUi.fillW());
        }
    }

    private long lastUsed(VdUi.App app) {
        return test == null ? VdUi.lastUsed(activity, app) : TestExtras.lastUsed(app);
    }

    private void appGroup(LinearLayout out, String title, String note, List<VdUi.App> apps, VdUi.App selected,
            String needle, boolean recent) {
        out.addView(ui.sectionHeader(title, note == null ? null : ui.sectionNote(note)));
        LinearLayout group = ui.group();
        for (VdUi.App app : apps) group.addView(appRow(app, selected, needle, recent));
        out.addView(group, PhoneUi.fillW());
    }

    private View appRow(VdUi.App app, VdUi.App selected, String needle, boolean recent) {
        boolean isSelected = selected != null && app.pkg.equals(selected.pkg);
        SpannableString title = new SpannableString(Copy.verbatim(app.label));
        int at = contains(app.label, needle);
        if (at >= 0 && !needle.isEmpty()) {
            title.setSpan(new ForegroundColorSpan(ui.c.amberText), at, at + needle.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        String desc = recent ? Copy.f(Copy.VD_APPS_RECENT_SUB, date(lastUsed(app)))
                : app.video() ? Copy.VD_APPS_TAG_VIDEO : Copy.VD_APPS_TAG_OTHER;
        LinearLayout row = ui.row(icon(app, isSelected, true), title, desc, ui.radio(isSelected), false, null);
        ui.clickable(row, ui.rect(isSelected ? ui.c.amberSoft : 0, 0), 0, v -> pick(app));
        row.setSelected(isSelected);
        return row;
    }

    private static String date(long ms) {
        ZoneId zone = ZoneId.systemDefault();
        java.time.ZonedDateTime when = Instant.ofEpochMilli(ms).atZone(zone);
        LocalDate today = LocalDate.now(zone);
        if (when.toLocalDate().equals(today)) return Copy.f(Copy.VD_APPS_RECENT_TODAY,
                when.format(DateTimeFormatter.ofPattern("HH:mm")));
        if (when.toLocalDate().equals(today.minusDays(1))) return Copy.VD_APPS_RECENT_YESTERDAY;
        return Copy.f(Copy.VD_APPS_RECENT_DATE, when.getMonthValue(), when.getDayOfMonth());
    }

    private static int contains(String value, String needle) {
        for (int i = 0; i <= value.length() - needle.length(); i++) {
            if (value.regionMatches(true, i, needle, 0, needle.length())) return i;
        }
        return -1;
    }

    private void pick(VdUi.App app) {
        Target continuation = next;
        boolean live = page == Page.LIVE_APPS;
        close();
        if (test == null) {
            VdCaptureSources source = activity.vdSource();
            if (live) {
                if (source != null) source.select(app, false);
            } else {
                VdUi.chooseApp(activity, app);
                activity.showSnack(Copy.f(Copy.VD_SNACK_PICKED, app.label), "check", 3000);
                if (continuation != null) activity.beginStart(continuation, app);
            }
        }
        activity.refreshStatus();
    }
}
