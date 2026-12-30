package com.jinyule.mirror.sender.vd.builtin;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;

import com.jinyule.mirror.sender.VdBuiltinBridge;
import com.jinyule.mirror.sender.adb.AdbKeyStore.ClearResult;
import com.jinyule.mirror.sender.adb.AdbLog;
import com.jinyule.mirror.sender.adb.AdbPairingCleanup;
import com.jinyule.mirror.sender.adb.AdbPairingCoordinator;
import com.jinyule.mirror.sender.adb.AndroidAdb;
import com.jinyule.mirror.sender.vd.IVdService;
import com.jinyule.mirror.sender.vd.ShellOps;
import com.jinyule.mirror.sender.vd.TimeoutReadback;
import com.jinyule.mirror.sender.vd.VdHelperConnector;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.BootOutcome;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.BootTrigger;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Grant;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Helper;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.NoExpiry;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Pairing;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.RenewOutcome;

import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 内置配对 + 镜投助手的引擎（IMPL-SPEC §12.10.13 #23、#25、#28、#29）：{@link VdBuiltinActions} 的正式实现。
 * 启动 / 确认 / 看门狗的 I/O 在 {@link VdHelperConnector}，状态机在 {@link HelperRound}，判定在 {@link RecoveryPolicy}；
 * 这里把它们和持久化的开关、外部回报拼成 {@link VdBuiltinSnapshot}，并把要等助手的动作排在自己的线程上。
 */
