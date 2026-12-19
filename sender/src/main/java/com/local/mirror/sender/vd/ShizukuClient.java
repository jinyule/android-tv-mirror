// 协议参照 Shizuku-API 13.1.5（Copyright (c) 2021 RikkaW，MIT）https://github.com/RikkaApps/Shizuku-API 的 api/src/main/java/rikka/shizuku/Shizuku.java，
// 重新编写、未照搬代码；详见仓库根目录 THIRD_PARTY_NOTICES.md。
package com.local.mirror.sender.vd;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.CopyOnWriteArrayList;

import moe.shizuku.server.IShizukuApplication;
import moe.shizuku.server.IShizukuService;
import moe.shizuku.server.IShizukuServiceConnection;

/**
 * 自写的最小 Shizuku 客户端（不引入官方库，官方库带 AndroidX，见 WP-V-design.md 第 2 节）。协议参照
 * rikka.shizuku.Shizuku 13.1.5：收 binder → attachApplication → bindApplication 回报版本和授权 →
 * requestPermission → dispatchRequestPermissionResult；UserService 用 addUserService / removeUserService。
 *
 * <p>进程内单例；状态变化在主线程上通知 {@link Listener}。
 */
public final class ShizukuClient {
    private static final String TAG = "镜投.Shizuku";
    public static final String MANAGER_PACKAGE = "moe.shizuku.privileged.api";
    /** 本客户端实现的 Shizuku API 版本（attachApplication 里上报）。 */
    static final int API_VERSION = 13;

    // ShizukuApiConstants 里的线协议键
    static final String BIND_SERVER_VERSION = "shizuku:attach-reply-version";
    static final String BIND_SERVER_PATCH_VERSION = "shizuku:attach-reply-patch-version";
    static final String BIND_SERVER_UID = "shizuku:attach-reply-uid";
    static final String BIND_PERMISSION_GRANTED = "shizuku:attach-reply-permission-granted";
    static final String BIND_SHOULD_SHOW_RATIONALE = "shizuku:attach-reply-should-show-request-permission-rationale";
    static final String REQUEST_PERMISSION_REPLY_ALLOWED = "shizuku:request-permission-reply-allowed";
    static final String ATTACH_PACKAGE_NAME = "shizuku:attach-package-name";
    static final String ATTACH_API_VERSION = "shizuku:attach-api-version";
    static final String USER_SERVICE_ARG_TAG = "shizuku:user-service-arg-tag";
    static final String USER_SERVICE_ARG_COMPONENT = "shizuku:user-service-arg-component";
    static final String USER_SERVICE_ARG_DEBUGGABLE = "shizuku:user-service-arg-debuggable";
    static final String USER_SERVICE_ARG_VERSION_CODE = "shizuku:user-service-arg-version-code";
    static final String USER_SERVICE_ARG_PROCESS_NAME = "shizuku:user-service-arg-process-name";
    static final String USER_SERVICE_ARG_DAEMON = "shizuku:user-service-arg-daemon";
    static final String USER_SERVICE_ARG_USE_32_BIT = "shizuku:user-service-arg-use-32-bit-app-process";
    static final String USER_SERVICE_ARG_REMOVE = "shizuku:user-service-remove";

    public interface Listener {
        /** 状态可能变了（主线程）。 */
        void onShizukuStatus(ShizukuStatus status);
    }

    private static volatile ShizukuClient instance;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    /** 时钟（elapsedRealtime）；单测换成可控的。 */
    private volatile java.util.function.LongSupplier clock = SystemClock::elapsedRealtime;

