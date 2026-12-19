package com.local.mirror.sender.vd.builtin;

import android.content.Context;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;

import com.local.mirror.sender.adb.AdbLog;
import com.local.mirror.sender.adb.AndroidAdb;
import com.local.mirror.sender.vd.IVdCallback;
import com.local.mirror.sender.vd.IVdService;
import com.local.mirror.sender.vd.VdError;
import com.local.mirror.sender.vd.VdServiceBinding;
import com.local.mirror.sender.vd.VdServiceConnector;

/**
 * 单独投经镜投助手拿 {@link IVdService}（§12.10.2：READY_HELPER）。投屏中助手的 Binder 掉了 → 回调
 * {@code SERVICE_DIED}，由 VdCaptureSources 现有的「重绑」规则处理（同一会话 60 秒内 1 次、整个会话 3 次，IMPL-SPEC §12.5），
 * 重绑 = 新建一个本类再 bind：引擎在投屏中会立刻重启助手（看门狗 RESTART_NOW），这里等它就绪；超出或失败 → 结束投屏，
 * 快照 {@code castViaHelper} 为真，界面用 V59。
 *
 * <p>解绑不让助手退出：只调 {@link IVdService#endSession()} 收尾这次投屏（常驻，设计决策 9）。
 */
public final class VdHelperBinding implements VdServiceBinding {
    private static final String TAG = "镜投.助手投屏";
    /** 等助手就绪的上限：一般已经就绪；投屏中重启一次约 5 秒，留一轮的余量。 */
    static final long READY_WAIT_MS = 45_000;

    /**
     * 选路：内置可用且已配对时，助手就绪或 Shizuku 不就绪 → 用镜投助手；否则返回 null（调用方走 Shizuku，或按原规则报错）。
     */
    public static VdServiceBinding choose(Context context, boolean shizukuReady) {
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        VdBuiltin.get(app);
        VdBuiltinEngine engine = VdBuiltinEngine.get(app);
        VdBuiltinSnapshot s = engine.snapshot();
        boolean usable = AndroidAdb.supported() && AndroidAdb.paired(app) && !s.romBlocked && !s.noWd
                && s.pairing == VdBuiltinSnapshot.Pairing.PAIRED;
        if (usable && (s.ready() || !shizukuReady)) return new VdHelperBinding(engine);
        if (shizukuReady) engine.castViaShizuku();
        return null;
    }

    private final VdBuiltinEngine engine;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean finished;
    private volatile boolean leased;
    private volatile IVdService service;
    private volatile IBinder.DeathRecipient death;

    VdHelperBinding(VdBuiltinEngine engine) {
        this.engine = engine;
    }

    @Override
    public void bind(VdServiceConnector.Callback cb, IVdCallback vdCallback) {
        engine.acquireCast();
        leased = true;
        engine.prepare(VdBuiltinActions.Trigger.START_CAST);
        Thread t = new Thread(() -> await(cb, vdCallback), "镜投-助手投屏");
        t.setDaemon(true);
        t.start();
    }

    private void await(VdServiceConnector.Callback cb, IVdCallback vdCallback) {
        long end = SystemClock.elapsedRealtime() + READY_WAIT_MS;
        IVdService s = null;
        while (!finished && SystemClock.elapsedRealtime() < end) {
            s = engine.connector().service();
            if (s != null) break;
            HelperRound r = engine.connector().round();
            if (r.phase() == HelperRound.Phase.FAILED) break;
            SystemClock.sleep(150);
        }
        if (finished) return;
        if (s == null) {
            AdbLog.w(TAG, "镜投助手没准备好：" + engine.snapshot().failCause);
            disconnect(cb, VdError.SERVICE_TIMEOUT);
            return;
        }
        IVdService svc = s;
        IBinder.DeathRecipient d = () -> {
            AdbLog.w(TAG, "投屏中镜投助手断开");
            disconnect(cb, VdError.SERVICE_DIED);
        };
        try {
            svc.asBinder().linkToDeath(d, 0);
            svc.setCallback(vdCallback, null);
        } catch (RemoteException | RuntimeException e) {
            disconnect(cb, VdError.classify(e));
            return;
        }
        death = d;
        service = svc;
        if (finished) return;
        AdbLog.i(TAG, "单独投走镜投助手");
        main.post(() -> {
            if (!finished) cb.onServiceConnected(svc);
        });
    }

    private void disconnect(VdServiceConnector.Callback cb, VdError why) {
        if (finished) return;
        finished = true;
        unlink();
        release();
        main.post(() -> cb.onServiceDisconnected(why));
    }

    @Override
    public void unbind() {
        finished = true;
        unlink();
        IVdService s = service;
        service = null;
        if (s != null) {
            Thread t = new Thread(() -> {
                try {
                    s.endSession();
                } catch (RemoteException | RuntimeException e) {
                    AdbLog.i(TAG, "收尾时助手已不在：" + e.getClass().getSimpleName());
                }
            }, "镜投-助手收尾");
            t.setDaemon(true);
            t.start();
        }
        release();
    }

    private void unlink() {
        IVdService s = service;
        IBinder.DeathRecipient d = death;
        death = null;
        if (s != null && d != null) {
            try {
                s.asBinder().unlinkToDeath(d, 0);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private synchronized void release() {
        if (!leased) return;
        leased = false;
        engine.releaseCast();
    }
}