public final class VdBuiltinEngine implements VdBuiltinActions, VdBuiltin.Reports, VdBuiltin.WindowedStart,
        VdHelperConnector.Events {
    private static final String TAG = "镜投.引擎";
    /** 动作要等助手时最多等多久（一轮：5 次 × 约 5 秒 + 退避 30 秒，留余量）。 */
    static final long PREPARE_WAIT_MS = 90_000;
    /** 解除配对时准备助手的上限（§12.10.9 第 2 步）。 */
    static final long UNPAIR_PREPARE_MS = 15_000;
    /** 自动打开无线调试：写完看多久（§12.10.2 notAllowed：3 秒内被拨回）。 */
    static final long AUTO_ON_WATCH_MS = 3_000;
    static final int UNPAIR_CONFIRM_ATTEMPTS = 5;
    static final long UNPAIR_CONFIRM_INTERVAL_MS = 200;
    private static final String WIRELESS_KEY = "adb_wifi_enabled";

    @SuppressLint("StaticFieldLeak") // 只存 Application Context
    private static VdBuiltinEngine instance;

    static synchronized VdBuiltinEngine get(Context context) {
        if (instance == null) instance = new VdBuiltinEngine(context);
        return instance;
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Handler work;
    /** 复检 F9：停止 / 解除配对的代次边界。 */
    private final PrepareGate prepGate = new PrepareGate();
    /** 配对侧那一次成功的凭据（夜间复检 Major 3）。 */
    private final PairedTokens tokens;
    /** 当前 work 任务绑定的那一次配对成功（0 = 没绑定；只在 work 线程读写）。 */
    private long taskPairedToken;
    /** 当前 work 任务排队时领的代次（只在 work 线程读写）。 */
    private long taskTicket;
    /** 当前 work 任务就是解除配对本身（只在 work 线程读写）。 */
    private boolean taskForUnpair;
    /** 不能排队等 work 的动作（停止）。 */
    private final Handler control;
    private final VdHelperConnector connector;
    private final Prefs prefs;
    /** 集成检视 A9：授权和授权超时的待办，跨失败、重启补做。 */
    private final VdCompensation comp;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    // 外部回报（ENG-B）和引擎自己的临时状态，由 this 的锁保护
    private VdBuiltinSnapshot.Builder reported = new VdBuiltinSnapshot.Builder();
    /** prepare 的预检拦下来的原因（无线调试关着、不在 Wi‑Fi）；下次 prepare 清掉。 */
    private FailCause envCause = FailCause.NONE;
    /** {@link #envCause} 那次预检失败的 elapsedRealtime（预检就失败也算新开的一轮，今晚复检 M7）。 */
    private long envCauseAt;
    /** 集成检视 A7：快照在「镜投-引擎快照」线程上拼（读系统设置、权限、电池优化），主线程只拿已发布的。 */
    private final SnapshotPublisher<VdBuiltinSnapshot> publisher;
    /** 配对会话的调用（ENG-B 那边会落盘、发通知）排在单独一条线程上，不占主线程也不排在 work 后面。 */
    private final Handler pairingCalls;
    private int castLeases;
    private boolean postReadyDone;

    private VdBuiltinEngine(Context context) {
        app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        prefs = new Prefs(app);
        tokens = EngBHooks.pairedTokens(app);
        comp = new VdCompensation(prefs);
        HandlerThread t = new HandlerThread("镜投-引擎");
        t.start();
        work = new Handler(t.getLooper());
        HandlerThread c = new HandlerThread("镜投-引擎控制");
        c.start();
        control = new Handler(c.getLooper());
        HandlerThread sn = new HandlerThread("镜投-引擎快照");
        sn.start();
        Handler snap = new Handler(sn.getLooper());
        HandlerThread pc = new HandlerThread("镜投-配对会话");
        pc.start();
        pairingCalls = new Handler(pc.getLooper());
        publisher = new SnapshotPublisher<>(VdBuiltinSnapshot.initial(), snap::post, main::post, this::build, now -> {
            for (Listener l : listeners) l.onSnapshot(now);
        });
        connector = VdHelperConnector.get(app);
        connector.setEvents(this);
        // 集成检视 A7：读开关（可能等磁盘）和查排程（跨进程）不在构造它的主线程上做；排在 work 最前面，
        // 之后的 prepare 都在它后面，「用户停了」先恢复再谈启动
        postWork(() -> {
            if (prefs.userStopped()) connector.restoreUserStopped();
            VdRenewJob.schedule(app);
            publish();
        });
        publish();
    }

    // ---- 快照 ----

    @Override
    public VdBuiltinSnapshot snapshot() {
        return publisher.latest();
    }

    /** 冷启动时第一次快照还没拼好就最多等 ms（选路要用真实值）。 */
    VdBuiltinSnapshot snapshotAwaitingFirst(long ms) {
        return publisher.built() ? publisher.latest() : publisher.awaitFirst(ms);
    }

    @Override
    public void addListener(Listener l) {
        listeners.add(l);
        VdBuiltinSnapshot s = publisher.latest();
        main.post(() -> l.onSnapshot(s));
    }

    @Override
    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    /** 重新拼快照并（合并后）通知。任何线程；拼装在快照线程上（集成检视 A7）。 */
    private void publish() {
        publisher.publish();
    }

    private VdBuiltinSnapshot build() {
        VdBuiltinSnapshot.Builder b;
        FailCause env;
        long envAt;
        boolean inCast;
        synchronized (this) {
            b = reported.build().toBuilder();
            env = envCause;
            envAt = envCauseAt;
            inCast = castLeases > 0;
        }
        // 夜间复检 Major 6：阶段、开始时刻、原因在同一次加锁里读，不会拼出两轮的数据（A 的 FAILED 带 B 的时刻）
        VdHelperConnector.Status status = connector.status();
        HelperRound.View v = status.round();
        VdHelperConnector.StopResult stop = status.manualStop();
        if (stop != null) {
            Result result = stop.verifying() ? null : stop.confirmed() ? Result.OK : Result.PARTIAL;
            b.manualStop(new VdBuiltinSnapshot.ManualStop(v.generation, result));
        }
        Pairing pairing = pairing();
        helperFields(b, v, env, envAt, VdBuiltinEngine::wallOf);
        prefs.expirySnapshot(b);
        return b.pairing(pairing)
                .maxAttempts(HelperRound.MAX_ATTEMPTS)
                .noWd(noWirelessDebugging())
                .romBlocked(romBlocked())
                .stoppedByUser(status.userStopped())
                .inCast(inCast)
                .castViaHelper(prefs.castViaHelper())
                .autoPrepare(prefs.autoPrepare())
                .secureSettings(grant())
                .idleWhitelisted(idleWhitelisted())
                .silentRenew(prefs.silentRenew())
                .lastConnectAt(prefs.lastConnectAt())
                .lastRenew(prefs.lastRenew(), prefs.lastRenewAt())
                .boot(prefs.bootTrigger(), prefs.bootOutcome(), prefs.bootAt(), prefs.bootSkip())
                .deferrals(connector.deferCount())
                .detail(v.detail + (connector.deferred() ? " deferred" : ""))
                .build();
    }

    /**
     * 流程检视 M1：读 adb_wifi_enabled 抛异常记为「不知道」（不算没有）；能解析到无线调试设置页也算有。在快照线程。
     */
    private boolean noWirelessDebugging() {
        return noWirelessDebugging(AndroidAdb.supported(),
                () -> Settings.Global.getString(app.getContentResolver(), WIRELESS_KEY), this::canResolveWdPage);
    }

    /** 同上，读法可换（单测）：read 抛 RuntimeException 记为读取失败，交给 RecoveryPolicy 的三参数判定。 */
    static boolean noWirelessDebugging(boolean supported, java.util.function.Supplier<String> read,
            java.util.function.BooleanSupplier canResolveWdPage) {
        if (!supported) return false;
        String wd = null;
        boolean readFailed = false;
        try {
            wd = read.get();
        } catch (RuntimeException e) {
            readFailed = true;
            AdbLog.w(TAG, "读无线调试开关出错：" + e);
        }
        return RecoveryPolicy.noWirelessDebugging(wd, readFailed, canResolveWdPage.getAsBoolean());
    }

    private volatile Boolean canResolveWdPage;

    /** PackageManager 能不能解析到无线调试设置页（或开发者选项）。系统设置不会变，算一次就缓存。 */
    private boolean canResolveWdPage() {
        Boolean c = canResolveWdPage;
        if (c != null) return c;
        boolean r = resolvesWdPage(app.getPackageManager());
        canResolveWdPage = r;
        return r;
    }

    static boolean resolvesWdPage(PackageManager pm) {
        if (pm == null) return false;
        try {
            android.content.Intent page = new android.content.Intent().setClassName("com.android.settings",
                    "com.android.settings.Settings$WirelessDebuggingActivity");
            if (pm.resolveActivity(page, 0) != null) return true;
            android.content.Intent dev = new android.content.Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
            return pm.resolveActivity(dev, PackageManager.MATCH_DEFAULT_ONLY) != null;
        } catch (RuntimeException e) {
            // 解析不了按「能」算：宁可让用户去打开，也不把单独投整个置灰
            return true;
        }
    }

    private Pairing pairing() {
        return pairingOf(AndroidAdb.paired(app), prefs.keyBad(), prefs.revoked(), pairedClearing);
    }

    /**
     * clearing：刚收到配对成功、work 线程还没把「配对失效」「钥匙坏了」从磁盘清掉（ENG-B 建议，WP-P1-eng-b §12）：这段时间
     * 不再按旧记录显示，界面不会闪一下「配对失效」。
     */
    static Pairing pairingOf(boolean paired, boolean keyBad, boolean revoked, boolean clearing) {
        if (!paired) return Pairing.UNPAIRED;
        if (clearing) return Pairing.PAIRED;
        if (keyBad) return Pairing.KEY_BAD;
        if (revoked) return Pairing.REVOKED;
        return Pairing.PAIRED;
    }

    /** 收到配对成功、磁盘上的旧失败记录还没清完。 */
    private volatile boolean pairedClearing;

    /** 按同一份视图填助手几项和这一轮的开始时刻（纯函数，单测）。 */
    static void helperFields(VdBuiltinSnapshot.Builder b, HelperRound.View v, FailCause env, long envAt,
            java.util.function.LongUnaryOperator wallOf) {
        switch (v.phase) {
            case READY:
                b.helper(Helper.READY, 0, false, false, FailCause.NONE).readySince(wallOf.applyAsLong(v.readyAt));
                break;
            case FAILED:
                b.helper(Helper.FAILED, 0, false, false, v.cause);
                break;
            case IDLE:
                if (env != FailCause.NONE) b.helper(Helper.FAILED, 0, false, false, env);
                else b.helper(Helper.IDLE, 0, false, false, FailCause.NONE);
                break;
            default:
                b.helper(Helper.PREPARING, Math.max(1, v.attempt), v.confirming, v.phase == HelperRound.Phase.RETRY_WAIT,
                        v.cause);
                break;
        }
        b.roundStartedAt(roundStartedAt(v.phase, v.startedAt, env, envAt));
    }

    /**
     * 快照里 helper / failCause 说的那一轮的开始时刻（今晚复检 M7）：空闲且预检失败时是那次预检的时刻
     * （预检就失败也是新的一轮）；空闲没失败为 0；其余是 HelperRound 这一轮的开始时刻。每次都按当前状态现算，
     * 不沿用上一份快照里的值。
     */
    static long roundStartedAt(HelperRound.Phase ph, long roundStartedAt, FailCause env, long envAt) {
        if (ph == HelperRound.Phase.IDLE) return env != FailCause.NONE ? envAt : 0;
        return roundStartedAt;
    }

    private static long wallOf(long elapsed) {
        if (elapsed < 0) return 0;
        return System.currentTimeMillis() - (SystemClock.elapsedRealtime() - elapsed);
    }

    private Grant grant() {
        if (app.checkSelfPermission(ShellOps.PERMISSION) == PackageManager.PERMISSION_GRANTED) return Grant.GRANTED;
        return prefs.grantRefused() ? Grant.REFUSED : Grant.NOT_GRANTED;
    }

    private boolean idleWhitelisted() {
        PowerManager pm = app.getSystemService(PowerManager.class);
        return pm != null && pm.isIgnoringBatteryOptimizations(app.getPackageName());
    }

    // ---- 外部回报 ----

    public void update(Consumer<VdBuiltinSnapshot.Builder> change) {
        update(change, false);
    }

    @Override
    public void update(Consumer<VdBuiltinSnapshot.Builder> change, boolean qrPaired) {
        boolean paired;
        synchronized (this) {
            VdBuiltinSnapshot before = reported.build();
            VdBuiltinSnapshot.Builder b = before.toBuilder();
            change.accept(b);
            reported = b;
            VdBuiltinSnapshot after = b.build();
            paired = after.pairSession == VdBuiltinSnapshot.PairSession.PAIRED
                    && before.pairSession != VdBuiltinSnapshot.PairSession.PAIRED;
        }
        if (paired || qrPaired) {
            // ENG-B 建议：内存里的旧失败先同步清掉再发布快照（界面不闪「配对失效」）；写盘仍在 work 线程（集成检视 A7）
            pairedClearing = true;
            connector.round().clearFailed();
            synchronized (this) {
                envCause = FailCause.NONE;
            }
            // 夜间复检 Major 3：本方法由配对侧线程同步调——当场取那次成功的凭据和 PrepareGate 的票，一起交给 work 线程
            long token = pairedTokenForReport(tokens, qrPaired);
            postWork(prepGate.ticket(), token, () -> onPaired(qrPaired));
        }
        publish();
    }

    /**
     * 配对成功：清掉旧失败。刚完成扫码或镜投在前台时直接准备；后台填码由 ENG-B 的 prepareWithin 处理。
     * 在 work 线程。
     */
    private void onPaired(boolean qrPaired) {
        prefs.clearPairingProblems();
        pairedClearing = false;
        connector.round().clearFailed();
        synchronized (this) {
            envCause = FailCause.NONE;
        }
        AdbLog.i(TAG, "配对成功");
        if (qrPaired || foreground()) prepareNow(Trigger.SETUP, false, qrPaired);
        publish();
    }

    // ---- 连接器事件 ----

    @Override
    public void onChanged() {
        HelperRound r = connector.round();
        HelperRound.Phase ph = r.phase();
        // 复检 F12：和 maybeRenew 用同一个原子标志认领，结算落在两步之间也不漏
        // changed 可能仍持有连接器锁。以下任务都不会起助手，直接入队，绝不能反向拿 PrepareGate 的票。
        if (renewWait.settled(r.preparing())) work.post(this::maybeRenew);
        if (ph == HelperRound.Phase.FAILED) {
            FailCause c = r.cause();
            if (c == FailCause.REVOKED) prefs.setRevoked();
            if (c == FailCause.KEY_BAD) prefs.setKeyBad();
        }
        if (ph == HelperRound.Phase.READY) {
            boolean first;
            synchronized (this) {
                first = !postReadyDone;
                postReadyDone = true;
            }
            if (first) {
                EngBHooks.setHelperWriter(connector::service, true);
                work.post(this::afterReady);
                work.post(() -> EngBHooks.afterReadyA11y(app));
            }
        } else {
            boolean was;
            synchronized (this) {
                was = postReadyDone;
                postReadyDone = false;
            }
            if (was) EngBHooks.setHelperWriter(null, false);
        }
        publish();
    }

    @Override
    public void onAdbdConnected(long wallNow) {
        prefs.setLastConnectAt(wallNow);
        // 连上了就说明钥匙还被认：粘住的「配对失效」只有重新配对才清，这里不动
    }

    @Override
    public HelperRound.AfterLost onLost(long upMs, int shortLives) {
        boolean inCast;
        synchronized (this) {
            inCast = castLeases > 0;
        }
        return HelperRound.afterLost(inCast, foreground(), shortLives);
    }

    /** 就绪后：补做「重启后自动准备」的两项授权（Q1 默认开）、读一次授权超时实际值。在 work 线程。 */
    private void afterReady() {
        IVdService s = connector.service();
        if (s == null) return;
        // 集成检视 A9：先按实际状态补做上次没做完的（拨关没撤完、写 0 / 恢复原值中途失败或被杀）
        // 复检 M4：补做的是「撤销」（拨关没撤完，或解除配对时没收回）时，之后仍按当前开关决定要不要授予
        // 复检 M4（夜间）：撤销补做后仍没撤完（比如权限撤了、白名单没移掉）就不授予，免得覆盖还没做完的撤销待办
        comp.afterReady(helper(s), () -> prefs.autoPrepare() && !prefs.grantRefused() && grant() != Grant.GRANTED);
        readNoExpiry(s);
        cleanupOldPairingRecords(s);
        publish();
    }

    /** 助手就绪后只移除镜投历史里、且系统列表中名称一致的旧记录，失败静默放过。 */
    private void cleanupOldPairingRecords(IVdService s) {
        try {
            String current = AndroidAdb.currentFingerprint(app);
            unpairOwned(s, current, false);
        } catch (Exception ignored) {
            // 没有钥匙或系统接口不可用时安静跳过。
        }
    }

    /**
     * 删除前后都经系统 getPairedDevices 核对。读不到列表（接口不可用）就一条也不删。
     * onlyCurrent=true 时只删 key 这一条，否则删历史里除 key 之外的条目。
     */
    private void unpairOwned(IVdService s, String key, boolean onlyCurrent) throws android.os.RemoteException {
        java.util.Map<String, String> before = AdbPairingCleanup.pairedDevices(s.getAdbPairedDevices());
        if (before == null) return;
        java.util.Set<String> history = AndroidAdb.pairingFingerprints(app);
        String name = AndroidAdb.pairingNameForCleanup();
        java.util.List<String> targets;
        if (onlyCurrent) {
            targets = new java.util.ArrayList<>();
            if (AdbPairingCleanup.removable(before, history, key, name)) targets.add(key);
        } else {
            targets = AdbPairingCleanup.toRemove(before, history, key, name);
        }
        for (String fp : targets) {
            try {
                boolean ok = s.unpairAdbDevice(fp);
                if (ok) {
                    boolean gone = false;
                    for (int attempt = 0; attempt < UNPAIR_CONFIRM_ATTEMPTS; attempt++) {
                        java.util.Map<String, String> after = AdbPairingCleanup.pairedDevices(s.getAdbPairedDevices());
                        gone = AdbPairingCleanup.confirmedGone(after, fp);
                        if (gone || attempt == UNPAIR_CONFIRM_ATTEMPTS - 1) break;
                        android.os.SystemClock.sleep(UNPAIR_CONFIRM_INTERVAL_MS);
                    }
                    if (!gone) {
                        AdbLog.d(TAG, "系统接口已返回成功，短时间内仍未读到记录移除确认");
                    }
                }
            } catch (RuntimeException | android.os.RemoteException ignored) {
                // 清理失败不能影响助手就绪、解除配对和投屏流程。
            }
        }
    }

    /** 经助手做补偿里的几件事。 */
    private static VdCompensation.Helper helper(IVdService s) {
        if (s == null) return null;
        return new VdCompensation.Helper() {
            @Override public int grantSecureSettings(boolean grant) throws Exception { return s.grantSecureSettings(grant); }
            @Override public boolean setIdleWhitelist(boolean add) throws Exception { return s.setIdleWhitelist(add); }
            @Override public String getConnectionTimeout() throws Exception { return s.getConnectionTimeout(); }
            @Override public String putConnectionTimeoutReadback(String v) throws Exception { return TimeoutReadback.put(s, v); }
        };
    }

    // ---- 准备 ----

    private static boolean romBlocked() {
        return RecoveryPolicy.romBlocked(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT);
    }

    /**
     * 能不能起助手：不能时返回原因（日志用），能返回 null。流程检视 m7：ROM 名单里的机型不光选路时不用，引擎自己的
     * 启动路径（回前台、开机恢复、填码广播、改设置时要助手）也不起。
     */
    static String startBlocked(boolean supported, Pairing pairing, boolean romBlocked) {
        if (!supported) return "系统不支持";
        if (romBlocked) return "这台机型在不可用名单里";
        if (pairing != Pairing.PAIRED) return pairing.toString();
        return null;
    }

    @Override
    public void prepare(Trigger why) {
        postWork(() -> prepareNow(why, false));
    }

    /** 在 work 线程。返回是否真的开始了（或已在准备 / 已就绪）。 */
    private boolean prepareNow(Trigger why, boolean forBoot) {
        return prepareNow(why, forBoot, false);
    }

    private boolean prepareNow(Trigger why, boolean forBoot, boolean qrPaired) {
        Pairing p = pairing();
        String no = startBlocked(AndroidAdb.supported(), p, romBlocked());
        if (no != null) {
            AdbLog.i(TAG, "prepare(" + why + ")：" + no + "，不启动");
            publish();
            return false;
        }
        java.util.function.BooleanSupplier origin = taskOrigin();
        String early = prepGate.stale(taskTicket, taskForUnpair, origin);
        if (early != null) {
            AdbLog.i(TAG, "prepare(" + why + ")：" + early + "，不启动");
            publish();
            return false;
        }
        boolean clearFailed = why == Trigger.USER_RETRY || why == Trigger.ENVIRONMENT_CHANGED || why == Trigger.SETUP
                || why == Trigger.START_CAST || forBoot;
        boolean user = why == Trigger.USER_RETRY || why == Trigger.SETUP || why == Trigger.START_CAST
                || why == Trigger.PICK_APP || forBoot;
        synchronized (this) {
            envCause = FailCause.NONE;
        }
        HelperRound.Phase ph = connector.round().phase();
        if (ph != HelperRound.Phase.READY && !connector.round().preparing()) {
            FailCause pre = preflight();
            if (pre != FailCause.NONE) {
                synchronized (this) {
                    envCause = pre;
                    envCauseAt = SystemClock.elapsedRealtime();
                }
                AdbLog.i(TAG, "prepare(" + why + ")：预检不过 " + pre);
                publish();
                return false;
            }
        }
        if (why == Trigger.FOREGROUND) noteAppOpened();
        // 复检 F9：排队之后停过助手或开始解除配对就作废；复核和 request 在同一把锁里，和停止互斥
        // 夜间复检 Major 3：绑定了配对成功的准备（onPaired、填码广播）还要那次成功仍算数；不算数就不起、不清「用户停了」
        String stale = prepGate.startIfCurrent(taskTicket, taskForUnpair, origin, () -> {
            if (qrPaired) connector.requestAfterQrPairing();
            else connector.request(clearFailed, user);
            if (user) prefs.setUserStopped(false);
        });
        if (stale != null) {
            AdbLog.i(TAG, "prepare(" + why + ")：" + stale + "，不启动");
            publish();
            return false;
        }
        // 集成检视 a2：正在起助手时那次连接就算续期，等这一轮有结论再判断（onChanged 里补做）
        if (why == Trigger.FOREGROUND) maybeRenew();
        return true;
    }

    /**
     * 连 adbd 之前的预检（省得白握手，R1b）：不在 Wi‑Fi → NO_WIFI；无线调试读到关着 → 能自动打开就打开（ENG-B #24），
     * 打不开 → WIRELESS_OFF。读不到无线调试状态时按开着处理（§12.10.2）。
     */
    private FailCause preflight() {
        if (!onWifi()) return FailCause.NO_WIFI;
        Boolean wd = wireless();
        if (!Boolean.FALSE.equals(wd)) return FailCause.NONE;
        if (!prefs.autoPrepare() || grant() != Grant.GRANTED) return FailCause.WIRELESS_OFF;
        VdBuiltin.WirelessAutoOn auto = VdBuiltin.wirelessAutoOn();
        try {
            VdBuiltin.WirelessAutoOn.Outcome o = auto != null ? auto.enable(AUTO_ON_WATCH_MS) : defaultAutoOn();
            AdbLog.i(TAG, "自动打开无线调试：" + o);
            return o == VdBuiltin.WirelessAutoOn.Outcome.ON ? FailCause.NONE : FailCause.WIRELESS_OFF;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return FailCause.WIRELESS_OFF;
        }
    }

    /** ENG-B 没注册 #24 时的最简实现：有授权就写 1，看 3 秒有没有被拨回（不记 BSSID、不限频）。 */
    private VdBuiltin.WirelessAutoOn.Outcome defaultAutoOn() throws InterruptedException {
        try {
            Settings.Global.putInt(app.getContentResolver(), WIRELESS_KEY, 1);
        } catch (SecurityException e) {
            return VdBuiltin.WirelessAutoOn.Outcome.SKIPPED;
        }
        long end = SystemClock.elapsedRealtime() + AUTO_ON_WATCH_MS;
        while (SystemClock.elapsedRealtime() < end) {
            Thread.sleep(250);
            if (Boolean.FALSE.equals(wireless())) return VdBuiltin.WirelessAutoOn.Outcome.NOT_ALLOWED;
        }
        return Boolean.TRUE.equals(wireless()) ? VdBuiltin.WirelessAutoOn.Outcome.ON
                : VdBuiltin.WirelessAutoOn.Outcome.NOT_ALLOWED;
    }

    /**
     * M7（协调者决定）：配对接收器里调；剩余时间不够时连接器会推迟到回到前台。集成检视 A3：这次唤醒单独一份凭据，
     * 绝对截止时间就是 until；排着的准备轮到时凭据已失效就不再开始。
     */
    @Override
    public VdBuiltin.Window prepareWithin(long untilElapsedRealtime, long pairedToken) {
        AdbdGate.Ticket t = connector.openWindow("填码广播", untilElapsedRealtime);
        postWork(prepGate.ticket(), pairedToken, () -> {
            if (!t.valid(SystemClock.elapsedRealtime()) && !foreground()) {
                AdbLog.i(TAG, "prepareWithin：轮到时窗口已过（" + t + "），等回到镜投");
                return;
            }
            prepareNow(Trigger.SETUP, false);
        });
        return () -> connector.closeWindow(t);
    }

    /** 等到就绪或这一轮有结论（失败、推迟、停止）。在 work 线程。 */
    private IVdService awaitReady(long timeoutMs) {
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < end) {
            IVdService s = connector.service();
            if (s != null) return s;
            HelperRound r = connector.round();
            if (!r.preparing()) return null;
            SystemClock.sleep(200);
        }
        return connector.service();
    }

    /** 拿一个可用的助手：没在运行就按 USER 触发准备一轮，等结果。在 work 线程。 */
    private IVdService ensureHelper(long timeoutMs) {
        IVdService s = connector.service();
        if (s != null) return s;
        if (!prepareNow(Trigger.USER_RETRY, false)) return null;
        return awaitReady(timeoutMs);
    }

    /**
     * 停止不排在 work 线程后面（集成检视 A10）：work 上可能正等着一次经助手的调用或一轮准备，停止要立刻生效。
     * 连接器的 stop 线程安全；正在等就绪的 awaitReady 看到这一轮停了就返回。
     */
    @Override
    public void stopHelper(Done done) {
        control.post(() -> {
            // 复检 F9：代次加一，排着的准备轮到时作废；和准备的「复核 → request」互斥
            VdHelperConnector.StopResult[] stop = new VdHelperConnector.StopResult[1];
            prepGate.stop(() -> {
                prefs.setUserStopped(true);
                stop[0] = connector.stopAsync();
            });
            publish();
            boolean confirmed = stop[0].awaitConfirmed();
            publish();
            // 超时后仍可能收到明确的退出证据。只刷新当前代的快照，不重复回调。
            if (!confirmed) stop[0].refreshAfterTimeout(this::publish);
            reply(done, confirmed ? Result.OK : Result.PARTIAL);
        });
    }

    // ---- #25：自动恢复的两项授权 ----

    @Override
    public void setAutoPrepare(boolean on, Done done) {
        postWork(() -> {
            // 复检 F11：开关的目标值和待办一次落盘，在取助手之前；助手不在或只做成一部分时留着，下次就绪补做
            if (!comp.beginAuto(on)) {
                // 复检 M4：目标和待办没落盘就不动系统
                AdbLog.w(TAG, "重启后自动准备 → " + (on ? "开" : "关") + "：记录没写进去，不动系统");
                publish();
                reply(done, Result.FAILED);
                return;
            }
            IVdService s = ensureHelper(PREPARE_WAIT_MS);
            // 被系统拒绝时，拒绝、关开关和清待办已在补偿里一次落盘（复检 M4）
            Result r = comp.setAuto(helper(s), on);
            AdbLog.i(TAG, "重启后自动准备 → " + (on ? "开" : "关") + "：" + r);
            publish();
            reply(done, r);
        });
    }

    // ---- #25：不让配对过期 ----

    @Override
    public void setNoExpiry(boolean on, Done done) {
        postWork(() -> {
            IVdService s = ensureHelper(PREPARE_WAIT_MS);
            if (s == null) {
                publish();
                reply(done, Result.NOT_READY);
                return;
            }
            Result r = changeExpiry(prefs, comp, helper(s), on);
            publish();
            reply(done, r);
        });
    }

    /** 回调不能从异步发布的快照猜结果，按同一 work 任务内的写入、保存和刷新结果报告。 */
    static Result changeExpiry(Prefs prefs, VdCompensation comp, VdCompensation.Helper h, boolean on) {
        String original = prefs.noExpiryOriginal();
        Result r;
        try {
            r = on ? comp.noExpiryOn(h) : comp.noExpiryOff(h);
        } catch (Exception e) {
            AdbLog.w(TAG, "经助手改授权超时失败", e);
            r = Result.UNVERIFIED;
        }
        return refreshExpiry(prefs, comp, h, r, on, original);
    }

    @Override
    public void refreshNoExpiry() {
        postWork(() -> {
            IVdService s = connector.service();
            if (s != null) readNoExpiry(s);
            publish();
        });
    }

    private void readNoExpiry(IVdService s) {
        refreshExpiry(prefs, comp, helper(s));
    }

    static Result refreshExpiry(Prefs prefs, VdCompensation comp, VdCompensation.Helper h) {
        return refreshExpiry(prefs, comp, h, null, false, null);
    }

    private static Result refreshExpiry(Prefs prefs, VdCompensation comp, VdCompensation.Helper h, Result write,
            boolean on, String original) {
        String actual;
        try {
            actual = h.getConnectionTimeout();
        } catch (Exception e) {
            prefs.markReadFailed();
            AdbLog.w(TAG, "经助手读授权超时失败", e);
            return write == Result.SAVE_FAILED ? write : Result.READ_FAILED;
        }
        Result read = observeExpiry(prefs, comp, actual);
        if (write == null || read != Result.OK) return read;
        if (write == Result.SAVE_FAILED) return write;
        if (RecoveryPolicy.isZero(actual) != on) return Result.FAILED;
        // 关着也可能是用户在写后又改成了另一个时长，不能报恢复原值或默认。
        if (write == Result.OK && !Objects.equals(on ? "0" : original, actual)) return Result.UNVERIFIED;
        if (write == Result.DEFAULTED && actual != null) return Result.UNVERIFIED;
        return write;
    }

    private static Result observeExpiry(Prefs prefs, VdCompensation comp, String actual) {
        try {
            prefs.setNoExpiry(comp.observedState(actual), System.currentTimeMillis());
            return Result.OK;
        } catch (IllegalStateException e) {
            // 此次读取有效，不能把持久化失败误报成读取失败。
            prefs.setNoExpiry(RecoveryPolicy.isZero(actual) ? NoExpiry.ON_UNVERIFIED : NoExpiry.OFF,
                    System.currentTimeMillis());
            AdbLog.w(TAG, "保存授权超时记录失败", e);
            return Result.SAVE_FAILED;
        }
    }

    /** 在 work 上读完立即处理，与助手读写、解除串行。直读 null 可能只是没权限。 */
    static boolean renewalExpiry(Prefs prefs, VdCompensation comp, String direct) {
        if (!RecoveryPolicy.validTimeout(direct)) return prefs.noExpiry().on();
        observeExpiry(prefs, comp, direct);
        return RecoveryPolicy.isZero(direct);
    }

    // ---- #29：静默续期 ----

    @Override
    public void setSilentRenew(boolean on) {
        prefs.setSilentRenew(on);
        publish();
    }

    /** 正在准备助手时被推迟的续期判断（集成检视 a2，复检 F12）。 */
    private final RenewWait renewWait = new RenewWait();

    /** 到点就连一下本机无线调试再断开（在 work 线程）。返回是否真的去连了。 */
    boolean maybeRenew() {
        if (renewWait.deferIfPreparing(() -> connector.round().preparing())) {
            // 这一轮的连接会刷新最近连接时间；等它结算了再看还要不要续
            AdbLog.i(TAG, "静默续期：正在准备助手，等这一轮结束再判断");
            return false;
        }
        String direct = readTimeoutDirect();
        boolean zero = renewalExpiry(prefs, comp, direct);
        if (RecoveryPolicy.validTimeout(direct)) publish();
        RecoveryPolicy.Renew d = RecoveryPolicy.renew(prefs.silentRenew(), pairing(), zero, wireless(),
                System.currentTimeMillis(), prefs.lastConnectAt(), prefs.lastRenewAt(),
                prefs.lastRenew() == RenewOutcome.FAILED);
        if (d != RecoveryPolicy.Renew.GO) {
            AdbLog.i(TAG, "静默续期：" + d);
            return false;
        }
        VdHelperConnector.Touch t;
        try {
            t = connector.touchAdbd();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        // 复检 F12 / m3：判断之后才开始了一轮准备（touchAdbd 因此没连）：登记等结算；那一轮已经结算了就马上重判
        if (t == VdHelperConnector.Touch.PREPARING) {
            if (renewWait.recheckAfterPreparingSkip(() -> connector.round().preparing())) {
                AdbLog.i(TAG, "静默续期：刚才那一轮准备已经结束，马上再判断一次");
                postWork(this::maybeRenew);
            } else {
                AdbLog.i(TAG, "静默续期：刚开始准备助手，等这一轮结束再判断");
            }
            return false;
        }
        if (t == VdHelperConnector.Touch.SKIPPED) {
            // 推迟（窗口不够、退避中）不是失败，不按失败节流 12 小时（集成检视 a2）
            prefs.setLastRenew(RenewOutcome.DEFERRED, System.currentTimeMillis());
            AdbLog.i(TAG, "静默续期：这次没去连（窗口不够或退避中），下次再看");
            publish();
            return false;
        }
        boolean ok = t == VdHelperConnector.Touch.CONNECTED;
        prefs.setLastRenew(ok ? RenewOutcome.OK : RenewOutcome.FAILED, System.currentTimeMillis());
        AdbLog.i(TAG, "静默续期：连了一次本机无线调试，" + (ok ? "成功" : "失败") + "（是否真能续期以 POC-5 为准）");
        publish();
        return true;
    }

    /** 定时任务开一份凭据（集成检视 A3：onStopJob 时撤销）。 */
    AdbdGate.Ticket openWindow(String who, long untilElapsed) {
        return connector.openWindow(who, untilElapsed);
    }

    void closeWindow(AdbdGate.Ticket t) {
        connector.closeWindow(t);
    }

    /** 定时任务里调（{@link VdRenewJob}）：凭据有效期内不会被冻（尽力）。阻塞，排队轮到时凭据已失效就不做。 */
    void renewWithin(AdbdGate.Ticket t) {
        runOnWork(() -> {
            if (!t.valid(SystemClock.elapsedRealtime())) {
                AdbLog.i(TAG, "静默续期：轮到时窗口已过（" + t + "），不做");
                return;
            }
            maybeRenew();
        }, t.left(SystemClock.elapsedRealtime()));
    }

    // ---- #28：开机 / 更新后恢复 ----

    /**
     * 广播里调，阻塞到 receivedAt + {@link RecoveryPolicy#BOOT_BUDGET_MS} 为止（不能在主线程）。集成检视 A3：50 秒从
     * 广播入口算起；这次唤醒单独一份凭据，结束时撤销；排队轮到时已经过期的工作直接退出。
     */
    void recoverAfterBoot(BootTrigger trigger, long receivedAt) {
        long start = SystemClock.elapsedRealtime();
        if (trigger == BootTrigger.BOOT && RecoveryPolicy.bootReplay(bootCount(), prefs.bootCountRecorded(), receivedAt)) {
            // 走查 #21（第 25 轮）：被强行停止后系统补发的开机广播。不当开机：不清「用户停了」、不起助手、不改开机记录
            AdbLog.i(TAG, "收到的开机广播是补发的（这次开机已记过，开机计数 " + bootCount() + "，开机 "
                    + receivedAt / 1000 + " 秒），不当开机处理");
            return;
        }
        long until = receivedAt + RecoveryPolicy.BOOT_BUDGET_MS;
        String skip = RecoveryPolicy.bootSkipReason(AndroidAdb.supported(), pairing(),
                VdBuiltinBridge.singleAppSelected(app), prefs.autoPrepare());
        if (skip != null) {
            prefs.setBoot(trigger, BootOutcome.SKIPPED, System.currentTimeMillis(), skip, bootCount());
            AdbLog.i(TAG, "开机 / 更新后恢复（" + trigger + "）：不做，" + skip);
            publish();
            return;
        }
        prefs.setUserStopped(false);
        AdbdGate.Ticket ticket = connector.openWindow("开机恢复", until);
        try {
            Boolean[] started = {false};
            runOnWork(() -> {
                if (!ticket.valid(SystemClock.elapsedRealtime())) {
                    AdbLog.i(TAG, "开机恢复：轮到时窗口已过，等打开镜投");
                    return;
                }
                started[0] = prepareNow(Trigger.USER_RETRY, true);
            }, Math.min(10_000, ticket.left(SystemClock.elapsedRealtime())));
            IVdService s = Boolean.TRUE.equals(started[0]) ? awaitReady(until - SystemClock.elapsedRealtime()) : null;
            BootOutcome o = s != null ? BootOutcome.READY : BootOutcome.FAILED;
            prefs.setBoot(trigger, o, System.currentTimeMillis(),
                    s != null ? "" : "没就绪：" + build().failCause + (connector.deferred() ? "（推迟到打开镜投）" : ""),
                    bootCount());
            AdbLog.i(TAG, "开机 / 更新后恢复（" + trigger + "）：" + o + "，用时 " + (SystemClock.elapsedRealtime() - start) + " ms");
            if (s != null && ticket.left(SystemClock.elapsedRealtime()) > AdbdGate.TOUCH_NEED_MS) {
                renewWithin(ticket);
            }
        } finally {
            connector.closeWindow(ticket);
            publish();
        }
    }

    /** 开机广播没送到、用户第一次打开镜投（§12.10.7）：记一笔 APP_OPENED，方便看 POC-4。 */
    private void noteAppOpened() {
        int boot = bootCount();
        if (boot < 0 || prefs.bootCountRecorded() == boot) return;
        prefs.setBoot(BootTrigger.APP_OPENED, BootOutcome.NONE, System.currentTimeMillis(), "开机广播没送到，打开镜投时准备",
                boot);
    }

    private int bootCount() {
        return Settings.Global.getInt(app.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
    }

    // ---- 解除配对 ----

    @Override
    public void unpair(Done done) {
        // 今晚复检 M3：配对侧的「解除中」从调用这一刻算起（work 忙时，排队的这段里也不开新的配对会话、不收填码）
        AdbPairingCoordinator.Unpairing u = EngBHooks.beginUnpairing(app);
        // 复检 F9：调用时就进入「解除中」并让代次加一：之前排着的、解除期间新来的准备都不起，直到解除做完
        long mine = prepGate.beginUnpair();
        work.post(() -> {
            taskTicket = mine;
            taskForUnpair = true;
            try {
                unpairNow(done, u);
            } finally {
                taskForUnpair = false;
                prepGate.endUnpair();
                // 正常在 unpairSteps 的 finally 里已经 close 过（清完引擎记录之后）；这里兜底，重复调只做一次
                u.close();
            }
        });
    }

    private void unpairNow(Done done, AdbPairingCoordinator.Unpairing u) {
        EnumSet<UnpairIssue> issues = comp.planUnpair();
        boolean partial = unpairSteps(realUnpairSteps(app, u, () -> {
            IVdService s = null;
            try {
                s = ensureHelper(UNPAIR_PREPARE_MS);
                if (s != null) {
                    removeCurrentPairingRecord(s);
                    comp.revokeForUnpair(helper(s), issues);
                }
            } finally {
                // 能独立读到已列出时，即使没拿到助手也要报告未处理，不改用其他写入路径。
                try {
                    if (com.jinyule.mirror.sender.a11y.A11ySwitch.listed(app)
                            && (s == null || s.setOwnAccessibility(false) != ShellOps.A11Y_OK)) {
                        issues.add(UnpairIssue.ACCESSIBILITY);
                    }
                } catch (Exception e) {
                    AdbLog.w(TAG, "解除配对：经助手收回无障碍失败", e);
                    issues.add(UnpairIssue.ACCESSIBILITY);
                }
            }
            return !issues.isEmpty();
        }, () -> {
            if (!connector.stopForUnpair().awaitConfirmed()) issues.add(UnpairIssue.STOP);
        }, () -> {
            try {
                if (!prefs.clearAfterUnpair(comp.noExpiryPending(), comp.autoPending())) issues.add(UnpairIssue.STORAGE);
            } catch (RuntimeException e) {
                issues.add(UnpairIssue.STORAGE);
            }
            connector.round().clearFailed();
            synchronized (VdBuiltinEngine.this) {
                envCause = FailCause.NONE;
            }
        }), issues);
        AdbLog.i(TAG, "解除配对：" + (issues.isEmpty() && !partial ? "全部收回" : "部分项目没收回"));
        publish();
        if (partial && issues.isEmpty()) reply(done, Result.PARTIAL);
        else if (done != null) main.post(() -> done.onUnpaired(issues));
    }

    /** 解除配对的几步（集成检视 A6：顺序是 先封住配对结果 → 经助手收回 → 停助手 → 清钥匙、标记和记录）。 */
    interface UnpairSteps {
        void seal();

        /** 结束 ENG-B 的「解除中」（seal 时拿到的句柄，最后在 finally 里放掉；ENG-B 在 forget 时也会自己结束）。 */
        default void release() {
        }

        /** 返回是否有没收回的项目。 */
        boolean revoke();

        void stop();

        ClearResult forget();

        /** 清记录失败单独报告，不能覆盖已经拿到的本机清除结果。 */
        default void clearRecords() {}
    }

    /**
     * 解除配对真正的几步（集成时接上）：封住 = ENG-B {@code AdbPairingCoordinator.onUnpaired}（同步：返回时会话已结束、
     * 配对代次已加一，在途结果作废）；清钥匙 = {@link AndroidAdb#forget}（钥匙、已配对标记和写它的会话号一起清），再清引擎
     * 自己的记录。收回、停助手由引擎给（单测换成假的，见 VdBuiltinUnpairSeamTest）。
     */
    static UnpairSteps realUnpairSteps(Context app, java.util.function.BooleanSupplier revoke, Runnable stop,
            Runnable clearRecords) {
        return realUnpairSteps(app, EngBHooks.beginUnpairing(app), revoke, stop, clearRecords);
    }

    /** hold：引擎 unpair 一开头拿到的「解除中」（今晚复检 M3）。 */
    static UnpairSteps realUnpairSteps(Context app, AdbPairingCoordinator.Unpairing hold,
            java.util.function.BooleanSupplier revoke, Runnable stop, Runnable clearRecords) {
        return new UnpairSteps() {
            @Override
            public void seal() {
                // ENG-B：同步封住配对会话和在途的配对结果（代次加一），之后晚到的成功结果不会把已配对标记写回来
                hold.seal();
            }

            @Override
            public void release() {
                // 清完引擎记录之后才结束「解除中」（今晚复检 M3：AndroidAdb.forget 不再结束它）
                hold.close();
            }

            @Override
            public boolean revoke() {
                return revoke.getAsBoolean();
            }

            @Override
            public void stop() {
                stop.run();
            }

            @Override
            public ClearResult forget() {
                return AndroidAdb.forget(app);
            }

            @Override
            public void clearRecords() {
                clearRecords.run();
            }
        };
    }

    private void removeCurrentPairingRecord(IVdService s) {
        if (s == null) return;
        try {
            AndroidAdb.rememberCurrentFingerprint(app);
            String fp = AndroidAdb.currentFingerprint(app);
            if (fp != null) unpairOwned(s, fp, true);
        } catch (Exception ignored) {
            // 记录删不掉时继续正常解除配对。
        }
    }

    /** 按 A6 的顺序做；返回是否有没收回的项目。 */
    static boolean unpairSteps(UnpairSteps s) {
        return unpairSteps(s, EnumSet.noneOf(UnpairIssue.class));
    }

    static boolean unpairSteps(UnpairSteps s, EnumSet<UnpairIssue> issues) {
        s.seal();
        try {
            boolean partial;
            try {
                partial = s.revoke();
            } catch (RuntimeException e) {
                partial = true;
            }
            try {
                s.stop();
            } catch (RuntimeException e) {
                issues.add(UnpairIssue.STOP);
            }
            ClearResult local;
            try {
                local = s.forget();
            } catch (RuntimeException e) {
                local = ClearResult.UNKNOWN;
            } finally {
                try {
                    s.clearRecords();
                } catch (RuntimeException e) {
                    issues.add(UnpairIssue.STORAGE);
                }
            }
            if (local == null || !local.complete()) {
                issues.add(local == ClearResult.FAILED ? UnpairIssue.LOCAL_FAILED : UnpairIssue.LOCAL_UNKNOWN);
            }
            return partial || !issues.isEmpty();
        } finally {
            // ENG-B 建议：显式结束「解除中」，stop / forget 抛出来也不会一直挂着
            s.release();
        }
    }

    // ---- 配对会话（ENG-B）----
    // 集成检视 A7：四个调用都排到「镜投-配对会话」线程，按调用顺序执行，调用方（界面）不等

    @Override
    public void beginPairing() {
        pairingCalls.post(() -> {
            VdBuiltin.PairingSessions s = VdBuiltin.pairingSessions();
            if (s != null) s.begin();
        });
    }

    @Override
    public void endPairing() {
        pairingCalls.post(() -> {
            VdBuiltin.PairingSessions s = VdBuiltin.pairingSessions();
            if (s != null) s.end();
        });
    }

    @Override
    public void submitPairingCode(String code, Integer port) {
        pairingCalls.post(() -> {
            VdBuiltin.PairingSessions s = VdBuiltin.pairingSessions();
            if (s != null) s.submit(code, port);
        });
    }

    @Override
    public void touchPairing() {
        pairingCalls.post(() -> {
            VdBuiltin.PairingSessions s = VdBuiltin.pairingSessions();
            if (s != null) s.touch();
        });
    }

    // ---- 二维码配对（DESIGN-qr-pairing §12.3 C2；接口提交里先空着，实现随 Q2 后续提交接上）----

    @Override
    public void beginQrPairing(QrTarget target) {
        if (target == null) return;
        // C2 语义：快照立即是 QR / TV_PENDING（V63），不等配对线程
        update(b -> b.pairMode(VdBuiltinSnapshot.PairMode.QR)
                .pairSession(VdBuiltinSnapshot.PairSession.TV_PENDING, VdBuiltinSnapshot.PairError.NONE)
                .qr(target.tvName, 0, 0, false, false, false));
        pairingCalls.post(() -> {
            VdBuiltin.PairingSessions s = VdBuiltin.pairingSessions();
            if (s != null) s.beginQr(target);
        });
    }

    @Override
    public void switchToCodePairing() {
        pairingCalls.post(() -> {
            VdBuiltin.PairingSessions s = VdBuiltin.pairingSessions();
            if (s != null) s.switchToCode();
        });
    }

    @Override
    public void kickQrPairing() {
        pairingCalls.post(() -> {
            VdBuiltin.PairingSessions s = VdBuiltin.pairingSessions();
            if (s != null) s.kickQr();
        });
    }

    @Override
    public void setQrPip(boolean inPip) {
        update(b -> b.qrPip(inPip));
        pairingCalls.post(() -> {
            VdBuiltin.PairingSessions s = VdBuiltin.pairingSessions();
            if (s != null) s.setQrPip(inPip);
        });
    }

    // ---- 投屏（VdHelperBinding 用）----

    /** 见 {@link VdBuiltin#castViaHelper()}。 */
    static volatile boolean lastCastViaHelper;

    /** 单独投会话开始用镜投助手。 */
    void acquireCast() {
        lastCastViaHelper = true;
        synchronized (this) {
            castLeases++;
        }
        connector.castLeaseAcquired();
        prefs.setCastViaHelper(true);
        publish();
    }

    void releaseCast() {
        // DAY2 检视 Major 2：先在连接器里撤租约、再减自己的。onLost 读到这里的计数还 > 0 时，连接器那边要么还没撤
        // （助手确实死在停止之前），要么已经撤了、看门狗在锁里复核时能看到，不会按投屏中开乐观的一轮
        connector.castLeaseReleased();
        synchronized (this) {
            castLeases = Math.max(0, castLeases - 1);
        }
        publish();
    }

    /** Shizuku 路径开始单独投：结束时用 V24，不用 V59。 */
    void castViaShizuku() {
        lastCastViaHelper = false;
        prefs.setCastViaHelper(false);
        publish();
    }

    VdHelperConnector connector() {
        return connector;
    }

    // ---- 环境 ----

    private boolean foreground() {
        android.app.ActivityManager.RunningAppProcessInfo info = new android.app.ActivityManager.RunningAppProcessInfo();
        android.app.ActivityManager.getMyMemoryState(info);
        return info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE;
    }

    /** 无线调试：TRUE 开、FALSE 关、null 读不到。 */
    private Boolean wireless() {
        String v = Settings.Global.getString(app.getContentResolver(), WIRELESS_KEY);
        if (v == null) return null;
        return v.trim().equals("1");
    }

    private String readTimeoutDirect() {
        try {
            return Settings.Global.getString(app.getContentResolver(), ShellOps.TIMEOUT_KEY);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private boolean onWifi() {
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm == null) return true;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return true;
        }
        return false;
    }

    private void reply(Done done, Result r) {
        if (done != null) main.post(() -> done.onDone(r));
    }

    /** 在 work 线程上跑并等它跑完（最多 timeoutMs）。调用方不能就在 work 线程上。 */
    /** 排进 work 线程，带上排队时的代次（复检 F9：执行时起助手之前按它复核）。 */
    private void postWork(Runnable r) {
        postWork(prepGate.ticket(), 0, r);
    }

    /** 同上，票和配对凭据由调用方当场取好（配对成功的回报，夜间复检 Major 3）。 */
    private void postWork(long ticket, long pairedToken, Runnable r) {
        work.post(() -> {
            taskTicket = ticket;
            taskForUnpair = false;
            taskPairedToken = pairedToken;
            r.run();
        });
    }

    /** 这个 work 任务绑定的那一次配对成功还算不算数（没绑定为 null，不核对）。在 PrepareGate 锁里调。 */
    private java.util.function.BooleanSupplier taskOrigin() {
        long t = taskPairedToken;
        return originOf(tokens, t);
    }

    /** 二维码配好的回报却已没有算数的成功（回报之前就停止、换会话了）：用这个凭据，核对时一定不算数。 */
    static final long STALE_TOKEN = -1;

    /**
     * 配对成功的回报里当场取的凭据（夜间复检 Major 3）。qrPaired 的回报按约定一定带着已设好的凭据；取到 0 说明那次成功在回报
     * 之前就不算数了（停止先于取票），给 {@link #STALE_TOKEN}，这次准备不起。
     */
    static long pairedTokenForReport(PairedTokens tokens, boolean qrPaired) {
        long token = tokens.pairedToken();
        return token == 0 && qrPaired ? STALE_TOKEN : token;
    }

    static java.util.function.BooleanSupplier originOf(PairedTokens tokens, long token) {
        return token == 0 ? null : () -> tokens.pairedStillCurrent(token);
    }

    private void runOnWork(Runnable r, long timeoutMs) {
        if (Looper.myLooper() == work.getLooper()) {
            r.run();
            return;
        }
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        postWork(() -> {
            try {
                r.run();
            } finally {
                done.countDown();
            }
        });
        try {
            done.await(Math.max(0, timeoutMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- 持久化 ----

    /** 引擎的开关和记录。重要的（用户停了、配对失效、授权超时原值）用 commit 同步写。 */
    static final class Prefs implements VdCompensation.Store {
        private static final String NAME = "vd_builtin";
        private static final String DEFAULT = "\u0000default";
        private final SharedPreferences p;

        Prefs(Context c) {
            this(c.getSharedPreferences(NAME, Context.MODE_PRIVATE));
        }

        /** 单测用：换上会写失败的 SharedPreferences。 */
        Prefs(SharedPreferences p) {
            this.p = p;
        }

        boolean autoPrepare() { return p.getBoolean("auto_prepare", true); }
        void setAutoPrepare(boolean v) { commit(p.edit().putBoolean("auto_prepare", v)); }
        boolean grantRefused() { return p.getBoolean("grant_refused", false); }
        void setGrantRefused(boolean v) { commit(p.edit().putBoolean("grant_refused", v)); }
        boolean silentRenew() { return p.getBoolean("silent_renew", true); }
        void setSilentRenew(boolean v) { p.edit().putBoolean("silent_renew", v).apply(); }
        boolean userStopped() { return p.getBoolean("user_stopped", false); }
        void setUserStopped(boolean v) { if (userStopped() != v) commit(p.edit().putBoolean("user_stopped", v)); }
        boolean revoked() { return p.getBoolean("revoked", false); }
        void setRevoked() { if (!revoked()) commit(p.edit().putBoolean("revoked", true)); }
        boolean keyBad() { return p.getBoolean("key_bad", false); }
        void setKeyBad() { if (!keyBad()) commit(p.edit().putBoolean("key_bad", true)); }
        void clearPairingProblems() { commit(p.edit().remove("revoked").remove("key_bad")); }
        boolean castViaHelper() { return p.getBoolean("cast_via_helper", false); }
        void setCastViaHelper(boolean v) { p.edit().putBoolean("cast_via_helper", v).apply(); }

        long lastConnectAt() { return p.getLong("last_connect_at", 0); }
        void setLastConnectAt(long v) { p.edit().putLong("last_connect_at", v).apply(); }
        RenewOutcome lastRenew() { return enumOf(RenewOutcome.class, p.getString("renew", null), RenewOutcome.NONE); }
        long lastRenewAt() { return p.getLong("renew_at", 0); }
        void setLastRenew(RenewOutcome o, long at) { p.edit().putString("renew", o.name()).putLong("renew_at", at).apply(); }

        /** 按同一份键快照解码。旧 by_us 在调用助手前就能为真，不能推断成功。 */
        private static final class ExpiryRecord {
            final String step;
            final boolean confirmed;
            final String original;

            ExpiryRecord(Map<String, ?> values) {
                Object source = values.get("no_expiry_confirmed");
                Object raw = values.get("no_expiry_original");
                Object pending = values.get("no_expiry_pending");
                boolean oldFlag = values.containsKey("no_expiry_by_us");
                boolean suspectCache = NoExpiry.ON_BY_MIRROR.name().equals(values.get("no_expiry"))
                        || NoExpiry.ON_UNVERIFIED.name().equals(values.get("no_expiry"));
                boolean valid = DEFAULT.equals(raw) || (raw instanceof String
                        && RecoveryPolicy.validTimeout((String) raw) && !RecoveryPolicy.isZero((String) raw));
                original = valid && !DEFAULT.equals(raw) ? (String) raw : null;
                confirmed = Boolean.TRUE.equals(source) && !oldFlag && valid
                        && (pending == null || VdCompensation.OFF.equals(pending));
                if (confirmed) {
                    step = (String) pending;
                } else if (!values.containsKey("no_expiry_confirmed") && !oldFlag
                        && !values.containsKey("no_expiry_original") && VdCompensation.OFF.equals(pending)) {
                    // 旧自动 OFF 一定先存过原值（缺键也存 DEFAULT）。仅此组合能证明是主动拨关。
                    step = VdCompensation.DEFAULT_OFF;
                } else if (Boolean.FALSE.equals(source) && !oldFlag && valid) {
                    // 上一版 confirmed=false 的 OFF 只来自手动操作。
                    if (VdCompensation.OFF.equals(pending) || VdCompensation.DEFAULT_OFF.equals(pending)) {
                        step = VdCompensation.DEFAULT_OFF;
                    } else if (VdCompensation.ON.equals(pending)) {
                        step = VdCompensation.ON;
                    } else {
                        step = pending == null && DEFAULT.equals(raw) && !suspectCache ? null : VdCompensation.VERIFY;
                    }
                } else if (oldFlag || source != null || raw != null || pending != null || suspectCache) {
                    // 旧 ON / 自动 OFF、混合或损坏的记录都只供核实。
                    step = VdCompensation.VERIFY;
                } else {
                    step = null;
                }
            }
        }

        NoExpiry noExpiry() { return cachedExpiry(p.getAll()); }

        private static NoExpiry cachedExpiry(Map<String, ?> values) {
            Object value = values.get("no_expiry");
            NoExpiry cached = value instanceof String ? enumOf(NoExpiry.class, (String) value, NoExpiry.UNKNOWN)
                    : NoExpiry.UNKNOWN;
            if (!cached.on()) return cached;
            ExpiryRecord record = new ExpiryRecord(values);
            if (record.confirmed) return NoExpiry.ON_BY_MIRROR;
            return record.step != null || cached != NoExpiry.ON_BY_SYSTEM
                    ? NoExpiry.ON_UNVERIFIED : NoExpiry.ON_BY_SYSTEM;
        }

        /** 快照线程只读一次，时间、来源和刷新结果不能分别来自不同轮次。 */
        void expirySnapshot(VdBuiltinSnapshot.Builder b) {
            Map<String, ?> values = p.getAll();
            Object at = values.get("no_expiry_at");
            b.noExpiry(cachedExpiry(values), at instanceof Long ? (Long) at : 0)
                    .noExpiryReadFailed(Boolean.TRUE.equals(values.get("no_expiry_read_failed")));
        }

        void markReadFailed() { p.edit().putBoolean("no_expiry_read_failed", true).apply(); }
        void setNoExpiry(NoExpiry v, long at) {
            p.edit().putString("no_expiry", v.name()).putLong("no_expiry_at", at)
                    .remove("no_expiry_read_failed").apply();
        }

        @Override public boolean noExpiryByUs() { return new ExpiryRecord(p.getAll()).confirmed; }
        @Override public String noExpiryOriginal() { return new ExpiryRecord(p.getAll()).original; }
        @Override public String noExpiryPending() { return new ExpiryRecord(p.getAll()).step; }

        BootTrigger bootTrigger() { return enumOf(BootTrigger.class, p.getString("boot_trigger", null), BootTrigger.NONE); }
        BootOutcome bootOutcome() { return enumOf(BootOutcome.class, p.getString("boot_outcome", null), BootOutcome.NONE); }
        long bootAt() { return p.getLong("boot_at", 0); }
        String bootSkip() { return p.getString("boot_skip", ""); }
        int bootCountRecorded() { return p.getInt("boot_count", -2); }

        void setBoot(BootTrigger t, BootOutcome o, long at, String skip, int bootCount) {
            p.edit().putString("boot_trigger", t.name()).putString("boot_outcome", o.name()).putLong("boot_at", at)
                    .putString("boot_skip", skip == null ? "" : skip).putInt("boot_count", bootCount).apply();
        }

        /**
         * 解除配对后：开关回默认，配对相关的记录全清（「重启后自动准备」仍是默认开）。keepNoExpiry：授权超时还没恢复成原值，
         * 留着原值、「是镜投改的」和待办（集成检视 A9）。
         */
        boolean clearAfterUnpair(boolean keepNoExpiry, boolean keepAutoPending) {
            SharedPreferences.Editor e = p.edit().remove("revoked").remove("key_bad").remove("grant_refused")
                    .remove("no_expiry").remove("no_expiry_at").remove("no_expiry_read_failed").remove("user_stopped")
                    .remove("renew").remove("renew_at").remove("last_connect_at").remove("cast_via_helper")
                    .remove("auto_prepare");
            // 复检 M4：授权和白名单没收回时留着撤销待办（开关本身回默认）
            if (!keepAutoPending) e.remove("auto_pending");
            if (keepNoExpiry && !p.contains("no_expiry_pending") && VdCompensation.VERIFY.equals(noExpiryPending())) {
                // 旧缓存可能是唯一的来源线索。即使清掉显示缓存，也保留只读核实标记。
                e.putString("no_expiry_pending", VdCompensation.VERIFY);
            }
            if (!keepNoExpiry) {
                e.remove("no_expiry_confirmed").remove("no_expiry_by_us")
                        .remove("no_expiry_original").remove("no_expiry_pending");
            }
            return commit(e);
        }

        // ---- 集成检视 A9：补偿待办（VdCompensation.Store）----

        @Override
        public Boolean autoPending() {
            return p.contains("auto_pending") ? p.getBoolean("auto_pending", false) : null;
        }

        @Override
        public boolean beginAuto(boolean on) {
            SharedPreferences.Editor e = p.edit().putBoolean("auto_prepare", on).putBoolean("auto_pending", on);
            if (on) e.remove("grant_refused");
            return commit(e);
        }

        @Override
        public boolean refuseAuto() {
            return commit(p.edit().putBoolean("grant_refused", true).putBoolean("auto_prepare", false)
                    .remove("auto_pending"));
        }

        @Override
        public boolean setAutoPending(Boolean target) {
            // 复检 M4（夜间）：不按内存里的值跳过。上一次 commit 失败时内存已经是新值、盘上不是，跳过就会把没落盘当成已落盘；
            // 同值 commit 在盘上落后于内存时会重写（SharedPreferencesImpl 按内存代次比较），落盘了才返回 true
            if (target == null) return commit(p.edit().remove("auto_pending"));
            return commit(p.edit().putBoolean("auto_pending", target));
        }

        @Override
        public boolean recordNoExpiry(String original, boolean confirmed, String step) {
            SharedPreferences.Editor e = p.edit().remove("no_expiry_by_us");
            if (step == null && confirmed) {
                // 助手已经成功写并读回，随后单独刷新失败时仍有这次已知读数。
                e.putString("no_expiry", NoExpiry.ON_BY_MIRROR.name())
                        .putLong("no_expiry_at", System.currentTimeMillis()).remove("no_expiry_read_failed");
            } else if (step == null) {
                // 归属和过期的来源缓存一起失效，否则下次解码可能再把旧缓存当成待核实记录。
                e.remove("no_expiry").remove("no_expiry_at");
            }
            return commit(e.putString("no_expiry_original", original == null ? DEFAULT : original)
                    .putBoolean("no_expiry_confirmed", confirmed).putString("no_expiry_pending", step));
        }

        @SuppressLint("ApplySharedPref")
        private static boolean commit(SharedPreferences.Editor e) {
            boolean ok = e.commit();
            if (!ok) AdbLog.w(TAG, "记录落盘失败");
            return ok;
        }

        private static <E extends Enum<E>> E enumOf(Class<E> c, String name, E dflt) {
            if (name == null) return dflt;
            try {
                return Enum.valueOf(c, name);
            } catch (IllegalArgumentException e) {
                return dflt;
            }
        }
    }
}