    /*
     * 检视 M1：binder 每更替一次（收到新的 / 断开）代次加一。死亡回调、ping 复查、握手和授权回调都带着自己所属的代次，
     * 先核对代次再在同一个临界区里更新客户端字段和启动判定；旧 binder 迟到的事件不会清掉新 binder。
     * 同步 binder 调用（ping、attachApplication、checkSelfPermission…）都在锁外，回写前再核对代次。
     */
    private final Object lock = new Object();
    private int gen;
    private IBinder binder;
    private IShizukuService service;
    private IBinder.DeathRecipient death;
    private int attach = ShizukuStatus.ATTACH_PENDING;
    private int serverVersion = -1;
    private int serverPatch = -1;
    private int serverUid = -1;
    private boolean granted;
    private boolean denyForever;
    private volatile boolean lastPermissionDenied;
    /** 启动成功判定（B7 改进方案 C）：进程级，用户在 Shizuku 里时镜投界面不在前台，binder 事件也要记下。 */
    private final ShizukuStartWatch watch = new ShizukuStartWatch();

    public boolean lastPermissionDenied() { return lastPermissionDenied; }

    public ShizukuStartWatch watch() { return watch; }

    /** 当前时间（elapsedRealtime 毫秒），界面和判定用同一个时钟。 */
    public long now() { return clock.getAsLong(); }

    /** 单测用：换时钟。 */
    void setClock(java.util.function.LongSupplier c) { clock = c; }

    /** 当前 binder 代次（单测用）。 */
    int generation() {
        synchronized (lock) {
            return gen;
        }
    }

    /**
     * 界面一次读出的状态（检视 M1、M2）：Shizuku 状态、启动判定阶段、下次该重查的时间都按同一时刻、同一临界区算，
     * 不会把旧 binder 的「已稳定」和新 binder 的「已就绪」拼在一起。
     */
    public static final class Snapshot {
        public final long at;
        public final ShizukuStatus status;
        public final ShizukuStartWatch.Phase phase;
        /** 不来新事件时多少毫秒后阶段可能变；-1 = 不会再变。 */
        public final long recheckIn;
        public final int tries;
        public final int received;
        /** 这份快照所属的 binder 代次（探活时带上，复检 R1）。 */
        public final int gen;
        /** 当前 binder 收到满 2.5 秒、还没 ping 确认过：先 {@link #verify(int)} 再下结论。 */
        public final boolean confirmDue;

        public Snapshot(long at, ShizukuStatus status, ShizukuStartWatch.Phase phase, long recheckIn, int tries,
                        int received) {
            this(at, status, phase, recheckIn, tries, received, 0, false);
        }

        public Snapshot(long at, ShizukuStatus status, ShizukuStartWatch.Phase phase, long recheckIn, int tries,
                        int received, int gen, boolean confirmDue) {
            this.at = at;
            this.status = status;
            this.phase = phase;
            this.recheckIn = recheckIn;
            this.tries = tries;
            this.received = received;
            this.gen = gen;
            this.confirmDue = confirmDue;
        }
    }

    /** 每个代次自己的回调对象：旧代次的握手 / 授权结果到了直接丢掉。 */
    private final class Application extends IShizukuApplication.Stub {
        private final int owner;

        Application(int owner) {
            this.owner = owner;
        }

        @Override
        public void bindApplication(Bundle data) {
            onBindApplication(owner, data);
        }

        @Override
        public void dispatchRequestPermissionResult(int requestCode, Bundle data) {
            onPermissionResult(owner, data);
        }

        @Override
        public void showPermissionConfirmation(int requestUid, int requestPid, String requestPackageName, int requestCode) {
            // 只有 Sui 会调，镜投不处理
        }
    }

    void onBindApplication(int owner, Bundle data) {
        synchronized (lock) {
            if (owner != gen) {
                Log.w(TAG, "丢掉旧服务端的握手回复（代次 " + owner + "，当前 " + gen + "）");
                return;
            }
            serverVersion = data.getInt(BIND_SERVER_VERSION, -1);
            serverPatch = data.getInt(BIND_SERVER_PATCH_VERSION, -1);
            serverUid = data.getInt(BIND_SERVER_UID, -1);
            granted = data.getBoolean(BIND_PERMISSION_GRANTED, false);
            denyForever = data.getBoolean(BIND_SHOULD_SHOW_RATIONALE, false);
            attach = ShizukuStatus.ATTACH_OK;
            Log.i(TAG, "握手完成：服务端 v" + serverVersion + "." + serverPatch + " uid " + serverUid + " 已授权 " + granted);
        }
        notifyListeners();
    }

