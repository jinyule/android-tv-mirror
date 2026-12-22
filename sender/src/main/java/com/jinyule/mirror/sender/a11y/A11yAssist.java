package com.jinyule.mirror.sender.a11y;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.widget.Toast;

import com.jinyule.mirror.sender.R;
import com.jinyule.mirror.sender.adb.AdbLog;
import com.jinyule.mirror.sender.adb.AdbPairingCoordinator;
import com.jinyule.mirror.sender.adb.AdbPairingSession;
import com.jinyule.mirror.sender.adb.WirelessDebugSwitch;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 「让镜投帮你点」的一次过程（DAY-a11y-pairing，用户 12-20 选定）：用户在镜投里点了「帮我点」之后，替用户在系统设置里
 * 连点版本号打开开发者选项 → 进无线调试 → 拨开关 → 点「使用配对码配对设备」→ 读码配对 → 回到镜投。
 *
 * <p>规矩：只在用户点了之后的这一段时间里干活（{@link #active}），服务平时收到事件直接丢；只看系统设置的窗口，别的窗口只看
 * 是哪个包；系统确认框（允许此网络、允许 USB 调试、锁屏密码）停手等用户；读到的码只交给配对，不写日志、不落地；
 * 找不到、超时、用户离开设置 → 交回手动。「用时才打开」：服务原本不在系统列表里时临时加进去，做完拿掉
 * （{@link A11ySwitch}）。全部在主线程上跑（写系统设置、等配对结果在后台线程）。
 */
public final class A11yAssist {
    private static final String TAG = "镜投.帮你点";
    private static final String CLEANUP_PREFS = "a11y_assist";
    private static final String PENDING_CLEANUP = "temporary_enable_pending_cleanup";
    private static final String LEGACY_MIGRATION_DONE = "legacy_cleanup_migration_done";

    public enum Phase {
        IDLE,
        /** 正在把镜投临时加进无障碍列表、等服务连上。 */
        ENABLING,
        /** 正在点。 */
        RUNNING,
        /** 系统弹框、密码框在等用户。 */
        CONFIRM,
        /** 无线调试开关系统不给看、点不了，在等用户自己打开（荣耀 MagicOS 8）。 */
        USER_SWITCH,
        /** 配对码弹框开着，在读码。 */
        READING,
        /** 读到码，正在配对。 */
        PAIRING,
        DONE,
        /** 没点成，交回手动。 */
        FAILED,
        /** 用户离开了设置或点了「我自己来」。 */
        STOPPED;

        public boolean active() {
            return this == ENABLING || this == RUNNING || this == CONFIRM || this == USER_SWITCH || this == READING
                    || this == PAIRING;
        }
    }

    /** 页面上能给哪种入口。 */
    public enum Mode {
        /** 服务已连上：直接帮你点。 */
        READY,
        /** 服务没开，但镜投能临时打开它（助手在跑或镜投有修改系统设置的授权）。 */
        TEMP,
        /** 只能请用户在系统里打开（首次设置）。 */
        MANUAL
    }

    public interface Listener {
        void onAssistChanged();
    }

    static final long TICK_MS = 400;
    static final long TAP_GAP_MS = 250;
    static final long SWITCH_SETTLE_MS = 1_200;
    static final long SCROLL_MS = 700;
    /** 点的阶段（含等用户点系统框）最长多久。 */
    static final long NAV_MS = 120_000;
    /** 读码、配对最长多久。 */
    static final long READ_MS = 180_000;
    /** 临时打开后等服务连上多久。 */
    static final long ENABLE_WAIT_MS = 8_000;
    /** 首次设置：点「去打开无障碍」后多久之内连上就接着帮你点。 */
    static final long ARM_MS = 5 * 60_000;
    static final long PAIR_WAIT_S = 30;
    /**
     * 首次设置用户刚打开开关：有的系统（vivo）点开关时服务就连上了，「允许」框随后才出来。
     * 前台连续这么多次没有系统框、详情页上镜投的开关也已打开才开始，免得盖掉用户要自己点的框（vivo 的确认框对服务不可见）。
     */
    static final int ARM_QUIET_TICKS = 6;
    /** 详情页内容系统不给看、只能凭窗口标题认时，多看几次再开始。 */
    static final int ARM_HIDDEN_TICKS = 10;
    /** 加不上浮层时用轻提示：等用户自己打开开关，隔多久再提示一次（等多久就提示多久）。 */
    static final long USER_SWITCH_TOAST_MS = 10_000;
    /** 等的时候读到无线调试打开了：时限顺延这么久，够重开设置页、点到配对入口（真机约 5 秒）。一次帮你点只顺延一次。 */
    static final long WD_ON_EXTRA_MS = 30_000;
    /** 连续这么多次看到前台不是设置才算用户离开（切页面的瞬间可能短暂看错）。 */
    static final int OTHER_TICKS = 3;
    /** 回镜投：startActivity 后多久看一眼回没回来。 */
    static final long RETURN_CHECK_MS = 800;
    /** 回镜投：最多按几次「返回」（设置里一般两三层）。 */
    static final int MAX_BACKS = 5;
    /** 回镜投：最多看几次（含等弹框、等窗口）。 */
    static final int MAX_RETURN_CHECKS = 15;

    /** 镜投界面在不在前台（MainActivity onResume / onPause 报）。 */
    private static volatile boolean appVisible;

    public static void setAppVisible(boolean v) {
        appVisible = v;
    }

    /** 镜投界面在不在前台。 */
    public static boolean appVisible() {
        return appVisible;
    }

    /** 回镜投的一步怎么走。 */
    enum BackStep { DONE, BACK, WAIT, GIVE_UP }

    /**
     * 回镜投时每看一次决定怎么走（纯函数，单测）。startActivity 在一些系统上被后台启动限制悄悄拦掉（iQOO 12-20 实测），
     * 所以没回来时在系统设置里按「返回」一层层退出来（设置是从镜投打开的，退完就回到镜投）。
     * 只在前台是系统设置、没有弹框时按；前台是别的 App 就不按；系统界面、拿不到窗口时等一下。
     */
    static BackStep backStep(boolean appVisible, MirrorA11yService.FrontKind kind, boolean modal, int backs, int checks) {
        if (appVisible) return BackStep.DONE;
        if (checks >= MAX_RETURN_CHECKS) return BackStep.GIVE_UP;
        if (kind == null) return BackStep.GIVE_UP;
        switch (kind) {
            case SETTINGS:
                if (modal) return BackStep.WAIT;
                return backs >= MAX_BACKS ? BackStep.GIVE_UP : BackStep.BACK;
            case SYSTEM:
            case UNKNOWN:
                return BackStep.WAIT;
            case OTHER:
            default:
                return BackStep.GIVE_UP;
        }
    }

    @android.annotation.SuppressLint("StaticFieldLeak") // 只存 Application Context，服务是弱引用
    private static A11yAssist instance;

    public static synchronized A11yAssist get(Context context) {
        if (instance == null) instance = new A11yAssist(context.getApplicationContext());
        return instance;
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "镜投-帮你点"));
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Runnable tick = this::tick;
    private final LookTimer look = new LookTimer();

    /** 弱引用：单例不留住服务（lint StaticFieldLeak）。 */
    private java.lang.ref.WeakReference<MirrorA11yService> serviceRef = new java.lang.ref.WeakReference<>(null);
    private Phase phase = Phase.IDLE;
    private SettingsNav.Goal goal;
    private SettingsNav nav;
    private SettingsNav.Labels labels;
    private String settingsPkg;
    private long navDeadline, readDeadline, enableDeadline;
    private boolean settingsSeen;
    /** 这一次是镜投临时把服务加进列表的：做完拿掉。 */
    private boolean tempEnabled;
    private final Set<String> tried = new HashSet<>();
    private SettingsNav.Goal armedGoal;
    private long armedUntil;
    /** arm 前系统列表是否已经有镜投，避免把用户原本手动开的服务认成镜投打开。 */
    private boolean armWasListed;
    private String lastWhy;
    private boolean userAsked;
    private long switchToastAt;
    /** 「请打开开关」的轻提示：一离开那个状态就撤掉，免得盖在别的页面上让人点错开关。 */
    private Toast switchToast;
    private final HintOverlay hint;
    private boolean wdSeenOff, wdExtended;
    private int otherTicks;
    private int armQuiet;
    private final Runnable armWait = this::armWait;
    private final Runnable returnCheck = this::returnCheck;
    private boolean returning;
    private boolean removeAfterReturn;
    private int backs;
    private int returnChecks;

    /** 单测直接造；App 里用 {@link #get}。 */
    A11yAssist(Context app) {
        this(app, new HintOverlay());
    }

    A11yAssist(Context app, HintOverlay hint) {
        this.app = app;
        this.hint = hint;
        migrateLegacyOpen();
        recoverPendingCleanup();
    }

    private MirrorA11yService service() {
        return serviceRef.get();
    }

    // ---- 给页面用 ----

    public void addListener(Listener l) { listeners.add(l); }

    public void removeListener(Listener l) { listeners.remove(l); }

    public Phase phase() { return phase; }

    public SettingsNav.Goal goal() { return goal; }

    public boolean active() { return phase.active(); }

    public boolean connected() { return service() != null; }

    /** 进程启动、助手绑定或服务重新连上时补做上次临时打开留下的幂等清理。 */
    public void recoverPendingCleanup() {
        main.post(() -> {
            if (phase.active()) return;
            scheduleRemove(0);
        });
    }

    /** 此刻能给哪种入口（实时查）。 */
    public Mode mode() {
        if (service() != null) return Mode.READY;
        return A11ySwitch.canWrite(app) ? Mode.TEMP : Mode.MANUAL;
    }

    /** 首次设置：用户点了「去打开无障碍」，{@link #ARM_MS} 内服务连上就自动接着做 {@code g}。 */
    public void armAfterEnable(SettingsNav.Goal g) {
        armedGoal = g;
        armedUntil = SystemClock.elapsedRealtime() + ARM_MS;
        armWasListed = A11ySwitch.listed(app);
        AdbLog.i(TAG, "等用户在系统里打开无障碍，连上后接着帮你点（" + g + "）");
    }

    /** 帮你点（主线程）。已经在做就不重来。 */
    public void start(SettingsNav.Goal g) {
        if (phase.active()) return;
        armedGoal = null;
        goal = g;
        tried.clear();
        settingsSeen = false;
        otherTicks = 0;
        main.removeCallbacks(armWait);
        main.removeCallbacks(returnCheck);
        returning = false;
        removeAfterReturn = false;
        tempEnabled = false;
        lastWhy = null;
        if (service() != null) {
            begin();
            return;
        }
        if (!A11ySwitch.canWrite(app)) {
            AdbLog.i(TAG, "无障碍没开，也没有办法临时打开");
            finish(Phase.FAILED, "无障碍没开");
            return;
        }
        // 先记下这次是镜投尝试打开的，进程在 set(true) 返回前被杀也不能丢掉待清理。
        boolean wasListed = A11ySwitch.listed(app);
        if (ownsTemporaryEnable(wasListed)) markCleanupPending();
        set(Phase.ENABLING);
        enableDeadline = SystemClock.elapsedRealtime() + ENABLE_WAIT_MS;
        worker.execute(() -> {
            boolean ok = A11ySwitch.set(app, true);
            main.post(() -> {
                if (!ok) {
                    if (phase == Phase.ENABLING) finish(Phase.FAILED, "临时打开无障碍没成");
                    return;
                }
                tempEnabled = isCleanupPending();
                // set(true) 可能在用户点停止后才完成，仍要检查并补 set(false)。
                if (shouldCleanupAfterEnable(phase == Phase.ENABLING, isCleanupPending(), true)) {
                    scheduleRemove(0);
                    return;
                }
                if (service() != null) begin();
                else schedule(TICK_MS);
            });
        });
    }

    /** 用户点了「不用了，我自己来」。 */
    public void stop() {
        if (!phase.active()) return;
        finish(Phase.STOPPED, "用户自己来");
    }

    /** 页面看过结果后清掉（回到可以再点的样子）。 */
    public void acknowledge() {
        if (!phase.active() && phase != Phase.IDLE) set(Phase.IDLE);
    }

    /**
     * 助手就绪后（不在主线程）：服务在列表里、又没在帮用户点，就拿掉（「用时才打开」：首次设置时用户在系统里亲手开的，
     * 配好后替用户关掉）。
     */
    public static void helperReady(Context context) {
        A11yAssist a = get(context);
        a.main.post(() -> {
            if (a.phase.active() || a.armedGoal != null) return;
            a.scheduleRemove(0);
        });
    }

    // ---- 服务 ----

    void attach(MirrorA11yService s) {
        serviceRef = new java.lang.ref.WeakReference<>(s);
        AdbLog.i(TAG, "无障碍服务连上");
        if (phase == Phase.ENABLING) {
            begin();
        } else if (!phase.active() && armedGoal != null && SystemClock.elapsedRealtime() < armedUntil) {
            if (ownsArmedEnable(armWasListed, A11ySwitch.listed(app))) markCleanupPending();
            armQuiet = 0;
            main.removeCallbacks(armWait);
            main.postDelayed(armWait, TICK_MS);
        } else if (!phase.active() && armedGoal == null) {
            recoverPendingCleanup();
        }
        notifyListeners();
    }

    void detach(MirrorA11yService s) {
        if (service() != s) return;
        serviceRef = new java.lang.ref.WeakReference<>(null);
        main.removeCallbacks(armWait);
        AdbLog.i(TAG, "无障碍服务断开");
        if (phase.active() && phase != Phase.PAIRING) finish(Phase.FAILED, "无障碍断了");
        recoverPendingCleanup();
        notifyListeners();
    }

    /** 设置窗口有变化：尽快看一眼（不在帮用户点时服务不会调到这里）。 */
    void onEvent() {
        if (!phase.active() || phase == Phase.ENABLING) return;
        main.removeCallbacks(tick);
        main.postDelayed(tick, look.onEvent(SystemClock.elapsedRealtime()));
    }

    // ---- 过程 ----

    /** 刚打开开关：等系统的确认框都没了再开始（框留给用户点）。 */
    private void armWait() {
        MirrorA11yService s = service();
        SettingsNav.Goal g = armedGoal;
        if (s == null || g == null || phase.active()) return;
        if (SystemClock.elapsedRealtime() > armedUntil) {
            armedGoal = null;
            recoverPendingCleanup();
            AdbLog.i(TAG, "等太久，不自动接着点了");
            return;
        }
        String pkg = s.settingsPackage();
        MirrorA11yService.Front f = pkg == null ? null : s.front(pkg);
        String label = app.getString(R.string.a11y_service_label);
        boolean hidden = hiddenOwnPage(f, label);
        boolean quiet = f != null && (hidden || f.kind == MirrorA11yService.FrontKind.OTHER
                || (f.kind == MirrorA11yService.FrontKind.SETTINGS && !f.page.modal() && !f.page.labelledSwitchOff(label)));
        String seen = f == null ? "null" : f.kind + (hidden ? "/镜投的详情页（内容不给看）" : "") + (f.page == null ? "" : "/" + f.page.title + "/modal=" + f.page.modal()
                + "/n=" + f.page.size());
        if (!seen.equals(lastWhy)) {
            AdbLog.i(TAG, "等系统框：" + seen);
            lastWhy = seen;
        }
        armQuiet = quiet ? armQuiet + 1 : 0;
        if (armQuiet >= (hidden ? ARM_HIDDEN_TICKS : ARM_QUIET_TICKS)) start(g);
        else main.postDelayed(armWait, TICK_MS);
    }

    /**
     * 前台是镜投自己的无障碍详情页、但内容系统不给看：荣耀 MagicOS 8（Android 14）上用户刚点「确定」打开开关，整页都被
     * 标成敏感，服务拿不到根节点，窗口标题还在。确认框的标题不是这个（「使用镜投帮你点」），不会认错。
     */
    static boolean hiddenOwnPage(MirrorA11yService.Front f, String label) {
        return f != null && f.kind == MirrorA11yService.FrontKind.UNKNOWN && f.hiddenTitle != null
                && f.hiddenTitle.trim().equals(label);
    }

    private void begin() {
        MirrorA11yService s = service();
        if (s == null) return;
        settingsPkg = s.settingsPackage();
        if (settingsPkg == null) {
            finish(Phase.FAILED, "找不到系统设置");
            return;
        }
        labels = s.labels(settingsPkg);
        nav = new SettingsNav(goal, labels, SystemClock::elapsedRealtime);
        long now = SystemClock.elapsedRealtime();
        navDeadline = now + NAV_MS;
        readDeadline = 0;
        userAsked = false;
        switchToastAt = 0;
        wdSeenOff = false;
        wdExtended = false;
        set(Phase.RUNNING);
        AdbLog.i(TAG, "开始帮你点（" + goal + "）");
        toast(R.string.a11y_toast_running);
        // 记下这次配对会话是帮你点开的：中途镜投被杀，下次起来时结束它、撤掉常驻的填码通知（DAY2 新问题 B）
        if (goal == SettingsNav.Goal.PAIR) AdbPairingCoordinator.get(app).beginForAssist();
        boolean dev = devOn();
        if (!open(dev ? wirelessIntents() : aboutIntents())) {
            finish(Phase.FAILED, "打不开设置");
            return;
        }
        schedule(800);
    }

    private void tick() {
        if (!phase.active()) return;
        long now = SystemClock.elapsedRealtime();
        MirrorA11yService s = service();
        if (phase == Phase.ENABLING) {
            if (s != null) begin();
            else if (now > enableDeadline) finish(Phase.FAILED, "临时打开后服务没连上");
            else schedule(TICK_MS);
            return;
        }
        if (s == null) {
            finish(Phase.FAILED, "无障碍断了");
            return;
        }
        if (phase == Phase.PAIRING) {
            schedule(TICK_MS);
            return;
        }
        if (pairedNow()) {
            finish(Phase.DONE, "已配好");
            return;
        }
        boolean reading = phase == Phase.READING;
        Boolean wd = WirelessDebugSwitch.read(app);
        extendOnceTurnedOn(wd);
        if (reading ? now > readDeadline : now > navDeadline) {
            finish(Phase.FAILED, reading ? "读码超时" : "点的阶段超时");
            return;
        }
        MirrorA11yService.Front front = s.front(settingsPkg);
        if (front.kind == MirrorA11yService.FrontKind.UNKNOWN) {
            if (front.hiddenTitle != null && !reading) {
                SettingsNav.Action h = nav.hidden(front.hiddenTitle, front.focused, wd);
                note(h.why, h.toString());
                perform(s, h, now);
                return;
            }
            leftWireless();
            note("拿不到前台窗口", "拿不到前台窗口");
            schedule(TICK_MS);
            return;
        }
        if (front.kind != MirrorA11yService.FrontKind.OTHER) otherTicks = 0;
        if (front.kind == MirrorA11yService.FrontKind.SETTINGS) {
            settingsSeen = true;
        } else if (front.kind == MirrorA11yService.FrontKind.SYSTEM) {
            nav.interrupted();
            if (!reading) set(Phase.CONFIRM);
            schedule(TICK_MS);
            return;
        } else {
            leftWireless();
            if (settingsSeen && ++otherTicks >= OTHER_TICKS) {
                finish(Phase.STOPPED, "离开了设置");
                return;
            }
            schedule(TICK_MS);
            return;
        }
        // 配对码弹框（可能是用户自己点开的）：读码
        if (goal == SettingsNav.Goal.PAIR && tryRead(s)) return;
        if (reading) {
            schedule(TICK_MS);
            return;
        }
        SettingsNav.Action a = nav.next(front.page, devOn(), wd);
        note(a.why, a.toString());
        perform(s, a, now);
    }

    /** 用户可能快到时限才打开开关：看到无线调试由关变开，把点的时限顺延一次，不在半路判超时。 */
    private void extendOnceTurnedOn(Boolean wd) {
        if (Boolean.FALSE.equals(wd)) wdSeenOff = true;
        if (wdExtended || !wdSeenOff || !Boolean.TRUE.equals(wd)) return;
        wdExtended = true;
        navDeadline += WD_ON_EXTRA_MS;
    }

    /** 前台不是设置页了（别的 App、桌面、拿不到窗口）：时间重新数，「请打开开关」不留在别的界面上。 */
    private void leftWireless() {
        nav.interrupted();
        if (phase == Phase.USER_SWITCH) set(Phase.RUNNING);
    }

    /** 和上一句不同才写日志。 */
    private void note(String why, String line) {
        if (!why.equals(lastWhy)) AdbLog.i(TAG, line);
        lastWhy = why;
    }

    /** 照决定去点、去翻、去打开，或者结束。 */
    private void perform(MirrorA11yService s, SettingsNav.Action a, long now) {
        long next = TICK_MS;
        switch (a.kind) {
            case CONFIRM:
                set(Phase.CONFIRM);
                break;
            case USER_SWITCH:
                if (!userAsked) navDeadline = Math.max(navDeadline, now + NAV_MS); // 从现在起等用户
                userAsked = true;
                if (phase != Phase.USER_SWITCH) switchToastAt = now; // 刚到这一步、或离开过又回来：马上提示
                set(Phase.USER_SWITCH);
                // 浮层一直显示到离开这个状态；系统不让加时才隔 10 秒弹轻提示
                if (!hint.show(s, app.getString(R.string.a11y_toast_user_switch)) && now >= switchToastAt) {
                    switchToastAt = now + USER_SWITCH_TOAST_MS;
                    switchToast = toast(R.string.a11y_toast_user_switch);
                }
                break;
            case CLICK:
                set(Phase.RUNNING);
                if (!s.click(a.node)) s.tap(a.node);
                next = nav.versionTaps() > 0 && !devOn() ? TAP_GAP_MS : TICK_MS;
                break;
            case TAP:
                set(Phase.RUNNING);
                s.tap(a.node);
                next = nav.versionTaps() > 0 && !devOn() ? TAP_GAP_MS : SWITCH_SETTLE_MS;
                break;
            case SCROLL:
                set(Phase.RUNNING);
                s.scroll(a.node);
                next = SCROLL_MS;
                break;
            case OPEN_WIRELESS:
                set(Phase.RUNNING);
                settingsSeen = false;
                if (!open(wirelessIntents())) {
                    finish(Phase.FAILED, "打不开无线调试页");
                    return;
                }
                next = 800;
                break;
            case DONE:
                finish(Phase.DONE, a.why);
                return;
            case FAIL:
                finish(Phase.FAILED, a.why);
                return;
            default:
                set(Phase.RUNNING);
                break;
        }
        schedule(next);
    }

    /** 每个设置窗口各读一次；读到该配的码就去配。返回 true = 这一轮交给配对了。 */
    private boolean tryRead(MirrorA11yService s) {
        boolean dialog = false;
        for (List<String> texts : s.settingsTexts(settingsPkg)) {
            PairingScreen.Reading r = PairingScreen.read(texts);
            if (r.code == null) continue;
            dialog = true;
            String code = PairingScreen.attempt(r, portFound(), tried);
            if (code == null) continue;
            tried.add(code);
            pair(code, r.port);
            return true;
        }
        if (dialog && phase != Phase.READING) {
            AdbLog.i(TAG, "配对码弹框开着，读码");
            readDeadline = SystemClock.elapsedRealtime() + READ_MS;
            set(Phase.READING);
        }
        return false;
    }

    private void pair(String code, Integer port) {
        set(Phase.PAIRING);
        AdbLog.i(TAG, "读到配对码，去配对（码不记）");
        if (readDeadline == 0) readDeadline = SystemClock.elapsedRealtime() + READ_MS;
        worker.execute(() -> {
            Boolean ok = null;
            try {
                Future<Boolean> f = AdbPairingCoordinator.get(app).submit(code, port, null, false);
                if (f != null) ok = f.get(PAIR_WAIT_S, TimeUnit.SECONDS);
            } catch (Exception e) {
                AdbLog.w(TAG, "等配对结果出错：" + e.getClass().getSimpleName());
            }
            Boolean result = ok;
            main.post(() -> {
                if (phase != Phase.PAIRING) return;
                if (Boolean.TRUE.equals(result) || pairedNow()) {
                    finish(Phase.DONE, "配好了");
                } else {
                    AdbLog.i(TAG, "这个码没配上，等弹框换新码");
                    set(Phase.READING);
                    schedule(TICK_MS);
                }
            });
        });
    }

    private void finish(Phase end, String why) {
        main.removeCallbacks(tick);
        boolean wasActive = phase.active();
        AdbLog.i(TAG, "帮你点结束：" + end + "（" + why + "）");
        set(end);
        // 帮你点不在了：配对会话（如果还开着，交回手动）从此算用户自己的
        if (goal == SettingsNav.Goal.PAIR && wasActive) AdbPairingCoordinator.get(app).assistEnded();
        if (!wasActive && end == Phase.FAILED && service() == null) return;
        MirrorA11yService s = service();
        returning = false;
        if (end == Phase.DONE || end == Phase.FAILED) {
            // 回到镜投：先 startActivity，没回来再在设置里按「返回」退出来（要用服务，拿掉无障碍放到回来之后）
            if (s != null) {
                returning = true;
                backs = 0;
                returnChecks = 0;
                main.postDelayed(() -> backToApp(s), end == Phase.DONE ? 800 : 300);
            }
        }
        // 只清理本次由镜投记下的临时打开。用户自己打开的服务没有待办，不会被误关。
        boolean remove = isCleanupPending();
        removeAfterReturn = remove && returning;
        if (remove && !returning) scheduleRemove(2_000);
        tempEnabled = false;
    }

    private void scheduleRemove(long delayMs) {
        main.postDelayed(() -> worker.execute(() -> {
            if (phase.active() || !isCleanupPending()) return;
            if (!A11ySwitch.listed(app)) {
                clearCleanupPending();
                return;
            }
            if (!shouldAttemptCleanup(isCleanupPending(), true, A11ySwitch.canWrite(app))) return;
            boolean ok = A11ySwitch.set(app, false);
            if (ok && !A11ySwitch.listed(app)) clearCleanupPending();
            AdbLog.i(TAG, "用完拿掉无障碍：" + (ok ? "成功" : "没成，保留待办"));
        }), delayMs);
    }

    private void backToApp(MirrorA11yService s) {
        if (!returning) return;
        try {
            s.startActivity(new Intent().setClassName(s, "com.jinyule.mirror.sender.MainActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "回不到镜投", e);
        }
        main.postDelayed(returnCheck, RETURN_CHECK_MS);
    }

    private void returnCheck() {
        if (!returning) return;
        MirrorA11yService s = service();
        BackStep step;
        if (s == null) {
            step = appVisible ? BackStep.DONE : BackStep.GIVE_UP;
        } else {
            MirrorA11yService.Front f = settingsPkg == null ? null : s.front(settingsPkg);
            step = backStep(appVisible, f == null ? null : f.kind, f != null && f.page != null && f.page.modal(),
                    backs, returnChecks);
        }
        returnChecks++;
        switch (step) {
            case BACK:
                backs++;
                AdbLog.i(TAG, "回镜投：没回来，在设置里按返回（第 " + backs + " 次）");
                s.back();
                main.postDelayed(returnCheck, 600);
                return;
            case WAIT:
                main.postDelayed(returnCheck, TICK_MS);
                return;
            case DONE:
                AdbLog.i(TAG, "回镜投：回来了" + (backs > 0 ? "（按了 " + backs + " 次返回）" : ""));
                break;
            case GIVE_UP:
            default:
                AdbLog.i(TAG, "回镜投：没回来，不再按（按过 " + backs + " 次返回）");
                break;
        }
        returning = false;
        if (removeAfterReturn) {
            removeAfterReturn = false;
            scheduleRemove(500);
        }
    }

    private boolean open(Intent[] chain) {
        MirrorA11yService svc = service();
        Context c = svc != null ? svc : app;
        for (Intent i : chain) {
            try {
                c.startActivity(new Intent(i).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
                return true;
            } catch (ActivityNotFoundException | SecurityException e) {
                // 试下一个
            }
        }
        return false;
    }

    static Intent[] aboutIntents() {
        return new Intent[]{new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS), new Intent(Settings.ACTION_SETTINGS)};
    }

    /** 同 VdPages.wirelessDebuggingIntents：无线调试页，不行退到开发者选项（高亮无线调试那一行）。 */
    static Intent[] wirelessIntents() {
        return new Intent[]{
                new Intent().setClassName("com.android.settings", "com.android.settings.Settings$WirelessDebuggingActivity"),
                new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                        .putExtra(":settings:fragment_args_key", "toggle_adb_wireless"),
                new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        };
    }

    private boolean devOn() {
        return Settings.Global.getInt(app.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1;
    }

    private boolean portFound() {
        return AdbPairingCoordinator.get(app).state() == AdbPairingSession.Phase.FOUND;
    }

    private boolean pairedNow() {
        return goal == SettingsNav.Goal.PAIR && AdbPairingCoordinator.get(app).state().paired()
                && !tried.isEmpty();
    }

    private void schedule(long ms) {
        main.removeCallbacks(tick);
        main.postDelayed(tick, look.schedule(SystemClock.elapsedRealtime(), ms));
    }

    private Toast toast(int res) {
        try {
            Toast t = Toast.makeText(app, res, Toast.LENGTH_LONG);
            t.show();
            return t;
        } catch (RuntimeException ignored) {
            return null; // 轻提示出不来不影响
        }
    }

    private void set(Phase p) {
        if (phase == p) return;
        phase = p;
        // 离开「请用户打开」的路都经过这里：重开设置页、系统的框、结束、交回手动、服务断开
        if (p != Phase.USER_SWITCH) {
            hint.hide();
            if (switchToast != null) switchToast.cancel();
            switchToast = null;
        }
        notifyListeners();
    }

    private void notifyListeners() {
        for (Listener l : listeners) l.onAssistChanged();
    }

    /** 只有镜投在原本关闭时发起的那次打开才拥有后续清理权。 */
    static boolean ownsTemporaryEnable(boolean listedBeforeAttempt) {
        return !listedBeforeAttempt;
    }

    /** arm 前没开、attach 时已开，说明这次服务是用户按镜投引导打开的。 */
    static boolean ownsArmedEnable(boolean listedBeforeArm, boolean listedOnAttach) {
        return !listedBeforeArm && listedOnAttach;
    }

    /** 待办、仍在列表中且此刻有写权限时才尝试关闭，权限掉线时待办继续保留。 */
    static boolean shouldAttemptCleanup(boolean pending, boolean listed, boolean canWrite) {
        return pending && listed && canWrite;
    }

    /** 打开写入晚到时，只有流程已离开 ENABLING 才直接转入清理，避免丢掉停止竞态。 */
    static boolean shouldCleanupAfterEnable(boolean stillEnabling, boolean pending, boolean setSucceeded) {
        return setSucceeded && pending && !stillEnabling;
    }

    static boolean shouldMigrateLegacyOpen(boolean upgraded, boolean listed, boolean pending) {
        return upgraded && listed && !pending;
    }

    private boolean isCleanupPending() {
        return app.getSharedPreferences(CLEANUP_PREFS, Context.MODE_PRIVATE)
                .getBoolean(PENDING_CLEANUP, false);
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    private void markCleanupPending() {
        app.getSharedPreferences(CLEANUP_PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(PENDING_CLEANUP, true).commit();
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    private void clearCleanupPending() {
        app.getSharedPreferences(CLEANUP_PREFS, Context.MODE_PRIVATE)
                .edit().remove(PENDING_CLEANUP).commit();
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    private void migrateLegacyOpen() {
        android.content.SharedPreferences p = app.getSharedPreferences(CLEANUP_PREFS, Context.MODE_PRIVATE);
        if (p.getBoolean(LEGACY_MIGRATION_DONE, false)) return;
        if (shouldMigrateLegacyOpen(isUpgradeInstall(), A11ySwitch.listed(app),
                p.getBoolean(PENDING_CLEANUP, false))) {
            p.edit().putBoolean(PENDING_CLEANUP, true).commit();
        }
        p.edit().putBoolean(LEGACY_MIGRATION_DONE, true).commit();
    }

    private boolean isUpgradeInstall() {
        try {
            android.content.pm.PackageInfo info = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            return info.firstInstallTime > 0 && info.lastUpdateTime > info.firstInstallTime;
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
            return false;
        }
    }
}
