package com.jinyule.mirror.sender;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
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
    /**
     * 检视 m6：新版「配对页点了『配对好了』」的记录。旧版的 {@code visited_pairing}（从设置回来就写）语义不同，不再读。
     */
    private static final String PAIRED = "pair_done_v2";
    /**
     * 本进程的标识（复检 R2）：配对页保存时带上，恢复时据此判断「进页时的 binder 计数」还算不算数——
     * 同一进程沿用，换了进程（计数从 0 重新开始）就当进页时一次都没收到过。
     */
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
        builtin.links = helperLinks(activity);
    }

    /**
     * 首次设置 / 重新配对 / V49 页上指向 UI-B 页面的入口（集成时接上，原来是 {@link VdSetupPages#NO_LINKS}）。
     * 点的时候才取 {@link MainActivity#vdHelper()}（构造时它还没建好）。
     */
    private static VdSetupPages.Links helperLinks(MainActivity activity) {
        return new VdSetupPages.Links() {
            @Override public void manage() { activity.vdHelper().openManage(); }
            @Override public void privacy() { activity.vdHelper().openPrivacy(); }
            @Override public void shizuku() { activity.vdHelper().openShizuku(); }
            @Override public void askExpire(VdSetupFlow.Flow from, java.util.function.Consumer<Boolean> result) {
                VdHelperPages h = activity.vdHelper();
                // 检视 m2：等「打开」有了结果再回调，不在面板关掉那一刻读快照
                h.openConsent((Boolean ok) -> result.accept(ok));
            }
        };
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

    /**
     * 这台手机系统设置里的叫法（debug 夹具固定用默认的，截图才稳定）。要加载系统设置的资源表，第一次用到时在后台线程读，
     * 读到之前用默认的；读到了、和默认不一样就重画当前页。
     */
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

    /** 现在走哪条路（§12.10.2）。 */
    Route route() {
        ShizukuClient.Snapshot s = snapshot();
        VdBuiltinUi.Engine e = engine();
        return VdRoute.of(VdBuiltinUi.input(sdk(), e.available(), e.state(), sys(), s.status, s.phase));
    }

    VdSetupPages.Model builtinModel() {
        return new VdSetupPages.Model(engine().state(), sys(), route(), fixture != null ? fixture.shizukuWasReady
                : wasReady(), fixture != null ? fixture.shizukuInstalled : test == null && shizukuInstalled(), qrTvs(),
                fixture != null ? TestExtras.PHONE_NAME : test != null ? "" : MirrorSessionAndroid.deviceName(activity));
    }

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

    /** 「找电视」：立即发一轮发现（不受 10 秒节流），结束后回报找没找到能显示二维码的电视。 */
    /** 单测用：固定「能显示二维码的电视」名单（null = 按发现结果）。 */
    List<VdBuiltinUi.QrTv> qrTvsOverride;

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

    /**
     * 进画中画小窗（V67）、0.5 秒后打开无线调试（§3.1 第 3 条；进不成小窗也照常打开，走第 ② 层）。
     * {@code reopen}：V64「回去扫码」，不换新码。
     */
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
                || st == VdSetupFlow.Step.PAIR && m.s.pair == VdBuiltinUi.Pair.NONE;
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
        if (activity.vdSheetOpen()) activity.closeVdOptionsNow();
        page = Page.BUILTIN;
        this.fromOptions = fromOptions;
        next = continuation;
        prepTarget = null;
        builtin.open(flow);
        drawnState = null;
        builtin.render(builtinModel());
    }

    /**
     * 「镜投助手设置」页（UI-B）上「去设置」「重新配对」的入口：合并时 MainActivity.openBuiltinSetup(repair) 转调这里。
     * 重新配对 = 钥匙还在也当作要再配一次（同 V49 的「重新配对」），配好后回到原来的页。
     */
    void openBuiltinSetup(boolean repair) {
        Route r = route();
        VdSetupFlow.Flow byRoute = VdSetupFlow.flowFor(r);
        VdSetupFlow.Flow flow = repair ? VdSetupFlow.Flow.REPAIR : byRoute != null ? byRoute : VdSetupFlow.Flow.SETUP;
        // 集成检视 m10：从 V10 / V52 等内置页进 V55 再点过来时，保留「接着投屏」（从「开始投屏」进来的做完接着连电视）
        boolean keep = page == Page.BUILTIN;
        openBuiltin(flow, keep && fromOptions, keep ? next : null);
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
        Route r = route();
        if (!builtinUi(r)) return;
        if (page == Page.BUILTIN && builtin.flow != null && builtin.flow.endsWithDone()) {
            refreshBuiltin();
            return;
        }
        VdBuiltinUi.Pair pair = engine().state().pair;
        if (pair.live() || pair.error()) {
            openBuiltinSetup(r != Route.SETUP);
            return;
        }
        if (r == Route.READY_HELPER) {
            activity.showSnack(CopyVdSetup.VD_HR_SNACK_READY, "check", 3000);
            activity.refreshStatus();
            return;
        }
        openBuiltinSetup(false);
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
        if (continuation != null) {
            VdUi.App app = selected();
            if (app == null) openApps(false, continuation, "");
            else startApp(continuation, app);
        } else if (pick || !recovered && selected() == null) {
            openApps(false, null, "");
        } else if (!recovered) {
            VdUi.setSingle(activity, true);
            activity.showSnack(Copy.f(Copy.VD_SNACK_PICKED, selected().label), "check", 3000);
        }
        activity.refreshStatus();
    }

    /**
     * 选路要求镜投自己动手时（启动助手、写开无线调试）调一次「准备」（§12.10.2「什么时候自动启动」：回到前台、
     * 选单独投、点开始时，且已配对）。同一条路线只调一次，路线变了再调；实现本身是幂等的。
     */
    private void autoPrepare(Route r, VdBuiltinActions.Trigger why) {
        if (test != null) return;
        if (r != Route.LAUNCH && r != Route.AUTO_ENABLE) {
            if (!r.preparing()) autoPrepared = null;
            return;
        }
        if (r == autoPrepared) return;
        autoPrepared = r;
        engine().prepare(why);
    }

    /** 上一轮因为不在 Wi‑Fi / 无线调试关着失败，现在条件有了：自动再准备一次（每次失败只一次；集成检视 M5）。 */
    private boolean causeRetried;

    private void retryWhenCauseGone() {
        VdBuiltinUi.State s = engine().state();
        if (!s.helper.failed()) {
            causeRetried = false;
            return;
        }
        if (causeRetried || !VdSetupFlow.prepareCauseGone(s, sys())) return;
        causeRetried = true;
        engine().prepare(VdBuiltinActions.Trigger.ENVIRONMENT_CHANGED);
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
    /**
     * 一次读出的 Shizuku 状态和启动判定（检视 M1、M2：渲染、成功判定、下次唤醒都用同一份）。夹具用固定值。
     */
    ShizukuClient.Snapshot snapshot() {
        if (test != null) return new ShizukuClient.Snapshot(0, test.shizuku(), test.startPhase(), -1, test.startTries(), 0);
        return shizuku.snapshot(shizuku.now());
    }
    /** 这次要投的是一个 App：选的就是它，或者正为它准备（从提醒里「改用」的，准备好了才记下投法）。 */
    boolean wantsSingle() { return single() || prepTarget != null; }

    /** 真的开始投这个 App：到这一步才算选了「只投一个 App」。 */
    private void startApp(Target target, VdUi.App app) {
        if (test == null) VdUi.setSingle(activity, true);
        activity.beginStart(target, app);
    }

    boolean single() { return test == null ? VdUi.single(activity) : test.single(); }
    /**
     * 检视 m6：已选 App 的名字缓存起来（首页每 500 ms 刷新一次，不能每次都查 PackageManager）；
     * 选择变了或回到前台（可能卸载 / 改名过）时重新读。
     */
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
    /**
     * 检视 m6：App 图标按包名缓存（选 App 页每输入一个字就重画整个列表），回到前台时清空。
     * WP-V-verify §7.3 第 2 条：选 App 页里的图标在后台线程读（{@link #ICON_LOADER}），读到后再填进行里；
     * 缓存是进程级的，两个线程都会读写。
     */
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
    /**
     * 补检视 m3：正在后台读图标的包名（进程级），同一个包名只排一个任务；读完（成功或失败）才移除。
     */
    private static final java.util.Set<String> ICON_LOADING = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 图标读完后交给哪个页面（弱引用，排队的任务不持有 Activity）。 */
    private static volatile java.lang.ref.WeakReference<VdPages> iconTarget = new java.lang.ref.WeakReference<>(null);
    /**
     * 当前选 App 页里还在等图标的框，按包名记（只在主线程读写）。每次重画列表、关页时清空，
     * 所以回调只会填到当前页面里的行，不会去碰已经移除的框（补检视 m3）。
     */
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

    /**
     * 图标缓存清理代次（REVIEW-textbreak m5）：后台任务开始时记下，写缓存时代次变了（期间清过缓存）就不写，
     * 免得已经清掉的图标又被旧任务填回去。和 {@link #ICONS} 用同一把锁。
     */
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
        if (prepTarget != null) {
            out.putString("vdPrepHost", prepTarget.host);
            out.putString("vdPrepName", prepTarget.name);
            out.putInt("vdPrepPort", prepTarget.port);
            out.putString("vdPrepTvId", prepTarget.tvId);
            out.putBoolean("vdPrepRetried", prepRetried);
        }
        if (next != null) {
            out.putString("vdHost", next.host);
            out.putString("vdName", next.name);
            out.putInt("vdPort", next.port);
            out.putString("vdTvId", next.tvId);
        }
        if (search != null) out.putString("vdSearch", search.getText().toString());
    }

    void restore(Bundle state) {
        String host = state.getString("vdHost");
        if (host != null) {
            next = Target.of(state.getString("vdName"), host, state.getInt("vdPort")).withId(state.getString("vdTvId"));
        }
        fromOptions = state.getBoolean("vdFromOptions");
        page = Page.valueOf(state.getString("vdPage", Page.NONE.name()));
        pairParent = Page.valueOf(state.getString("vdPairParent", Page.NONE.name()));
        if (test == null && guide()) {
            shizuku.watch().restoreTry(state.getLong("vdTryAt", -1), state.getInt("vdTries", 0), shizuku.now());
            // 复检 R2：同一进程沿用进页时的计数（重建期间收到的 binder 还算「这期间起来过」）；新进程里收到的
            // binder 都是保存以后的事，从 0 比（收到过活的 → 回原页按启动判定显示；没收到过 → 留在配对页）
            pairMark = PROCESS.equals(state.getString("vdProcess")) ? state.getInt("vdPairMark", 0) : 0;
        }
        String prep = state.getString("vdPrepHost");
        if (prep != null) {
            prepTarget = Target.of(state.getString("vdPrepName"), prep, state.getInt("vdPrepPort"))
                    .withId(state.getString("vdPrepTvId"));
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
            case V01:
            case V02:
                activity.showVdOptions();
                break;
            case V05: case V06: case V07: case V08: case V09: case V10: case V31: case V36:
                setup(false, false, null);
                if (sample == TestExtras.VdCase.V08) {
                    testDialog = new AlertDialog.Builder(activity).setTitle(Copy.VD_TEST_GRANT_TITLE)
                            .setMessage(Copy.VD_TEST_GRANT_BODY)
                            .setPositiveButton(Copy.VD_TEST_ALLOW, null)
                            .setNegativeButton(Copy.VD_TEST_DENY, null).show();
                }
                break;
            case V11: case V32: case V33: case V35:
                setup(true, false, null);
                break;
            case V34:
                setup(true, false, null);
                openPair();
                break;
            case V12: case V13: case V14:
                openApps(false, null, sample == TestExtras.VdCase.V13 ? Copy.VD_TEST_QUERY
                        : sample == TestExtras.VdCase.V14 ? Copy.VD_TEST_NO_QUERY : "");
                break;
            default:
                break;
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
        if (page == Page.PAIR && (pairParent == Page.SETUP || pairParent == Page.REACTIVATE)) {
            // 配对页返回 = 回到进来的那一页（第一次设置 / 重新激活），不是回首页
            page = pairParent;
            drawnState = null;
            renderSetup(snapshot());
            activity.refreshStatus();
            return true;
        }
        close();
        activity.refreshStatus();
        return true;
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
        if (wantsSingle() && VdUi.supported(sdk())) {
            Route r = route();
            if (r == Route.NO_WIRELESS) {
                // 这台手机没有无线调试：单独投用不了，带用户去「投什么」看原因、改投整个屏幕。那一块可能本来就在眼前，再说一句
                activity.showVdOptions();
                activity.showSnack(CopyHome.HM_APP_CANT, "info", 4000);
                return;
            }
            if (r != Route.SHIZUKU_LEGACY) {
                startBuiltin(target, r);
                return;
            }
        }
        VdUi.App app = selected();
        // 检视 M3：收到 binder 还在确认时也进引导页，暂存目标，稳定后自动继续；又停了就在页面上给重试
        ShizukuClient.Snapshot s = snapshot();
        switch (VdUi.start(single(), sdk(), s.status, wasReady(), app != null, s.phase)) {
            case SCREEN: activity.beginStart(target, null); break;
            case APP: activity.beginStart(target, app); break;
            case PICK_APP: openApps(false, target, ""); break;
            case REACTIVATE: setup(true, false, target); break;
            case SETUP: setup(false, false, target); break;
        }
    }

    /** §12.10.2「路线 → 界面」里点「开始投屏」那一列；§12.5「开始」第 1 条：选路不是 READY 时不直接开始。 */
    private void startBuiltin(Target target, Route r) {
        VdUi.App app = selected();
        if (r.ready()) {
            prepTarget = null;
            if (app == null) openApps(false, target, "");
            else startApp(target, app);
            return;
        }
        if (r.preparing() || r == Route.LAUNCH_FAILED && !prepRetried) {
            // 先准备（LAUNCH_FAILED 时先自动再试一轮），就绪后接着连这台电视
            prepRetried = r == Route.LAUNCH_FAILED;
            prepSawLaunching = r == Route.PREPARING;
            prepTarget = target;
            main.removeCallbacks(prepGiveUp);
            if (test == null) main.postDelayed(prepGiveUp, PREP_WAIT_MS);
            if (test == null) {
                if (r == Route.PREPARING) {
                    // 已经在准备，等结果
                } else {
                    autoPrepared = r;
                    engine().prepare(VdBuiltinActions.Trigger.START_CAST);
                }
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
        if (r.ready()) {
            prepTarget = null;
            prepRetried = false;
            VdUi.App app = selected();
            if (app == null) openApps(false, target, "");
            else startApp(target, app);
            return;
        }
        if (r == Route.LAUNCH_FAILED && !prepSawLaunching) return; // 再试的那一轮还没开始
        prepTarget = null;
        prepRetried = false;
        VdSetupFlow.Flow flow = VdSetupFlow.flowFor(r);
        if (flow != null) openBuiltin(flow, false, target);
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

    /** @param again 已经选着「只投一个 App」、又没别的要做时再点一次：做什么 */
    private void selectSingle(Runnable again) {
        if (test != null || !VdUi.supported(sdk())) return;
        Route r = route();
        if (r == Route.NO_WIRELESS) return;
        if (r != Route.SHIZUKU_LEGACY) {
            selectBuiltin(r, again);
            return;
        }
        VdUi.App app = selected();
        ShizukuClient.Snapshot s = snapshot();
        VdUi.Start start = VdUi.start(true, sdk(), s.status, wasReady(), app != null, s.phase);
        switch (start) {
            case APP:
                if (VdUi.single(activity)) {
                    again.run();
                    break;
                }
                VdUi.setSingle(activity, true);
                activity.refreshStatus();
                break;
            case PICK_APP:
                activity.closeVdOptionsNow();
                openApps(false, null, "");
                break;
            case SETUP:
            case REACTIVATE:
                activity.closeVdOptionsNow();
                setup(start == VdUi.Start.REACTIVATE, true, null);
                break;
            default: break;
        }
    }

    /**
     * 12+ 内置路径 / 已就绪时在面板里选单独投（§12.10.2「什么时候自动启动」：选单独投时已配对就自动准备）：
     * 没设置过 → 首次设置页；要用户做一步 → 对应的一步页（做完回首页）；其余记下选择，没选过 App 就去选。
     */
    private void selectBuiltin(Route r, Runnable again) {
        if (r == Route.SETUP) {
            activity.closeVdOptionsNow();
            openBuiltin(VdSetupFlow.Flow.SETUP, true, null);
            return;
        }
        autoPrepared = null;
        autoPrepare(r, VdBuiltinActions.Trigger.PICK_APP);
        VdSetupFlow.Flow flow = r == Route.LAUNCH_FAILED ? null : VdSetupFlow.flowFor(r);
        if (flow != null) {
            activity.closeVdOptionsNow();
            openBuiltin(flow, true, null);
            return;
        }
        if (selected() == null) {
            activity.closeVdOptionsNow();
            openApps(false, null, "");
            return;
        }
        if (VdUi.single(activity)) {
            again.run();
            return;
        }
        VdUi.setSingle(activity, true);
        activity.refreshStatus();
    }

    /** 这台手机能不能只投一个 App（Android 10 及以下、没有无线调试的不能）。 */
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

    boolean canSingle() {
        return VdUi.supported(sdk()) && !route().disabled();
    }

    /**
     * 第一次投整个屏幕的提醒里选了「改用只投一个 App」：换成单独投，接着投这台电视。还要设置 / 选 App 的先去做，
     * 做完接着投；中途退出来的，投法还是原来的整个屏幕（和首页点「只投一个 App」一样，做完才记下）。
     */
    void startSingle(Target target) {
        if (!canSingle()) {
            // 刚冷启动时提醒里读到的还是没拼好的状态，这时才知道做不到：说一声，也不算提醒过，下次投整个屏幕照样提醒
            ScreenCastReminder.forget(activity);
            activity.showSnack(CopyHome.HM_APP_CANT, "info", 4000);
            return;
        }
        Route r = route();
        if (r != Route.SHIZUKU_LEGACY) {
            VdSetupFlow.Flow flow = r == Route.LAUNCH_FAILED ? null : VdSetupFlow.flowFor(r);
            if (flow != null) {
                openBuiltin(flow, true, target);
                return;
            }
            startBuiltin(target, r);
            return;
        }
        VdUi.App app = selected();
        ShizukuClient.Snapshot s = snapshot();
        VdUi.Start start = VdUi.start(true, sdk(), s.status, wasReady(), app != null, s.phase);
        switch (start) {
            case APP:
                startApp(target, app);
                break;
            case PICK_APP: openApps(false, target, ""); break;
            case SETUP:
            case REACTIVATE: setup(start == VdUi.Start.REACTIVATE, true, target); break;
            default: break;
        }
    }

    /** 首页「投什么」两张卡要不要重画。 */
    List<Object> homeKey() {
        VdUi.App app = selected();
        List<Object> key = new ArrayList<>(optionKey());
        key.add(app == null ? null : app.label);
        return key;
    }

    /**
     * 首页「投什么」：两种投法直接摆出来，点哪张就用哪种；和投屏中的「投什么」面板（{@link #options}）用同一套动作。
     * 「只投一个 App」的好处只写这台手机做得到的；做不到单独投的手机只写原因。
     */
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
        Route r = VdUi.supported(sdk()) ? route() : Route.UNSUPPORTED;
        HomePanels.Choice one = new HomePanels.Choice();
        one.title = Copy.VD_OPT_APP;
        one.selected = single;
        one.disabled = !canSingle();
        one.icon = app != null && !one.disabled ? icon(app, single) : ui.iconBox("vd", single && !one.disabled, false);
        if (one.disabled) {
            one.state = r == Route.UNSUPPORTED ? VdUi.optionState(sdk(), status(), wasReady(), app)
                    : VdSetupFlow.optionState(r, app, false);
        } else {
            one.good = VdUi.lockMayStop(sdk()) ? new String[] {CopyHome.HM_APP_FREE, CopyHome.HM_APP_PRIVATE}
                    : new String[] {CopyHome.HM_APP_FREE, CopyHome.HM_APP_LOCK, CopyHome.HM_APP_PRIVATE};
            if (app != null) one.picked = Copy.f(single ? CopyHome.HM_APP_PICKED : CopyHome.HM_APP_LAST, app.label);
            homeState(one, r, app);
        }
        body.addView(HomePanels.choice(ui, one, v -> {
            // 卡大、容易误点，下面又有「换一个 App」：已经选着就不动
            selectSingle(() -> { });
            refresh.run();
        }), ui.topMargin(PhoneUi.fillW(), 10));

        PhoneUi.Flow links = new PhoneUi.Flow(activity, ui.dp(8), 0);
        if (VdUi.changeAppLink(r, app)) {
            links.addView(ui.link(Copy.VD_OPT_CHANGE_APP, "apps", true, false, v -> changeApp()));
        }
        if (VdHelperUi.entryVisible(sdk(), activity.vdHelper().actions().snapshot().romBlocked)) {
            links.addView(activity.vdHelper().entryLink());
        }
        if (links.getChildCount() > 0) {
            // 链接的触摸区有 48 dp 高，下面的留白收一点，和别的区块间距一致
            LinearLayout.LayoutParams p = PhoneUi.fillW();
            p.bottomMargin = -ui.dp(14);
            body.addView(links, p);
        }
        return body;
    }

    /** 状态行：选着单独投时写还差什么；没选它时只写「第一次要设置」（其余的点了自然会带过去，不占地方）。 */
    private void homeState(HomePanels.Choice one, Route r, VdUi.App app) {
        ShizukuClient.Snapshot s = snapshot();
        if (builtinUi(r)) {
            if (!r.ready() && (one.selected || r == Route.SETUP)) {
                one.state = VdSetupFlow.rowSub(r, sdk(), helperBusy());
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
        ShizukuClient.Snapshot s = snapshot();
        return java.util.Arrays.asList(single(), sdk(), s.status, s.phase == ShizukuStartWatch.Phase.CONFIRMING,
                wasReady(), app == null ? null : app.pkg, route(), helperBusy());
    }

    View options(Runnable refresh, Runnable done) {
        LinearLayout body = ui.vbox();
        boolean single = single();
        body.addView(option(false, !single, null, false, () -> { selectScreen(); refresh.run(); }), PhoneUi.fillW());
        VdUi.App app = selected();
        // 复检 M3：副文按同一份快照，收到 binder 还在确认时不说「已设置好」
        ShizukuClient.Snapshot s = snapshot();
        Route r = VdUi.supported(sdk()) ? route() : Route.UNSUPPORTED;
        if (builtinUi(r)) {
            body.addView(builtinOption(r, single, app, () -> { selectSingle(this::changeApp); refresh.run(); }),
                    ui.topMargin(PhoneUi.fillW(), 10));
        } else {
            String state = VdUi.optionState(sdk(), s.status, s.phase, wasReady(), app);
            boolean settled = s.status.ready() && s.phase != ShizukuStartWatch.Phase.CONFIRMING;
            body.addView(option(true, single, state, settled, () -> { selectSingle(this::changeApp); refresh.run(); }),
                    ui.topMargin(PhoneUi.fillW(), 10));
        }
        // 投屏中的面板里，已经选着时再点一次 = 换 App（协调者 12-19 夜）
        // 用户 12-19 夜：选过一次 App 之后，再点单独投只会选上它，面板里再也换不了别的 App——在选项卡下面给「换一个 App」
        if (VdUi.changeAppLink(r, app)) {
            body.addView(ui.link(Copy.VD_OPT_CHANGE_APP, "apps", true, false, v -> changeApp()), PhoneUi.wrap());
        }
        // WP-P1-UI-B（Q7；IMPL-SPEC §12.10.9）：单独投选项卡下面的「镜投助手设置」文字链接
        if (VdHelperUi.entryVisible(sdk(), activity.vdHelper().actions().snapshot().romBlocked)) {
            body.addView(activity.vdHelper().entryLink(), PhoneUi.wrap());
        }
        body.addView(ui.btn2(Copy.VD_DONE, false, v -> done.run()), ui.topMargin(PhoneUi.fillW(), 14));
        return body;
    }

    /**
     * 面板里的「换一个 App」：关面板、进选 App 页。正在单独投时进投屏中的换 App 页（电视上马上换），
     * 否则记下新的选择、设为单独投、回首页（同第一次选 App）。
     */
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
    private View builtinOption(Route r, boolean selected, VdUi.App app, Runnable click) {
        boolean busy = helperBusy();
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
        LinearLayout row = ui.hbox();
        row.setGravity(Gravity.TOP);
        row.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        row.addView(ui.iconBox(app ? "vd" : "phone", selected, false));
        LinearLayout texts = ui.vbox();
        texts.addView(ui.text(app ? Copy.VD_OPT_APP : Copy.VD_OPT_SCREEN, PhoneType.ROW_TITLE, ui.c.text1));
        texts.addView(ui.text(desc, PhoneType.HELP, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 2));
        if (state != null) {
            // dev-verify-4 D1：Android 10 置灰时（.st.mute）不带图标、字重 500；有图标时图标对齐首行
            LinearLayout line = ui.hbox();
            line.setGravity(Gravity.TOP);
            TextView label = ui.text(state, enabled ? PhoneType.VD_STATE : PhoneType.VD_STATE_MUTE,
                    enabled ? stateColor : ui.c.text3);
            if (enabled) {
                LinearLayout.LayoutParams ip = PhoneUi.lp(ui.dp(14), ui.dp(14));
                ip.topMargin = Math.max(0, Math.round((label.getLineHeight() - ui.dp(14)) / 2f));
                ip.rightMargin = ui.dp(5);
                line.addView(ui.icon(icon, 14, stateColor), ip);
            }
            line.addView(label, PhoneUi.weight1());
            texts.addView(line, ui.topMargin(PhoneUi.fillW(), 8));
        }
        LinearLayout.LayoutParams textBounds = PhoneUi.weight1();
        textBounds.leftMargin = ui.dp(12);
        textBounds.rightMargin = ui.dp(8);
        row.addView(texts, textBounds);
        row.addView(ui.radio(selected));
        row.setSelected(selected);
        row.setEnabled(enabled);
        row.setAlpha(enabled ? 1f : .62f);
        if (enabled) ui.clickable(row, ui.rect(selected ? ui.c.amberSoft : ui.c.bg, 14,
                selected ? ui.c.amber : ui.c.line2, selected ? 2 : 1), 14, v -> click.run());
        else row.setBackground(ui.rect(ui.c.bg, 14, ui.c.line2, 1));
        return row;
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
        Route r = VdUi.supported(sdk()) ? route() : Route.UNSUPPORTED;
        if (test == null && (single() || page == Page.BUILTIN || prepTarget != null)) {
            autoPrepare(r, VdBuiltinActions.Trigger.ENVIRONMENT_CHANGED);
            retryWhenCauseGone();
        }
        followPreparing(r);
        if (page == Page.BUILTIN) {
            VdSetupPages.Model m = builtinModel();
            VdSetupFlow.Flow follow = VdSetupFlow.follow(builtin.flow, m.route);
            if (follow != builtin.flow) {
                Target keep = next;
                boolean opts = fromOptions;
                openBuiltin(follow, opts, keep);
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
                if (continuation != null) {
                    VdUi.App app = selected();
                    if (app == null) openApps(false, continuation, "");
                    else startApp(continuation, app);
                } else if (pick) openApps(false, null, "");
            } else {
                renderSetup(s);
            }
        }
        activity.refreshStatus();
    }

    /**
     * 按快照里的「多久后阶段会变」安排下一次更新（只在前台）。快照算出的间隔至少 1 ms：到点醒来时阶段还没变
     * 就按新快照再排一次，不会丢掉唯一一次唤醒（检视 M2）。
     */
    private void scheduleTick(ShizukuClient.Snapshot s) {
        main.removeCallbacks(tick);
        if (test != null || !resumed || s.recheckIn < 0) return;
        main.postDelayed(tick, s.recheckIn);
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
                group.addView(step(1, 1, false, Copy.VD_OLD_STEP_TITLE, Copy.VD_OLD_STEP_BODY,
                        null, null, Copy.VD_OLD_STEP_BTN, this::download));
                content.addView(group, ui.topMargin(PhoneUi.fillW(), 16));
            }
            return;
        }
        if (react) {
            // B7：先试「在 Shizuku 里点启动」；报错或 10 秒还没起来就走下面的「重新配对」（不再写「配对不用再做」）
            content.addView(lead(Copy.VD_REACT_LEAD), PhoneUi.fillW());
            LinearLayout steps = steps();
            int at = developer ? 0 : 1;
            if (!developer) steps.addView(step(1, current, false, names().text(Copy.VD_STEP2_TITLE), names().text(Copy.VD_STEP2_BODY),
                    names().buildPath(), buildNote(), Copy.VD_STEP2_BTN,
                    () -> settings(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))));
            steps.addView(step(1 + at, current, false, Copy.VD_REACT1_TITLE, Copy.VD_REACT1_BODY, names().wirelessPath(),
                    null, Copy.VD_REACT1_BTN, this::wirelessDebugging));
            steps.addView(startStep(2 + at, current, phase, Copy.VD_REACT2_TITLE));
            if (current == 3 + at) steps.addView(grantStep(3 + at, current, denied));
            content.addView(steps, ui.topMargin(PhoneUi.fillW(), 16));
            if (VdUi.showRepair(phase) && current <= 2 + at) content.addView(
                    repairCard(current == 2 + at && VdUi.repairEmphasized(phase, s.tries)),
                    ui.topMargin(PhoneUi.fillW(), 12));
            content.addView(ui.tip("info", Copy.VD_REACT_TIP), ui.topMargin(PhoneUi.fillW(), 12));
            return;
        }
        if (current == 6) {
            content.addView(setupDone(), ui.topMargin(PhoneUi.fillW(), 8));
            content.addView(ui.tip("shield", Copy.VD_OK_SCOPE), ui.topMargin(PhoneUi.fillW(), 12));
            VdUi.App app = selected();
            dock(app == null ? Copy.VD_OK_CTA_PICK : Copy.VD_OK_CTA_DONE, this::setupDoneAction);
            return;
        }
        content.addView(lead(Copy.VD_SETUP_LEAD), PhoneUi.fillW());
        LinearLayout steps = steps();
        steps.addView(step(1, current, false, Copy.VD_STEP1_TITLE, Copy.VD_STEP1_BODY,
                null, null, Copy.VD_STEP1_BTN, this::download));
        steps.addView(step(2, current, false, names().text(Copy.VD_STEP2_TITLE), names().text(Copy.VD_STEP2_BODY), names().buildPath(),
                buildNote(), Copy.VD_STEP2_BTN, () -> settings(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))));
        // B7：配对改成单独一页（按真机机制写的 5 步 + 通知示意图），第 3 步只负责把人带过去
        steps.addView(step(3, current, false, Copy.VD_STEP3_TITLE, Copy.VD_STEP3_BODY,
                null, null, Copy.VD_STEP3_BTN, this::openPair));
        steps.addView(startStep(4, current, phase, Copy.VD_STEP4_TITLE));
        steps.addView(grantStep(5, current, denied));
        content.addView(steps, ui.topMargin(PhoneUi.fillW(), 16));
        if (current == 4 && VdUi.showRepair(phase)) content.addView(repairCard(VdUi.repairEmphasized(phase, s.tries)),
                ui.topMargin(PhoneUi.fillW(), 12));
        content.addView(ui.tip("info", Copy.VD_SETUP_WHY), ui.topMargin(PhoneUi.fillW(), 12));
        content.addView(ui.tip("shield", Copy.VD_SETUP_SCOPE), ui.topMargin(PhoneUi.fillW(), 10));
    }

    /** 引导段：文案里 **…** 的部分加粗、用 text1（检视 m3）。 */
    TextView lead(String value) {
        TextView lead = ui.text(ui.marked(value), PhoneType.VD_LEAD, ui.c.text2);
        lead.setPadding(ui.dp(4), ui.dp(2), ui.dp(4), 0);
        return lead;
    }

    /** 步骤列表容器（§12.2 .vsteps）：左右 14，分隔线不到边。 */
    LinearLayout steps() {
        LinearLayout steps = ui.group();
        steps.setPadding(ui.dp(14), ui.dp(2), ui.dp(14), ui.dp(2));
        return steps;
    }

    /** 设置成功卡（§12.2 .vok，dev-verify-4 A3）：内边距 18 / 16，左 32 实心琥珀圆 + 深色对勾，标题 16 sp 600。 */
    private View setupDone() { return okCard(Copy.VD_OK_TITLE, Copy.VD_OK_BODY); }

    /** 设置成功卡（V10；内置路径换标题和正文）。 */
    View okCard(String title, String body) {
        LinearLayout card = ui.hbox();
        card.setGravity(Gravity.TOP);
        card.setPadding(ui.dp(16), ui.dp(18), ui.dp(16), ui.dp(18));
        card.setBackground(ui.rect(ui.c.surface1, 14, ui.c.amberLine, 1));
        FrameLayout ok = new FrameLayout(activity);
        ok.setBackground(ui.rect(ui.c.amber, 16));
        ok.addView(ui.icon("check", 18, ui.c.ink), new FrameLayout.LayoutParams(ui.dp(18), ui.dp(18), Gravity.CENTER));
        card.addView(ok, PhoneUi.lp(ui.dp(32), ui.dp(32)));
        LinearLayout words = ui.vbox();
        words.addView(ui.text(title, PhoneType.VD_OK_TITLE, ui.c.text1));
        words.addView(ui.text(body, PhoneType.NOTICE_BODY, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 2));
        LinearLayout.LayoutParams wp = PhoneUi.weight1();
        wp.leftMargin = ui.dp(12);
        card.addView(words, wp);
        return card;
    }

    /**
     * V10 底部主按钮（原型 vdsetupdone）：选过 App → 「完成」，改成单独投、回首页并轻提示；
     * 没选过 → 「选择要投的 App」，进选 App 页。
     */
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
    void dockButton(String label, Runnable action) { dock(label, action); }

    private void dock(String label, Runnable action) {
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

    /** 两条设置路径和助手管理页共用同一套序号、完成标志和错误样式。 */
    LinearLayout stepRow(int index, boolean active, boolean complete, boolean error) {
        LinearLayout row = ui.hbox();
        row.setGravity(Gravity.TOP);
        row.setPadding(0, ui.dp(14), 0, ui.dp(14));
        TextView number = ui.text(complete ? "✓" : Integer.toString(index), PhoneType.ROW_ADDR,
                complete ? ui.c.amberText : active ? error ? ui.c.red : ui.c.ink : ui.c.text2);
        number.setGravity(Gravity.CENTER);
        number.setBackground(ui.rect(complete ? ui.c.surface2 : active && !error ? ui.c.amber : 0, 13,
                active && error ? ui.c.red : ui.c.line2, active && !error || complete ? 0 : 1.5f));
        row.addView(number, PhoneUi.lp(ui.dp(26), ui.dp(26)));
        return row;
    }

    View step(int index, int current, boolean error, String title, String body, String path, String note,
            String label, Runnable action) {
        boolean active = index == current;
        boolean complete = index < current;
        LinearLayout row = stepRow(index, active, complete, error);
        LinearLayout words = ui.vbox();
        words.addView(ui.text(title, active ? PhoneType.VD_STEP_TITLE : PhoneType.VD_STEP_TITLE_DIM,
                active ? ui.c.text1 : ui.c.text2));
        // 原型顺序：说明 → 路径小标签 → 补充说明 → 按钮（dev-verify-4 C2）。已完成 / 未到只收起说明，
        // 路径小标签照常显示（C1）
        if (active) words.addView(ui.text(marked(body, error ? ui.c.red : ui.c.text1), PhoneType.VD_STEP_BODY,
                error ? ui.c.red : ui.c.text2), ui.topMargin(PhoneUi.fillW(), 3));
        if (path != null) words.addView(breadcrumb(path), ui.topMargin(PhoneUi.fillW(), 6));
        if (active) {
            if (note != null) words.addView(ui.text(note, PhoneType.VD_STEP_NOTE, ui.c.text3),
                    ui.topMargin(PhoneUi.fillW(), 2));
            if (label != null) {
                TextView button = ui.nbtn(label, v -> action.run());
                button.setTextColor(ui.c.ink);
                ui.clickable(button, ui.rect(ui.c.amber, 22), 22, v -> action.run());
                words.addView(button, ui.topMargin(PhoneUi.wrap(), 10));
            }
        }
        LinearLayout.LayoutParams p = PhoneUi.weight1();
        p.leftMargin = ui.dp(12);
        row.addView(words, p);
        return row;
    }

    /**
     * 「启动 Shizuku」那一步（第一次设置第 4 步、重新激活第 2 步）：说明和按钮按镜投自己的启动判定换
     * （dev-verify-5-user B7 改进方案 C）。点按钮 = 记下「去点启动了」再打开 Shizuku。
     */
    private View startStep(int index, int current, ShizukuStartWatch.Phase phase, String title) {
        boolean failed = index == current && VdUi.startFailed(phase);
        return step(index, current, failed, title, VdUi.startBody(phase), null, null, VdUi.startButton(phase),
                this::tryStart);
    }

    private View grantStep(int index, int current, boolean denied) {
        return step(index, current, denied, Copy.VD_STEP5_TITLE, denied ? Copy.VD_STEP5_DENIED : Copy.VD_STEP5_BODY,
                null, null, denied ? Copy.VD_STEP5_RETRY : Copy.VD_STEP5_BTN,
                () -> { if (test == null) shizuku.requestPermission(REQ_SHIZUKU); });
    }

    /**
     * 去 Shizuku 点启动：跳转成功发出后才登记一次尝试并马上刷新（检视 m1：打不开 Shizuku 不记尝试，给可执行提示）。
     * 10 秒从这里起算，所以文案只说「还没收到启动成功的消息」，不说用户点没点。
     */
    private void tryStart() {
        if (test != null) return;
        if (!openShizuku()) {
            activity.showSnack(Copy.VD_SNACK_NO_SHIZUKU, "alert", 4000);
            return;
        }
        shizuku.watch().tryStart(shizuku.now());
        statusChanged();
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

    /**
     * 「重新配对」卡（B7 改进方案 A）：重新激活页和第一次设置第 4 步下面都有；点了启动 10 秒还没起来时强调
     * （琥珀描边 + 实心按钮）。
     */
    private View repairCard(boolean emphasized) {
        LinearLayout card = ui.hbox();
        card.setGravity(Gravity.TOP);
        card.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        card.setBackground(ui.rect(ui.c.surface1, 14, emphasized ? ui.c.amberLine : ui.c.line, 1));
        ImageView icon = ui.icon("refresh", 18, emphasized ? ui.c.amberText : ui.c.text2);
        LinearLayout.LayoutParams ip = PhoneUi.lp(ui.dp(18), ui.dp(18));
        ip.topMargin = ui.dp(2);
        card.addView(icon, ip);
        LinearLayout words = ui.vbox();
        words.addView(ui.text(Copy.VD_REPAIR_TITLE, PhoneType.ROW_TITLE, ui.c.text1));
        words.addView(ui.text(Copy.VD_REPAIR_BODY, PhoneType.HELP, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 3));
        TextView button = ui.nbtn(Copy.VD_REPAIR_BTN, v -> openPair());
        if (emphasized) {
            button.setTextColor(ui.c.ink);
            ui.clickable(button, ui.rect(ui.c.amber, 22), 22, v -> openPair());
        }
        words.addView(button, ui.topMargin(PhoneUi.wrap(), 10));
        LinearLayout.LayoutParams wp = PhoneUi.weight1();
        wp.leftMargin = ui.dp(12);
        card.addView(words, wp);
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

    /**
     * 配对页（dev-verify-5-user B7 改进方案 B，V34）。所有步骤一次展开（镜投判断不了配对进行到哪一步，用户要先看一遍
     * 再一口气做完），附通知栏示意图和「一直在搜索」的办法；底部主按钮 = 配对好了，去 Shizuku 点启动。
     */
    private void renderPair() {
        if (page != Page.PAIR) return;
        drawnState = Page.PAIR;
        LinearLayout content = page(pairParent == Page.REACTIVATE ? Copy.VD_PAIR_TITLE_AGAIN : Copy.VD_PAIR_TITLE);
        content.addView(lead(Copy.VD_PAIR_LEAD), PhoneUi.fillW());
        LinearLayout steps = steps();
        steps.addView(guide(1, Copy.VD_PAIR1_TITLE, Copy.VD_PAIR1_BODY, names().wirelessPath(), names().text(Copy.VD_PAIR1_NOTE),
                Copy.VD_PAIR1_BTN, this::wirelessDebugging, null));
        steps.addView(guide(2, Copy.VD_PAIR2_TITLE, Copy.VD_PAIR2_BODY, null, null, Copy.VD_PAIR2_BTN,
                this::openShizukuForPairing, null));
        steps.addView(guide(3, Copy.VD_PAIR3_TITLE, Copy.VD_PAIR3_BODY, null, null, null, null, null));
        steps.addView(guide(4, Copy.VD_PAIR4_TITLE, Copy.VD_PAIR4_BODY, null, null, null, null,
                notificationSketch(ui.icon("bell", 12, ui.c.amberText), Copy.VD_SKETCH_APP, Copy.VD_SKETCH_TITLE,
                        Copy.VD_SKETCH_INPUT, Copy.VD_SKETCH_FIELD, Copy.VD_SKETCH_CAP)));
        steps.addView(guide(5, Copy.VD_PAIR5_TITLE, Copy.VD_PAIR5_BODY, null, null, null, null, null));
        content.addView(steps, ui.topMargin(PhoneUi.fillW(), 16));
        content.addView(stuckCard(), ui.topMargin(PhoneUi.fillW(), 12));
        dock(Copy.VD_PAIR_CTA, this::pairDone);
    }

    /** 配对页底部主按钮：记下配对过了，回到原页，再去 Shizuku 点启动（回来时原页按启动判定显示）。 */
    private void pairDone() {
        if (test == null) activity.getPreferences(0).edit().putBoolean(PAIRED, true).apply();
        if (pairParent == Page.SETUP || pairParent == Page.REACTIVATE) {
            page = pairParent;
            drawnState = null;
            renderSetup(snapshot());
        } else {
            close();
        }
        tryStart();
    }

    /** 配对页的一步：所有内容都展开；序号圈用中性样式（这页没有「当前步」）。 */
    private View guide(int index, String title, String body, String path, String note, String label,
                       Runnable action, View extra) {
        LinearLayout row = ui.hbox();
        row.setGravity(Gravity.TOP);
        row.setPadding(0, ui.dp(14), 0, ui.dp(14));
        TextView number = ui.text(Integer.toString(index), PhoneType.ROW_ADDR, ui.c.text1);
        number.setGravity(Gravity.CENTER);
        number.setBackground(ui.rect(ui.c.surface2, 13));
        row.addView(number, PhoneUi.lp(ui.dp(26), ui.dp(26)));
        LinearLayout words = ui.vbox();
        words.addView(ui.text(title, PhoneType.VD_STEP_TITLE, ui.c.text1));
        words.addView(ui.text(marked(body, ui.c.text1), PhoneType.VD_STEP_BODY, ui.c.text2),
                ui.topMargin(PhoneUi.fillW(), 3));
        if (path != null) words.addView(breadcrumb(path), ui.topMargin(PhoneUi.fillW(), 6));
        if (note != null) words.addView(ui.text(note, PhoneType.VD_STEP_NOTE, ui.c.text3),
                ui.topMargin(PhoneUi.fillW(), 2));
        if (extra != null) words.addView(extra, ui.topMargin(PhoneUi.fillW(), 10));
        if (label != null) words.addView(ui.nbtn(label, v -> action.run()), ui.topMargin(PhoneUi.wrap(), 10));
        LinearLayout.LayoutParams p = PhoneUi.weight1();
        p.leftMargin = ui.dp(12);
        row.addView(words, p);
        return row;
    }

    /** 「通知一直是正在搜索」卡：10 秒没变点通知解冻；超过 3 分钟停止搜索重来（B7 真机事实 3）。 */
    private View stuckCard() {
        LinearLayout card = ui.hbox();
        card.setGravity(Gravity.TOP);
        card.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        card.setBackground(ui.rect(ui.c.surface1, 14, ui.c.amberLine, 1));
        LinearLayout.LayoutParams ip = PhoneUi.lp(ui.dp(18), ui.dp(18));
        ip.topMargin = ui.dp(2);
        card.addView(ui.icon("bell", 18, ui.c.amberText), ip);
        LinearLayout words = ui.vbox();
        words.addView(ui.text(Copy.VD_PAIR_STUCK_TITLE, PhoneType.ROW_TITLE, ui.c.text1));
        words.addView(ui.text(marked(Copy.VD_PAIR_STUCK_10S, ui.c.text1), PhoneType.HELP, ui.c.text2),
                ui.topMargin(PhoneUi.fillW(), 6));
        words.addView(ui.text(marked(Copy.VD_PAIR_STUCK_BG, ui.c.text1), PhoneType.HELP, ui.c.text2),
                ui.topMargin(PhoneUi.fillW(), 6));
        words.addView(ui.text(marked(Copy.VD_PAIR_STUCK_3MIN, ui.c.text1), PhoneType.HELP, ui.c.text2),
                ui.topMargin(PhoneUi.fillW(), 6));
        LinearLayout.LayoutParams wp = PhoneUi.weight1();
        wp.leftMargin = ui.dp(12);
        card.addView(words, wp);
        return card;
    }

    /** Shizuku 配对第 4 步与内置配对共用的通知示意图。整块读屏只读一遍说明文字。 */
    View notificationSketch(View icon, String appName, String title, String button, String hint, String caption) {
        LinearLayout box = ui.vbox();
        box.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(12));
        box.setBackground(ui.rect(ui.c.bg, 14, ui.c.line2, 1));
        LinearLayout head = ui.hbox();
        View handle = new View(activity);
        handle.setBackground(ui.rect(ui.c.line2, 2));
        head.addView(ui.text(Copy.VD_SKETCH_HEAD, PhoneType.VD_STEP_NOTE, ui.c.text3), PhoneUi.weight1());
        head.addView(handle, PhoneUi.lp(ui.dp(28), ui.dp(4)));
        box.addView(head, PhoneUi.fillW());

        LinearLayout card = ui.vbox();
        card.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(12));
        card.setBackground(ui.rect(ui.c.surface2, 12));
        LinearLayout app = ui.hbox();
        FrameLayout dot = new FrameLayout(activity);
        dot.setBackground(ui.rect(ui.c.amberSoft, 9));
        dot.addView(icon, new FrameLayout.LayoutParams(ui.dp(12), ui.dp(12), Gravity.CENTER));
        app.addView(dot, PhoneUi.lp(ui.dp(18), ui.dp(18)));
        LinearLayout.LayoutParams an = PhoneUi.wrap();
        an.leftMargin = ui.dp(6);
        app.addView(ui.text(appName, PhoneType.VD_STEP_NOTE, ui.c.text2), an);
        card.addView(app, PhoneUi.fillW());
        card.addView(ui.text(title, PhoneType.ROW_TITLE, ui.c.text1), ui.topMargin(PhoneUi.fillW(), 6));

        LinearLayout actions = ui.hbox();
        TextView input = ui.text(button, PhoneType.VD_STEP_NOTE, ui.c.amberText);
        input.setGravity(Gravity.CENTER);
        input.setPadding(ui.dp(10), 0, ui.dp(10), 0);
        input.setMinHeight(ui.dp(28));
        input.setBackground(ui.rect(ui.c.amberSoft, 14, ui.c.amber, 1.5f));
        actions.addView(input, PhoneUi.wrap());
        actions.addView(marker(1), markerLp());
        // 检视 m3：「停止搜索」只在搜索阶段出现，找到服务后的通知里只有「输入配对码」，示意图不画它
        card.addView(actions, ui.topMargin(PhoneUi.fillW(), 8));

        LinearLayout field = ui.hbox();
        field.setPadding(ui.dp(10), 0, ui.dp(6), 0);
        field.setMinimumHeight(ui.dp(32));
        field.setBackground(ui.rect(ui.c.bg, 10, ui.c.amberLine, 1.5f));
        field.addView(ui.text(hint, PhoneType.VD_STEP_NOTE, ui.c.text3), PhoneUi.weight1());
        field.addView(ui.icon("chev", 16, ui.c.amberText), PhoneUi.lp(ui.dp(16), ui.dp(16)));
        LinearLayout fieldRow = ui.hbox();
        fieldRow.addView(field, PhoneUi.weight1());
        fieldRow.addView(marker(2), markerLp());
        card.addView(fieldRow, ui.topMargin(PhoneUi.fillW(), 8));
        box.addView(card, ui.topMargin(PhoneUi.fillW(), 8));

        box.addView(ui.text(caption, PhoneType.VD_STEP_NOTE, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 8));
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
        LinearLayout.LayoutParams p = PhoneUi.lp(ui.dp(18), ui.dp(18));
        p.leftMargin = ui.dp(6);
        p.gravity = Gravity.CENTER_VERTICAL;
        return p;
    }

    /** 「其他品牌多叫…」只在不知道这台手机怎么叫时写。 */
    String buildNote() {
        return names().known() ? null : Copy.VD_STEP2_NOTE;
    }

    /**
     * 路径小标签（§12.2 .crumb，dev-verify-4 A4）：每段是一枚独立的小胶囊（surface2 底、圆角 6、左右 7、高 22），
     * 段间「›」用 text3，整条放不下时换行（横向间距 4、行距 2）。
     */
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

    private boolean launch(Intent intent, int flags) {
        try {
            activity.startActivity(new Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | flags));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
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
        if (test != null) return false;
        Intent intent = activity.getPackageManager().getLaunchIntentForPackage(ShizukuClient.MANAGER_PACKAGE);
        return intent != null && launch(intent, 0);
    }

    private boolean open(Intent intent) {
        if (test != null) return false;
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

    /** 当前二级页的根（底部操作坞加在这里）。 */
    private LinearLayout pageRoot;

    LinearLayout page(String title) {
        return page(title, null);
    }

    /** 上一次 {@link #page} 的滚动区和它的「同一页」标识（{@code keepKey}）。 */
    private ScrollView pageScroll;
    private Object pageScrollKey;

    /**
     * @param keepKey 同一页按新状态重画时传同一个标识：和上一页相同、上一页还在屏幕上时保留滚动位置（走查 #11，第 25 轮：
     *                点「遇到问题？」展开后整页重建，原来会跳回顶部）；null = 新页面，从顶部开始
     */
    LinearLayout page(String title, Object keepKey) {
        int keepY = keepKey != null && keepKey.equals(pageScrollKey) && pageScroll != null
                && pageScroll.isAttachedToWindow() ? pageScroll.getScrollY() : 0;
        LinearLayout root = ui.vbox();
        root.setFocusableInTouchMode(true);
        root.setBackgroundColor(ui.c.bg);
        LinearLayout top = ui.hbox();
        FrameLayout back = new FrameLayout(activity);
        back.setContentDescription(Copy.VD_PAGE_BACK);
        back.addView(ui.icon("arrowl", 22, ui.c.text1), new FrameLayout.LayoutParams(ui.dp(22), ui.dp(22), Gravity.CENTER));
        ui.clickable(back, ui.rect(0, 24), 24, v -> back());
        top.addView(back, PhoneUi.lp(ui.dp(48), ui.dp(48)));
        TextView name = ui.text(title, PhoneType.DIALOG_TITLE, ui.c.text1);
        PhoneType.singleLine(name);
        top.addView(name, PhoneUi.weight1());
        top.setPadding(ui.dp(8), 0, ui.dp(20), 0);
        root.addView(top, PhoneUi.lp(-1, ui.dp(56)));
        ScrollView scroll = new ScrollView(activity);
        scroll.setEdgeEffectColor(ui.c.amber);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout content = ui.vbox();
        content.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(24));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        pageScroll = scroll;
        pageScrollKey = keepKey;
        if (keepY > 0) keepScroll(scroll, keepY);
        pageRoot = root;
        activity.showVdOverlay(root);
        root.requestFocus();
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
        clear.addView(ui.icon("x", 18, ui.c.text2), new FrameLayout.LayoutParams(ui.dp(18), ui.dp(18), Gravity.CENTER));
        ui.clickable(clear, ui.rect(0, 20), 20, v -> search.setText(""));
        field.addView(clear, PhoneUi.lp(ui.dp(40), ui.dp(40)));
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
                result.addView(skeleton(), ui.topMargin(PhoneUi.fillW(), 16));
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
                ui.topMargin(PhoneUi.fillW(), 12));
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
            row.addView(box, PhoneUi.lp(ui.dp(38), ui.dp(38)));
            LinearLayout bars = ui.vbox();
            View title = new View(activity);
            title.setBackground(ui.rect(ui.c.surface2, 6));
            bars.addView(title, PhoneUi.lp(ui.dp(i % 2 == 0 ? 96 : 72), ui.dp(14)));
            View sub = new View(activity);
            sub.setBackground(ui.rect(ui.c.surface2, 5));
            bars.addView(sub, ui.topMargin(PhoneUi.lp(ui.dp(48), ui.dp(10)), 8));
            LinearLayout.LayoutParams bp = PhoneUi.weight1();
            bp.leftMargin = ui.dp(14);
            row.addView(bars, bp);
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
                out.addView(card, ui.topMargin(PhoneUi.fillW(), 16));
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
