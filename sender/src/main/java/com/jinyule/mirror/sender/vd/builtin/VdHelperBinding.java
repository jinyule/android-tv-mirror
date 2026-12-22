package com.jinyule.mirror.sender.vd.builtin;

import android.content.Context;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;

import com.jinyule.mirror.sender.adb.AdbLog;
import com.jinyule.mirror.sender.adb.AndroidAdb;
import com.jinyule.mirror.sender.vd.IVdCallback;
import com.jinyule.mirror.sender.vd.IVdService;
import com.jinyule.mirror.sender.vd.VdError;
import com.jinyule.mirror.sender.vd.VdHelperConnector;
import com.jinyule.mirror.sender.vd.VdServiceBinding;
import com.jinyule.mirror.sender.vd.VdServiceConnector;

/**
 * 单独投经镜投助手拿 {@link IVdService}（§12.10.2：READY_HELPER）。投屏中助手的 Binder 掉了 → 回调
 * {@code SERVICE_DIED}，由 VdCaptureSources 现有的「重绑」规则处理（同一会话 60 秒内 1 次、整个会话 3 次，IMPL-SPEC §12.5），
 * 重绑 = 新建一个本类再 bind：引擎在投屏中会立刻重启助手（看门狗 RESTART_NOW），这里等它就绪；超出或失败 → 结束投屏，
 * 快照 {@code castViaHelper} 为真，界面用 V59。
 *
 * <p>乐观恢复（投屏中就绪后丢了）：连接器在新助手交接后、确认完之前就给出暂用的 Binder（{@link VdHelperConnector#castHelper()}），
 * 这里照常接上；暂用期间（这一代还没确认）断开时 {@link #unconfirmedLoss()} 为真，VdCaptureSources 把它当成同一次重绑的
 * 回滚（撤掉、再等确认好的助手），不再扣一次重绑额度。
 *
 * <p>解绑不让助手退出：只调 {@link IVdService#closeSession(int)} 收尾这次投屏（常驻，设计决策 9；带会话号，集成检视 A5）。
 */
public final class VdHelperBinding implements VdServiceBinding {
    private static final String TAG = "镜投.助手投屏";
    /** 等助手就绪的上限：一般已经就绪；投屏中重启一次约 5 秒，留一轮的余量。 */
    static final long READY_WAIT_MS = 45_000;
    /** 选路时等第一次快照的上限（只在进程刚起来时会等）。 */
    static final long CHOOSE_WAIT_MS = 1_000;
    /** 等助手时多久看一次（乐观恢复时交接一到就要接上，断声按这个粒度算）。 */
    static final long POLL_MS = 50;

    /**
     * 选路：内置可用且已配对时，助手就绪或 Shizuku 不就绪 → 用镜投助手；否则返回 null（调用方走 Shizuku，或按原规则报错）。
     */
    public static VdServiceBinding choose(Context context, boolean shizukuReady) {
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        VdBuiltin.get(app);
        VdBuiltinEngine engine = VdBuiltinEngine.get(app);
        // 集成检视 A7：快照在后台线程拼；冷启动刚建引擎时第一次还没拼好，最多等一小会儿拿真实值
        VdBuiltinSnapshot s = engine.snapshotAwaitingFirst(CHOOSE_WAIT_MS);
        boolean usable = AndroidAdb.supported() && AndroidAdb.paired(app) && !s.romBlocked && !s.noWd
                && s.pairing == VdBuiltinSnapshot.Pairing.PAIRED;
        if (usable && (s.ready() || !shizukuReady)) return new VdHelperBinding(engine);
        if (shizukuReady) engine.castViaShizuku();
        return null;
    }

    private final VdBuiltinEngine engine;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** 发布 / 停止 / 掉线的原子转换（集成检视 A5）。 */
    private final CastLease<Session> lease = new CastLease<>();
    private volatile boolean leased;
    /** 这次绑定的登记序号（复检 F8：bind 调用时领，服务端按它判断谁更新）。 */
    private volatile long order;
    /** 拿到的是乐观恢复中暂用的助手，记下代次（-1 不是暂用）。 */
    private volatile int provisionalGen = -1;

    /** 已发布的一次会话：服务、我们登记的死亡监听、服务端给的会话号。 */
    private static final class Session {
        final IVdService service;
        final IBinder.DeathRecipient death;
        final int id;

        Session(IVdService service, IBinder.DeathRecipient death, int id) {
            this.service = service;
            this.death = death;
            this.id = id;
        }
    }

    VdHelperBinding(VdBuiltinEngine engine) {
        this.engine = engine;
    }

