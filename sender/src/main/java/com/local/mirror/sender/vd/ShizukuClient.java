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

    private final Object lock = new Object();
    private IBinder binder;
    private IShizukuService service;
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

    private final IBinder.DeathRecipient death = () -> {
        Log.w(TAG, "Shizuku 服务端退出");
        onBinderReceived(null);
    };

    private final IShizukuApplication.Stub application = new IShizukuApplication.Stub() {
        @Override
        public void bindApplication(Bundle data) {
            synchronized (lock) {
                serverVersion = data.getInt(BIND_SERVER_VERSION, -1);
                serverPatch = data.getInt(BIND_SERVER_PATCH_VERSION, -1);
                serverUid = data.getInt(BIND_SERVER_UID, -1);
                granted = data.getBoolean(BIND_PERMISSION_GRANTED, false);
                denyForever = data.getBoolean(BIND_SHOULD_SHOW_RATIONALE, false);
                attach = ShizukuStatus.ATTACH_OK;
            }
            Log.i(TAG, "握手完成：服务端 v" + serverVersion + "." + serverPatch + " uid " + serverUid + " 已授权 " + granted);
            notifyListeners();
        }

        @Override
        public void dispatchRequestPermissionResult(int requestCode, Bundle data) {
            boolean allowed = data.getBoolean(REQUEST_PERMISSION_REPLY_ALLOWED, false);
            lastPermissionDenied = !allowed;
            synchronized (lock) {
                granted = allowed;
                if (!allowed) {
                    // 再查一次是不是「拒绝且不再询问」
                    try {
                        IShizukuService s = service;
                        denyForever = s != null && s.shouldShowRequestPermissionRationale();
                    } catch (RemoteException | RuntimeException e) {
                        Log.w(TAG, "查询是否永久拒绝失败", e);
                    }
                }
            }
            Log.i(TAG, "授权结果：" + (allowed ? "允许" : "拒绝"));
            notifyListeners();
        }

        @Override
        public void showPermissionConfirmation(int requestUid, int requestPid, String requestPackageName, int requestCode) {
            // 只有 Sui 会调，镜投不处理
        }
    };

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

    /** 由 {@link ShizukuBinderProvider} 调用（binder 线程）；null 表示服务端死了。 */
    void onBinderReceived(IBinder b) {
        boolean had;
        boolean got;
        synchronized (lock) {
            if (b == binder) return;
            had = binder != null;
            if (binder != null) {
                try {
                    binder.unlinkToDeath(death, 0);
                } catch (RuntimeException ignored) {
                }
            }
            binder = b;
            service = b != null ? IShizukuService.Stub.asInterface(b) : null;
            attach = ShizukuStatus.ATTACH_PENDING;
            serverVersion = -1;
            serverUid = -1;
            granted = false;
            denyForever = false;
            if (b != null) {
                try {
                    b.linkToDeath(death, 0);
                } catch (RemoteException e) {
                    Log.w(TAG, "Shizuku binder 已经死了");
                    binder = null;
                    service = null;
                }
            }
            got = binder != null;
        }
        long now = SystemClock.elapsedRealtime();
        if (got) watch.received(now);
        else if (had) watch.died(now);
        if (service != null) {
            Log.i(TAG, "收到 Shizuku binder，开始握手");
            Bundle args = new Bundle();
            args.putInt(ATTACH_API_VERSION, API_VERSION);
            args.putString(ATTACH_PACKAGE_NAME, app.getPackageName());
            try {
                service.attachApplication(application, args);
            } catch (RemoteException | RuntimeException e) {
                // v11 以前的服务端没有这个事务号（或签名不同）
                Log.w(TAG, "attachApplication 失败，服务端可能太旧", e);
                synchronized (lock) {
                    attach = ShizukuStatus.ATTACH_FAILED;
                }
            }
        }
        notifyListeners();
    }

    /**
     * 回到前台时复查（B7）：binder 还在但 ping 不通（死亡通知没送到，比如镜投进程被冻结过）就按断开处理。
     * 由界面在主线程调用。
     */
    public void recheck() {
        IBinder b;
        synchronized (lock) {
            b = binder;
        }
        if (b != null && !b.pingBinder()) {
            Log.w(TAG, "回到前台复查：Shizuku binder 已经不通");
            onBinderReceived(null);
        }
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
        synchronized (lock) {
            boolean alive = binder != null && binder.pingBinder();
            return ShizukuStatus.classify(Build.VERSION.SDK_INT, alive || managerInstalled(), alive, attach,
                    serverVersion, granted, denyForever);
        }
    }

    /** 调试用的一行描述。 */
    public String describe() {
        synchronized (lock) {
            return status().name() + " 服务端 v" + serverVersion + "." + serverPatch + " uid " + serverUid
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
        synchronized (lock) {
            if (attach != ShizukuStatus.ATTACH_OK) return;
            current = service;
        }
        if (current == null) return;
        try {
            boolean allowed = current.checkSelfPermission();
            boolean denied = !allowed && current.shouldShowRequestPermissionRationale();
            synchronized (lock) {
                if (current != service) return;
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
            if (service == null || !binder.pingBinder()) throw new VdError.VdException(VdError.SHIZUKU_NOT_RUNNING, null);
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