    void onPermissionResult(int owner, Bundle data) {
        boolean allowed = data.getBoolean(REQUEST_PERMISSION_REPLY_ALLOWED, false);
        IShizukuService s;
        synchronized (lock) {
            if (owner != gen) return;
            lastPermissionDenied = !allowed;
            granted = allowed;
            s = service;
        }
        Log.i(TAG, "授权结果：" + (allowed ? "允许" : "拒绝"));
        if (!allowed && s != null) {
            // 再查一次是不是「拒绝且不再询问」（锁外的同步调用，回写前核对代次）
            boolean deny = false;
            try {
                deny = s.shouldShowRequestPermissionRationale();
            } catch (RemoteException | RuntimeException e) {
                Log.w(TAG, "查询是否永久拒绝失败", e);
            }
            synchronized (lock) {
                if (owner == gen) denyForever = deny;
            }
        }
        notifyListeners();
    }

    private ShizukuClient(Context context) {
        app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
    }

    public static ShizukuClient get(Context context) {
        ShizukuClient c = instance;
        if (c == null) {
            synchronized (ShizukuClient.class) {
                c = instance;
                if (c == null) {
                    c = new ShizukuClient(context);
                    instance = c;
                }
            }
        }
        return c;
    }

    /** 已建好的实例（Provider 收 binder 时可能还没有界面用过它）。 */
    static ShizukuClient peek() {
        return instance;
    }

    /** 单测用：丢掉进程级单例。 */
    static void resetForTest() {
        if (instance != null) instance.main.removeCallbacksAndMessages(null);
        instance = null;
    }

