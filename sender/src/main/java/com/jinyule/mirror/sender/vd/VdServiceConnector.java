package com.jinyule.mirror.sender.vd;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

import moe.shizuku.server.IShizukuService;
import moe.shizuku.server.IShizukuServiceConnection;

/**
 * 通过 Shizuku 拉起并绑定 {@link VdShellService}（shell 身份的子进程）。回调都在构造时给的 Handler 上。
 * 一个实例只绑一次；断开后要重绑就新建一个。
 */
public final class VdServiceConnector implements VdServiceBinding {
    private static final String TAG = "镜投.虚拟屏";
    static final String PROCESS_SUFFIX = "vd";
    static final String SERVICE_TAG = "mirror-vd";
    /** app_process 冷启动加类加载，真机一般 1～2 秒；超过这个就当失败。 */
    public static final long BIND_TIMEOUT_MS = 8000;

    public interface Callback {
        void onServiceConnected(IVdService service);

        /** 绑定失败或服务退出（只回调一次）。 */
        void onServiceDisconnected(VdError why);
    }

    private final Context context;
    private final ShizukuClient client;
    private final Handler handler;
    private final ComponentName component;
    private Callback callback;
    private IVdCallback displayCallback;
    private IBinder shizukuServer;
    private volatile IBinder serviceBinder;
    private volatile boolean finished;

    private final IBinder.DeathRecipient death = () -> {
        Log.w(TAG, "虚拟屏服务进程退出");
        finish(VdError.SERVICE_DIED);
    };

    private final Runnable timeout = () -> {
        if (serviceBinder == null) {
            Log.w(TAG, "虚拟屏服务 " + BIND_TIMEOUT_MS + "ms 内没有连上");
            finish(VdError.SERVICE_TIMEOUT);
        }
    };

    private final IShizukuServiceConnection.Stub connection = new IShizukuServiceConnection.Stub() {
        @Override
        public void connected(IBinder b) {
            handler.post(() -> onConnected(b));
        }

        @Override
        public void died() {
            handler.post(() -> finish(VdError.SERVICE_DIED));
        }
    };

    public VdServiceConnector(Context context, ShizukuClient client, Handler handler) {
        this.context = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        this.client = client;
        this.handler = handler;
        this.component = new ComponentName(this.context.getPackageName(), VdShellService.class.getName());
    }

    /** 开始绑定（立即返回，结果经 Callback）。Shizuku 不可用时直接抛出。 */
    @Override
    public void bind(Callback cb, IVdCallback vdCallback) throws VdError.VdException {
        if (callback != null) throw new IllegalStateException("已经绑定过");
        IShizukuService server = client.requireService();
        shizukuServer = server.asBinder();
        displayCallback = vdCallback;
        callback = cb;
        boolean debuggable = (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        Bundle args = ShizukuClient.userServiceArgs(component, PROCESS_SUFFIX, serviceVersion(context), debuggable,
                SERVICE_TAG);
        handler.postDelayed(timeout, BIND_TIMEOUT_MS);
        try {
            server.addUserService(connection, args);
        } catch (RemoteException | RuntimeException e) {
            handler.removeCallbacks(timeout);
            callback = null;
            throw new VdError.VdException(VdError.classify(e), "addUserService", e);
        }
        Log.i(TAG, "请求 Shizuku 启动虚拟屏服务");
    }

    private void onConnected(IBinder b) {
        if (finished) return;
        handler.removeCallbacks(timeout);
        if (b == null || !b.pingBinder()) {
            finish(VdError.SERVICE_DIED);
            return;
        }
        IVdService s = IVdService.Stub.asInterface(b);
        try {
            int v = s.version();
            if (v != VdShellService.VERSION) {
                // 旧 APK 留下的服务（Shizuku 按 version 参数判断，正常不会出现）
                Log.w(TAG, "虚拟屏服务版本 " + v + "，期望 " + VdShellService.VERSION);
                finish(VdError.SERVICE_MISMATCH);
                return;
            }
            b.linkToDeath(death, 0);
            serviceBinder = b;
            s.setCallback(displayCallback, shizukuServer);
            Log.i(TAG, "虚拟屏服务已连上，uid " + s.uid());
        } catch (RemoteException | RuntimeException e) {
            finish(VdError.classify(e));
            return;
        }
        Callback cb = callback;
        if (cb != null) cb.onServiceConnected(s);
    }

    private void finish(VdError why) {
        if (finished) return;
        finished = true;
        handler.removeCallbacks(timeout);
        IBinder b = serviceBinder;
        serviceBinder = null;
        if (b != null) {
            try {
                b.unlinkToDeath(death, 0);
            } catch (RuntimeException ignored) {
            }
        }
        Callback cb = callback;
        if (cb != null) handler.post(() -> cb.onServiceDisconnected(why));
    }

    /** 解绑并让 Shizuku 结束服务进程（虚拟屏、音频策略随进程一起释放）。不再回调。 */
    @Override
    public void unbind() {
        finished = true;
        callback = null;
        handler.removeCallbacks(timeout);
        IBinder b = serviceBinder;
        serviceBinder = null;
        if (b != null) {
            try {
                b.unlinkToDeath(death, 0);
            } catch (RuntimeException ignored) {
            }
        }
        client.removeUserService(connection, ShizukuClient.userServiceRemoveArgs(component, SERVICE_TAG));
    }

    /** Shizuku 按这个值判断要不要重启已在跑的服务：重装 APK（versionCode 不变的 debug 包）也要换新服务。 */
    static int serviceVersion(Context context) {
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return serviceVersion(pi.getLongVersionCode(), pi.lastUpdateTime);
        } catch (PackageManager.NameNotFoundException e) {
            return 1;
        }
    }

    /** 纯函数：由 versionCode 和 APK 更新时间合成一个正的 int。 */
    static int serviceVersion(long versionCode, long lastUpdateTime) {
        long h = versionCode * 1_000_003L ^ (lastUpdateTime / 1000);
        int v = (int) (h ^ (h >>> 32)) & 0x7fffffff;
        return v == 0 ? 1 : v;
    }
}