    @Override
    public void bind(VdServiceConnector.Callback cb, IVdCallback vdCallback) {
        engine.acquireCast();
        leased = true;
        order = BindingOrder.next();
        engine.prepare(VdBuiltinActions.Trigger.START_CAST);
        Thread t = new Thread(() -> await(cb, vdCallback), "镜投-助手投屏");
        t.setDaemon(true);
        t.start();
    }

    private void await(VdServiceConnector.Callback cb, IVdCallback vdCallback) {
        long end = SystemClock.elapsedRealtime() + READY_WAIT_MS;
        IVdService s = null;
        while (!lease.finished() && SystemClock.elapsedRealtime() < end) {
            VdHelperConnector.CastHelper h = engine.connector().castHelper();
            if (h != null && h.service != null) {
                s = h.service;
                provisionalGen = h.provisional ? h.generation : -1;
                if (h.provisional) AdbLog.i(TAG, "新助手已交接、还在确认，先接上投屏（第 " + h.generation + " 代）");
                break;
            }
            HelperRound r = engine.connector().round();
            if (r.phase() == HelperRound.Phase.FAILED) break;
            SystemClock.sleep(POLL_MS);
        }
        if (lease.finished()) return;
        if (s == null) {
            AdbLog.w(TAG, "镜投助手没准备好：" + engine.snapshot().failCause);
            disconnect(cb, VdError.SERVICE_TIMEOUT);
            return;
        }
        IVdService svc = s;
        IBinder.DeathRecipient d = () -> {
            AdbLog.w(TAG, unconfirmedLoss() ? "暂用的镜投助手确认前断开，撤回到等确认好的助手" : "投屏中镜投助手断开");
            disconnect(cb, VdError.SERVICE_DIED);
        };
        int id;
        try {
            svc.asBinder().linkToDeath(d, 0);
        } catch (RemoteException | RuntimeException e) {
            disconnect(cb, VdError.classify(e));
            return;
        }
        try {
            // 集成检视 A5：带会话号登记，收尾只收自己这一次
            id = svc.openSession(vdCallback, order);
        } catch (RemoteException | RuntimeException e) {
            unlink(svc, d);
            disconnect(cb, VdError.classify(e));
            return;
        }
        if (id == 0) {
            // 复检 F8：服务端已经登记过更新的绑定，这次是迟到的旧绑定：不收、也没动新投屏
            AdbLog.i(TAG, "开会话被拒：已有更新的投屏绑定");
            unlink(svc, d);
            disconnect(cb, VdError.SERVICE_TIMEOUT);
            return;
        }
        Session session = new Session(svc, d, id);
        if (!lease.publish(session)) {
            // 登记之后、发布之前被停了：这次会话由我们自己收
            AdbLog.i(TAG, "开会话时投屏已经停了，收掉会话 " + id);
            closeAsync(session);
            return;
        }
        AdbLog.i(TAG, "单独投走镜投助手（会话 " + id + "）");
        main.post(() -> {
            if (!lease.finished()) cb.onServiceConnected(svc);
        });
    }

    private void disconnect(VdServiceConnector.Callback cb, VdError why) {
        if (lease.finished()) return;
        Session s = lease.finish();
        if (s != null) unlink(s.service, s.death);
        release();
        main.post(() -> cb.onServiceDisconnected(why));
    }

    /** 拿到的是暂用的助手，而它那一代至今没确认过（确认前就断了 / 还在确认）。 */
    @Override
    public boolean unconfirmedLoss() {
        int g = provisionalGen;
        return g >= 0 && !engine.connector().confirmed(g);
    }

    @Override
    public void unbind() {
        Session s = lease.finish();
        if (s != null) closeAsync(s);
        release();
    }

    /** 收尾这次会话（另起线程，不堵调用方）：先解掉死亡监听，再带会话号收尾。 */
    private static void closeAsync(Session s) {
        unlink(s.service, s.death);
        Thread t = new Thread(() -> {
            try {
                s.service.closeSession(s.id);
            } catch (RemoteException | RuntimeException e) {
                AdbLog.i(TAG, "收尾时助手已不在：" + e.getClass().getSimpleName());
            }
        }, "镜投-助手收尾");
        t.setDaemon(true);
        t.start();
    }

    private static void unlink(IVdService s, IBinder.DeathRecipient d) {
        try {
            s.asBinder().unlinkToDeath(d, 0);
        } catch (RuntimeException ignored) {
        }
    }

    private synchronized void release() {
        if (!leased) return;
        leased = false;
        engine.releaseCast();
    }
}