    public void addListener(Listener l) {
        listeners.addIfAbsent(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyListeners() {
        main.post(() -> {
            ShizukuStatus s = status();
            for (Listener l : listeners) l.onShizukuStatus(s);
        });
    }

    /**
     * 由 {@link ShizukuBinderProvider} 调用（binder 线程）；null 表示服务端死了（只给旧调用方兼容，按当前代次处理）。
     * 重复分发同一个 binder 不算新事件；收到时已经死掉的 binder 不替换当前的（检视 M1）。
     */
    void onBinderReceived(IBinder b) {
        if (b == null) {
            int g;
            synchronized (lock) {
                g = gen;
            }
            onBinderDied(g, "服务端退出");
            return;
        }
        int g;
        IShizukuService s;
        Application stub;
        synchronized (lock) {
            if (b == binder) return;
            // 先挂死亡通知：已经死了的 binder 直接丢掉，当前的不动
            int next = gen + 1;
            IBinder.DeathRecipient recipient = () -> onBinderDied(next, "服务端退出");
            try {
                b.linkToDeath(recipient, 0);
            } catch (RemoteException | RuntimeException e) {
                Log.w(TAG, "收到的 Shizuku binder 已经死了，忽略");
                return;
            }
            unlinkLocked();
            gen = next;
            binder = b;
            death = recipient;
            service = IShizukuService.Stub.asInterface(b);
            resetLocked();
            watch.received(now());
            g = gen;
            s = service;
            stub = new Application(g);
        }
        // 复检 R1：到 2.5 秒自己探活一次（界面不在前台、用户还在 Shizuku 里时也要有结论）
        main.postDelayed(() -> confirmWhenDue(g), ShizukuStartWatch.CONFIRM_MS);
        Log.i(TAG, "收到 Shizuku binder（代次 " + g + "），开始握手");
        Bundle args = new Bundle();
        args.putInt(ATTACH_API_VERSION, API_VERSION);
        args.putString(ATTACH_PACKAGE_NAME, app.getPackageName());
        try {
            s.attachApplication(stub, args);
        } catch (RemoteException | RuntimeException e) {
            // v11 以前的服务端没有这个事务号（或签名不同）
            Log.w(TAG, "attachApplication 失败，服务端可能太旧", e);
            synchronized (lock) {
                if (g == gen) attach = ShizukuStatus.ATTACH_FAILED;
            }
        }
        notifyListeners();
    }

    /** 代次 {@code owner} 的 binder 断了；已经换成别的代次就什么都不做。 */
    void onBinderDied(int owner, String why) {
        synchronized (lock) {
            if (owner != gen || binder == null) return;
            Log.w(TAG, "Shizuku " + why + "（代次 " + owner + "）");
            unlinkLocked();
            gen++;
            binder = null;
            service = null;
            death = null;
            resetLocked();
            watch.died(now());
        }
        notifyListeners();
    }

    private void unlinkLocked() {
        if (binder != null && death != null) {
            try {
                binder.unlinkToDeath(death, 0);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void resetLocked() {
        attach = ShizukuStatus.ATTACH_PENDING;
        serverVersion = -1;
        serverPatch = -1;
        serverUid = -1;
        granted = false;
        denyForever = false;
    }

    /**
     * 回到前台时复查（B7）：binder 还在但 ping 不通（死亡通知没送到，比如镜投进程被冻结过）就按断开处理。
     * ping 在锁外做，只处理 ping 时的那个代次（检视 M1：ping 旧 binder 失败不能清掉已经换上的新 binder）。
     */
    public void recheck() {
        IBinder b;
        int g;
        synchronized (lock) {
            b = binder;
            g = gen;
        }
        if (b != null && !b.pingBinder()) onBinderDied(g, "回到前台复查时 binder 已经不通");
    }

    /**
     * 对代次 {@code g} 的 binder 主动探活（复检 R1）：ping 在锁外做；不通就按这一代断开处理（没确认过 = 又停了），
     * 通了且已到 2.5 秒就记为确认。探活期间换了代次，结果一概不用。返回：这一代现在还是当前代次且 ping 通。
     * 提交「激活成功」之前调用，不能只看本地的存活记录（死亡通知可能还没到）。
     */
    public boolean verify(int g) {
        IBinder b;
        synchronized (lock) {
            if (g != gen || binder == null) return false;
            b = binder;
        }
        boolean ok;
        try {
            ok = b.pingBinder();
        } catch (RuntimeException e) {
            ok = false;
        }
        if (!ok) {
            onBinderDied(g, "确认时 ping 不通");
            return false;
        }
        boolean changed;
        synchronized (lock) {
            if (g != gen) return false;
            changed = watch.confirm(now());
        }
        if (changed) notifyListeners();
        return true;
    }

    /** 到点确认：还没到就按剩下的时间再排（单测换了时钟时会出现），已确认 / 换代就不做。 */
    private void confirmWhenDue(int g) {
        long wait;
        synchronized (lock) {
            if (g != gen || binder == null) return;
            wait = watch.confirmWait(now());
        }
        if (wait < 0) return;
        if (wait > 0) {
            main.postDelayed(() -> confirmWhenDue(g), wait);
            return;
        }
        verify(g);
    }

    /** 手机上装了 Shizuku 管理器（需要清单里的 queries 声明）。 */
    public boolean managerInstalled() {
        try {
            app.getPackageManager().getPackageInfo(MANAGER_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    public boolean binderAlive() {
        IBinder b;
        synchronized (lock) {
            b = binder;
        }
        return b != null && b.pingBinder();
    }

    public ShizukuStatus status() {
        return snapshot(now()).status;
    }

    /** 同一时刻、同一临界区读出状态和启动判定（检视 M1、M2）。 */
    public Snapshot snapshot(long at) {
        boolean installed = managerInstalled(); // 包管理器查询放在锁外
        synchronized (lock) {
            // isBinderAlive 只看本地记下的死亡状态，不发事务
            boolean alive = binder != null && binder.isBinderAlive();
            ShizukuStatus st = ShizukuStatus.classify(Build.VERSION.SDK_INT, alive || installed, alive, attach,
                    serverVersion, granted, denyForever);
            ShizukuStartWatch.Phase phase = watch.phase(at);
            return new Snapshot(at, st, phase, watch.recheckIn(at), watch.tries(), watch.receivedCount(), gen,
                    watch.confirmDue(at));
        }
    }

    /** 调试用的一行描述。 */
    public String describe() {
        ShizukuStatus st = status();
        synchronized (lock) {
            return st.name() + " 代次 " + gen + " 服务端 v" + serverVersion + "." + serverPatch + " uid " + serverUid
                    + " 已授权 " + granted + " 永久拒绝 " + denyForever;
        }
    }

    /** 服务端 uid（shell 2000 / root 0），没握手时为 -1。 */
    public int serverUid() {
        synchronized (lock) {
            return serverUid;
        }
    }

    /** 从 Shizuku 的「应用管理」回来时刷新手动授权的结果。 */
    public void refreshPermission() {
        IShizukuService current;
        int g;
        synchronized (lock) {
            if (attach != ShizukuStatus.ATTACH_OK) return;
            current = service;
            g = gen;
        }
        if (current == null) return;
        try {
            boolean allowed = current.checkSelfPermission();
            boolean denied = !allowed && current.shouldShowRequestPermissionRationale();
            synchronized (lock) {
                if (g != gen) return;
                granted = allowed;
                denyForever = denied;
                if (allowed) lastPermissionDenied = false;
            }
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "刷新授权失败", e);
        }
    }

    /** 弹 Shizuku 的授权框（结果经 Listener 通知）。没有 binder 或已永久拒绝时返回 false。 */
    public boolean requestPermission(int requestCode) {
        IShizukuService s;
        synchronized (lock) {
            s = service;
            if (s == null || granted || denyForever) return false;
        }
        try {
            s.requestPermission(requestCode);
            return true;
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "请求授权失败", e);
            return false;
        }
    }

    IShizukuService requireService() throws VdError.VdException {
        synchronized (lock) {
            if (service == null || !binder.isBinderAlive()) throw new VdError.VdException(VdError.SHIZUKU_NOT_RUNNING, null);
            if (!granted) throw new VdError.VdException(VdError.NO_PERMISSION, null);
            return service;
        }
    }

    /** UserService 的参数（参照 Shizuku.UserServiceArgs.forAdd / forRemove）。 */
    static Bundle userServiceArgs(ComponentName component, String processSuffix, int version, boolean debuggable,
                                  String tag) {
        Bundle b = new Bundle();
        b.putParcelable(USER_SERVICE_ARG_COMPONENT, component);
        b.putBoolean(USER_SERVICE_ARG_DEBUGGABLE, debuggable);
        b.putInt(USER_SERVICE_ARG_VERSION_CODE, version);
        // 非常驻：镜投进程死了，Shizuku 就销毁服务（虚拟屏和音频策略随之释放）
        b.putBoolean(USER_SERVICE_ARG_DAEMON, false);
        b.putBoolean(USER_SERVICE_ARG_USE_32_BIT, false);
        b.putString(USER_SERVICE_ARG_PROCESS_NAME, processSuffix);
        b.putString(USER_SERVICE_ARG_TAG, tag);
        return b;
    }

    static Bundle userServiceRemoveArgs(ComponentName component, String tag) {
        Bundle b = new Bundle();
        b.putParcelable(USER_SERVICE_ARG_COMPONENT, component);
        b.putString(USER_SERVICE_ARG_TAG, tag);
        b.putBoolean(USER_SERVICE_ARG_REMOVE, true);
        return b;
    }

    void removeUserService(IShizukuServiceConnection conn, Bundle args) {
        try {
            IShizukuService s;
            synchronized (lock) {
                s = service;
            }
            if (s != null) s.removeUserService(conn, args);
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "removeUserService 失败", e);
        }
    }
}
