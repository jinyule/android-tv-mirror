package com.local.mirror.sender.vd;

import android.content.Context;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Binder;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Shizuku UserService：由 Shizuku 用 app_process 以 shell 身份（uid 2000）在单独进程里构造（需要
 * {@code (Context)} 构造函数，Context 是本 App 的包 Context）。只在这个进程里运行，App 进程不要直接 new。
 *
 * <p>控制命令在 {@link #lock} 内串行执行。触控走独立的单向事务，只读取缓存的 displayId。
 */
public final class VdShellService extends IVdService.Stub {
    private static final String TAG = "镜投.虚拟屏服务";
    /** 接口版本：IVdService 有不兼容改动时加一。 */
    public static final int VERSION = 8;

    private final Object lock = new Object();
    private final int appUid;
    private final Handler main;
    private final ShellEnv env;
    private final ShellActivities activities;
    private volatile ShellDisplay display;
    private final Object inputLock = new Object();
    private ShellInput input;
    private ShellAudio audio;
    private volatile IVdCallback callback;
    private IBinder shizukuServer;
    private final IBinder.DeathRecipient shizukuDeath = () -> {
        Log.w(TAG, "Shizuku 服务端退出，结束虚拟屏");
        destroy();
    };
    /** 真机走查 §6.3 第 2 条：镜投主进程死了（覆盖安装、强制停止）→ 马上按 StopPlan 收尾（先暂停再撤策略）。 */
    private IBinder clientBinder;
    /** 当前客户端 Binder 上登记的死亡监听（每个会话一个，带着自己的会话号，集成检视 A5）。 */
    private IBinder.DeathRecipient clientDeath;
    private final VdSessions sessions = new VdSessions();
    private String lastApp;
    private String activePackage;
    /** 最近一次停止时的逐任务移回结果，供状态页明确显示部分失败。 */
    private volatile String lastMoveStatus;
    private long launchedAt;
    private Object sessionManager;
    private java.lang.reflect.Method getSessions;
    private boolean sessionErrorLogged;
    private VdAppState.Location reportedLocation = VdAppState.Location.UNKNOWN;
    private int reportedPlayback;
    private final Runnable watchApp = this::watchApp;

    private int audioUid = -1;
    /**
     * DAY2 新问题 A：停止后还在盯的 App（包名 → 这一轮，见 {@link ParkedPlaybackGuard}）。在 {@link #main} 上跑，受 lock 保护。
     */
    private final Map<String, ParkWatch> parkWatches = new HashMap<>();
    /** 停止时先留着的回环（uid → 采音）：盯着的 App 这时再出声也只进回环、不外放，确认它停稳再撤。受 lock 保护。 */
    private final Map<Integer, ShellAudio> heldAudio = new HashMap<>();
    /** AudioPlaybackConfiguration 上的几个 SystemApi（反射，第一次用时取）。 */
    private Method clientUid;
    private Method playerState;
    private Method playerProxy;
    private boolean playbackErrorLogged;
    /**
     * 镜投助手（内置，经本机无线调试起）：常驻。镜投主进程死了只按 StopPlan 收尾、清掉回调，进程留着等镜投回来重新交接
     * （设计决策 9；POC 已知限制）。Shizuku UserService 不常驻：客户端死了就 destroy 退出（原行为）。
     */
    private final boolean resident;
    private final String appPackage;
    private ShellOps ops;
    private AdbManagerBridge adbManager;

    /** Shizuku UserService 用（反射构造，签名不能改）。 */
    public VdShellService(Context context) {
        this(context, false);
    }

    /** @param resident 镜投助手传 true（见 {@link #resident}） */
    public VdShellService(Context context, boolean resident) {
        this.resident = resident;
        appPackage = context.getPackageName();
        appUid = context.getApplicationInfo().uid;
        Looper l = Looper.getMainLooper();
        main = new Handler(l != null ? l : Looper.myLooper());
        env = new ShellEnv(context);
        activities = new ShellActivities(env.context);
        Log.i(TAG, "虚拟屏服务启动，uid " + android.os.Process.myUid() + " pid " + android.os.Process.myPid());
    }

    /**
     * 检视 m5（纵深防御）：只接受本 App 的调用；destroy 由 Shizuku 服务端发来（和本进程同 uid：adb 启动为 shell，
     * root 启动为 0）。binder 本来只经 Shizuku 交给本 App 的 connection，这里再拦一道。
     */
    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code != INTERFACE_TRANSACTION && !callerAllowed(code, Binder.getCallingUid())) {
            Log.w(TAG, "拒绝 uid " + Binder.getCallingUid() + " 的事务 " + code);
            throw new SecurityException("不允许该 UID 操作虚拟屏服务");
        }
        return super.onTransact(code, data, reply, flags);
    }

    private boolean callerAllowed(int code, int caller) {
        if (caller == appUid) return true;
        return code == TRANSACTION_destroy && (caller == android.os.Process.myUid() || caller == 0);
    }

    private static IllegalStateException toRemote(VdError.VdException e) {
        Log.w(TAG, e.getMessage(), e.getCause());
        return new IllegalStateException(VdError.encode(e.error, e.getMessage()));
    }

    private static IllegalStateException toRemote(VdError err, Throwable t) {
        Log.w(TAG, err.message, t);
        return new IllegalStateException(VdError.encode(err, err.message + "：" + t));
    }

    private ShellDisplay display() throws VdError.VdException {
        if (display == null) {
            try {
                display = new ShellDisplay(env.context, main, (id, w, h, rot, dpi, on) -> {
                    IVdCallback cb = callback;
                    if (cb == null) return;
                    try {
                        cb.onDisplayChanged(id, w, h, rot, dpi, on);
                    } catch (RemoteException e) {
                        Log.w(TAG, "回调 onDisplayChanged 失败", e);
                    }
                });
            } catch (ReflectiveOperationException | RuntimeException e) {
                throw new VdError.VdException(VdError.HIDDEN_API, "DisplayManager(Context)", e);
            }
        }
        return display;
    }

    private ShellInput input() throws VdError.VdException {
        synchronized (inputLock) {
            if (input == null) {
                try {
                    input = new ShellInput(env.context);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    throw new VdError.VdException(VdError.HIDDEN_API, "InputManager.injectInputEvent", e);
                }
            }
            return input;
        }
    }

    @Override
    public int version() {
        return VERSION;
    }

    @Override
    public int uid() {
        return android.os.Process.myUid();
    }

    @Override
    public void setCallback(IVdCallback cb, IBinder server) throws RemoteException {
        synchronized (lock) {
            // 镜投助手没有 Shizuku 服务端可盯（传 null）；它的生死由镜投自己盯 Binder
            if (server != null && server != shizukuServer) {
                try {
                    server.linkToDeath(shizukuDeath, 0);
                } catch (RemoteException e) {
                    // 服务端可能在启动后、登记监听之前就退出了。
                    main.post(this::destroy);
                    throw e;
                }
                if (shizukuServer != null) shizukuServer.unlinkToDeath(shizukuDeath, 0);
                shizukuServer = server;
            }
            openSessionLocked(cb);
        }
    }

    /**
     * 镜投助手：开一次投屏会话（集成检视 A5）。之前的会话（上一次投屏没收尾、或收尾还在路上）先收尾，再登记这次的回调。
     * 返回会话号，收尾时用 {@link #closeSession(int)} 带回来。
     */
    @Override
    public int openSession(IVdCallback cb, long order) {
        synchronized (lock) {
            // 复检 F8：迟到的旧绑定（序号比已登记过的旧）不收，也不清当前会话（那是新投屏）
            if (!sessions.admits(order)) {
                Log.i(TAG, "旧绑定迟到的开会话（序号 " + order + "），当前是会话 " + sessions.current() + "，不收");
                return 0;
            }
            if (sessions.current() != 0) {
                Log.i(TAG, "开新会话前先收掉上一次（会话 " + sessions.current() + "）");
                cleanupLocked();
            }
            return openSessionLocked(cb, order);
        }
    }

    private int openSessionLocked(IVdCallback cb) {
        return openSessionLocked(cb, null);
    }

    /** 持 lock：换成新会话，客户端 Binder 上登记带会话号的死亡监听。order 为 null = Shizuku 路径（不按序号）。 */
    private int openSessionLocked(IVdCallback cb, Long order) {
        unlinkClientLocked();
        IBinder client = cb == null ? null : cb.asBinder();
        int session = order == null ? sessions.open(client) : sessions.open(client, order);
        callback = cb;
        if (client != null) {
            IBinder.DeathRecipient d = () -> onClientDied(session, client);
            try {
                client.linkToDeath(d, 0);
                clientBinder = client;
                clientDeath = d;
            } catch (RemoteException e) {
                Log.w(TAG, "镜投主进程在登记回调时已经退出");
                main.post(() -> onClientGone(session, client));
            }
        }
        return session;
    }

    private void unlinkClientLocked() {
        if (clientBinder != null && clientDeath != null) {
            try {
                clientBinder.unlinkToDeath(clientDeath, 0);
            } catch (RuntimeException ignored) {
            }
        }
        clientBinder = null;
        clientDeath = null;
    }

    @Override
    public int createDisplay(Surface surface, int width, int height, int densityDpi, int flags) {
        synchronized (lock) {
            try {
                return display().create(surface, width, height, densityDpi, flags);
            } catch (VdError.VdException e) {
                throw toRemote(e);
            } catch (RuntimeException e) {
                throw toRemote(VdError.CREATE_DISPLAY_FAILED, e);
            }
        }
    }

    @Override
    public void setSurface(Surface surface, int width, int height, int densityDpi) {
        synchronized (lock) {
            try {
                display().setSurface(surface, width, height, densityDpi);
            } catch (VdError.VdException e) {
                throw toRemote(e);
            } catch (RuntimeException e) {
                throw toRemote(VdError.CREATE_DISPLAY_FAILED, e);
            }
        }
    }

    @Override
    public void releaseDisplay() {
        synchronized (lock) {
            if (display != null) display.release();
            lastApp = null;
            activePackage = null;
            main.removeCallbacks(watchApp);
        }
    }

    @Override
    public int resolveUid(String packageName) {
        try {
            return activities.resolveUid(packageName);
        } catch (VdError.VdException e) {
            throw toRemote(e);
        }
    }

    @Override
    public String startApp(String packageName, boolean reuseExisting) {
        synchronized (lock) {
            try {
                int id = display().requireVd().getDisplay().getDisplayId();
                String comp = activities.startApp(packageName, id, reuseExisting);
                lastApp = comp;
                observe(packageName);
                return comp;
            } catch (VdError.VdException e) {
                throw toRemote(e);
            } catch (RuntimeException e) {
                throw toRemote(VdError.START_APP_FAILED, e);
            }
        }
    }

    private void pauseMedia(int id) {
        try {
            long now = SystemClock.uptimeMillis();
            dispatchKey(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0), id);
            dispatchKey(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0), id);
        } catch (VdError.VdException e) {
            Log.w(TAG, "暂停旧播放器失败", e);
        }
    }

    @Override
    public void parkApp(String pkg) {
        synchronized (lock) {
            try {
                int id = display().requireVd().getDisplay().getDisplayId();
                if (pkg.equals(activePackage) && locateApp(pkg, id, false) != VdAppState.Location.PHONE) {
                    pauseMedia(id);
                    SystemClock.sleep(StopPlan.SETTLE_MS);
                    try {
                        activities.moveToMainBackground(pkg, id);
                    } finally {
                        // 换投别的 App：旧的退到手机后台，同样可能换屏重建后自己接着播
                        watchParkedLocked(pkg);
                    }
                }
            } catch (VdError.VdException e) {
                throw toRemote(e);
            }
        }
    }

    private void observe(String pkg) {
        cancelWatchLocked(pkg, "又投了它");
        activePackage = pkg;
        launchedAt = SystemClock.uptimeMillis();
        reportedLocation = VdAppState.Location.UNKNOWN;
        reportedPlayback = Integer.MIN_VALUE;
        main.removeCallbacks(watchApp);
        main.post(watchApp);
    }

    private void watchApp() {
        synchronized (lock) {
            String pkg = activePackage;
            int id = display != null ? display.displayId() : -1;
            if (pkg == null || id < 0) return;
            VdAppState.Location where = locateApp(pkg, id, SystemClock.uptimeMillis() - launchedAt < 1800);
            int playback;
            try { playback = state(controller(pkg)); }
            catch (RuntimeException e) { playback = PlaybackState.STATE_NONE; }
            IVdCallback cb = callback;
            if (cb != null && (where != reportedLocation || playback != reportedPlayback)) {
                reportedLocation = where;
                reportedPlayback = playback;
                try {
                    cb.onAppChanged(pkg, where.ordinal(), playback);
                } catch (RemoteException e) {
                    Log.w(TAG, "回调 App 状态失败", e);
                }
            }
            main.postDelayed(watchApp, 750);
        }
    }

    private VdAppState.Location locateApp(String pkg, int id, boolean launching) {
        boolean onPhone = false;
        boolean haveDisplayIds = false;
        for (ShellActivities.TaskRef task : activities.tasks()) {
            haveDisplayIds |= task.displayId >= 0;
            if (!pkg.equals(task.pkg)) continue;
            if (task.displayId == id) return VdAppState.Location.DISPLAY;
            if (task.displayId == 0) onPhone = true;
        }
        if (launching || !haveDisplayIds) return VdAppState.Location.UNKNOWN;
        return onPhone ? VdAppState.Location.PHONE : VdAppState.Location.EXITED;
    }

    private static int state(MediaController controller) {
        PlaybackState state = controller == null ? null : controller.getPlaybackState();
        return state == null ? PlaybackState.STATE_NONE : state.getState();
    }

    /**
     * 目标包的媒体会话（优先播放中的）。不用 MediaSessionManager：UserService 由 app_process 启动，
     * 媒体框架没初始化，构造它会抛 NPE（Android 16 实测）。直接调 ISessionManager.getSessions，
     * shell 有 MEDIA_CONTENT_CONTROL。
     */
    @SuppressWarnings("PrivateApi")
    private MediaController controller(String pkg) {
        if (pkg == null) return null;
        try {
            if (sessionManager == null) {
                IBinder b = (IBinder) Class.forName("android.os.ServiceManager")
                        .getMethod("getService", String.class).invoke(null, "media_session");
                Object manager = Class.forName("android.media.session.ISessionManager$Stub")
                        .getMethod("asInterface", IBinder.class).invoke(null, b);
                getSessions = manager.getClass().getMethod("getSessions", android.content.ComponentName.class, int.class);
                sessionManager = manager;
            }
            List<?> tokens = (List<?>) getSessions.invoke(sessionManager, null, android.os.Process.myUid() / 100000);
            MediaController found = null;
            for (Object t : tokens) {
                MediaController c = new MediaController(env.context, (MediaSession.Token) t);
                if (!pkg.equals(c.getPackageName())) continue;
                if (state(c) == PlaybackState.STATE_PLAYING) return c;
                if (found == null || state(found) == PlaybackState.STATE_NONE) found = c;
            }
            return found;
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (!sessionErrorLogged) {
                sessionErrorLogged = true;
                Log.w(TAG, "读媒体会话失败，播放状态显示为未知、播放键改为按屏注入", e);
            }
            return null;
        }
    }

    private boolean dispatchKey(KeyEvent event, int id) throws VdError.VdException {
        int key = event.getKeyCode();
        if (key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || key == KeyEvent.KEYCODE_MEDIA_PAUSE
                || key == KeyEvent.KEYCODE_MEDIA_PLAY) {
            try {
                MediaController target = controller(activePackage);
                if (target != null && target.dispatchMediaButtonEvent(event)) return true;
            } catch (RuntimeException ignored) {
                // OEM 或 App 不提供可用的 MediaSession，沿用按 displayId 注入。
            }
        }
        return input().injectKey(event, id);
    }

    @Override
    public void moveToDisplay(String pkg) {
        synchronized (lock) {
            try {
                int id = display().requireVd().getDisplay().getDisplayId();
                if (!pkg.equals(activePackage) || activities.movePackage(pkg, 0, id) == 0) {
                    throw new VdError.VdException(VdError.MOVE_FAILED, pkg);
                }
                observe(pkg);
            } catch (VdError.VdException e) {
                throw toRemote(e);
            }
        }
    }

    @Override
    public int moveAppsToMainDisplay() {
        synchronized (lock) {
            try {
                int id = display().requireVd().getDisplay().getDisplayId();
                return activities.moveAllToMain(id);
            } catch (VdError.VdException e) {
                throw toRemote(e);
            } catch (RuntimeException e) {
                throw toRemote(VdError.MOVE_FAILED, e);
            }
        }
    }

    @Override
    public int moveAppsToMainBackground() {
        synchronized (lock) {
            try {
                int id = display().requireVd().getDisplay().getDisplayId();
                String pkg = activePackage;
                int moved;
                try {
                    moved = activities.moveAllToMainBackground(id);
                } finally {
                    // DAY2 新问题 A：移回手机后被投的 App 可能换屏重建、自己接着播，盯一会儿（移失败的也盯：可能部分移回来了）
                    watchParkedLocked(pkg);
                }
                setMoveStatusLocked("全部成功（" + moved + " 个）");
                return moved;
            } catch (VdError.VdException e) {
                setMoveStatusLocked(e.getMessage());
                throw toRemote(e);
            } catch (RuntimeException e) {
                setMoveStatusLocked(e.toString());
                throw toRemote(VdError.MOVE_FAILED, e);
            }
        }
    }

    @Override
    public void startAudioCapture(int uid, ParcelFileDescriptor sink, int generation) {
        synchronized (lock) {
            // 停止时留着的同一个 uid 的回环先撤掉（再投、重绑）；同一 uid 不能挂两条回环
            releaseHeldLocked(uid, "又开始采这个 App 的声音");
            if (audio != null) {
                closeQuietly(sink);
                throw new IllegalStateException(VdError.encode(VdError.AUDIO_POLICY_FAILED, "已经在采集 uid " + audioUid));
            }
            // binder 传进来的 fd 在本次调用返回后就会被关掉，要自己 dup 一份
            ParcelFileDescriptor own;
            try {
                own = sink.dup();
                closeQuietly(sink);
            } catch (IOException e) {
                closeQuietly(sink);
                throw toRemote(VdError.AUDIO_PIPE_BROKEN, e);
            }
            // 复检 F8：起采音时就捕获会话、客户端和这个采音实例，异步的检查和通知都用这一组，不读彼时的当前值
            AudioRun run = new AudioRun(generation, sessions.current(), clientBinder, callback);
            ShellAudio a = new ShellAudio(env.context, uid, own,
                    (error, detail) -> main.post(() -> onAudioStopped(run, error, detail)));
            run.audio = a;
            // AudioPolicy 在本进程检查 Binder 调用者权限，采音应以 UserService 的 shell 身份执行。
            long identity = Binder.clearCallingIdentity();
            try {
                a.start();
            } catch (VdError.VdException e) {
                throw toRemote(e);
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
            audio = a;
            audioUid = uid;
        }
    }

    private void onClientDied(int session, IBinder client) {
        Log.w(TAG, "镜投主进程退出（会话 " + session + "），按 暂停 → 释放虚拟屏 → 撤策略 收尾"
                + (resident ? "（镜投助手：收尾后留着）" : ""));
        main.post(() -> onClientGone(session, client));
    }

    /**
     * 客户端没了：Shizuku 路径收尾退出；镜投助手只收尾、进程留着（设计决策 9）。只认仍是当前会话的那个客户端
     * （集成检视 A5：旧客户端迟到的死亡通知、采音兜底清不掉下一次投屏）。
     */
    private void onClientGone(int session, IBinder client) {
        synchronized (lock) {
            if (!sessions.isCurrentClient(session, client)) {
                Log.i(TAG, "旧会话 " + session + " 的客户端没了，当前是会话 " + sessions.current() + "，不动");
                return;
            }
        }
        if (resident) closeSession(session);
        else destroy();
    }

    /** 一次采音：起的时候的代次、会话、客户端、回调和采音实例（复检 F8）。 */
    private static final class AudioRun {
        final int generation;
        final int session;
        final IBinder client;
        final IVdCallback callback;
        volatile ShellAudio audio;

        AudioRun(int generation, int session, IBinder client, IVdCallback callback) {
            this.generation = generation;
            this.session = session;
            this.client = client;
            this.callback = callback;
        }
    }

    private void onAudioStopped(AudioRun run, VdError err, String detail) {
        if (err == VdError.AUDIO_PIPE_BROKEN) {
            // 真机走查 §6.3 第 2 条 / 复检 r1：主进程被杀时管道先断、死亡通知后到。先可靠地确认主进程死没死
            // （pingBinder，必要时 300 ms 后再探），死了就保留策略（声音进回环后没人读），由死亡回调或 Shizuku 的
            // destroy 按 StopPlan 先暂停再撤；3 秒内都没等到就自己收尾。复检 F8：会话和客户端用起采音时捕获的
            PipeBreakCheck.onPipeBroken(() -> alive(run.callback), main::postDelayed, () -> {
                Log.w(TAG, "采音管道断开且镜投已退出，保留音频策略，等收尾时先暂停再撤销");
                main.postDelayed(() -> onClientGone(run.session, run.client), 10L * StopPlan.SETTLE_MS);
            }, () -> stopAudioAfterFailure(run, err, detail));
            return;
        }
        stopAudioAfterFailure(run, err, detail);
    }

    /** 镜投主进程是否还活着：pingBinder 真的发一次事务，不读 isBinderAlive 的缓存标志（复检 r1）。 */
    private static boolean alive(IVdCallback cb) {
        if (cb == null) return false;
        try {
            return cb.asBinder().pingBinder();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void stopAudioAfterFailure(AudioRun run, VdError err, String detail) {
        IVdCallback cb;
        synchronized (lock) {
            // 复检 F8：只认起的那个采音实例（代次可能被不同的采音源重用），而且仍是起采音时的会话
            if (audio == null || audio != run.audio) return;
            ShellAudio a = audio;
            audio = null;
            audioUid = -1;
            a.stop();
            cb = sessions.audioStopApplies(a, run.audio, run.session) ? run.callback : null;
        }
        if (cb != null) {
            try {
                cb.onAudioStopped(run.generation, err.code, detail);
            } catch (RemoteException e) {
                Log.w(TAG, "回调 onAudioStopped 失败", e);
            }
        }
    }

    @Override
    public void stopAudioCapture() {
        synchronized (lock) {
            ShellAudio a = audio;
            audio = null;
            audioUid = -1;
            if (a != null) stopOrHoldLocked(a);
        }
    }

    @Override
    public void injectMotion(MotionEvent event, int displayId) {
        try {
            ShellDisplay current = display;
            if (displayId >= 0 && current != null && displayId == current.displayId()) {
                input().injectMotion(event, displayId);
            }
        } catch (VdError.VdException e) {
            Log.w(TAG, "注入触控失败", e);
        }
    }

    @Override
    public boolean injectKey(KeyEvent event) {
        try {
            synchronized (lock) {
                int id = display == null ? -1 : display.displayId();
                if (id >= 0 && event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PAUSE && activePackage != null
                        && locateApp(activePackage, id, false) == VdAppState.Location.PHONE) return false;
                return id >= 0 && dispatchKey(event, id);
            }
        } catch (VdError.VdException e) {
            throw toRemote(e);
        }
    }

    @Override
    public boolean setPreviewSurface(Surface surface, int width, int height) {
        synchronized (lock) {
            try {
                return display().setPreview(surface, width, height);
            } catch (VdError.VdException e) {
                throw toRemote(e);
            }
        }
    }

    @Override
    public String status() {
        synchronized (lock) {
            StringBuilder sb = new StringBuilder();
            sb.append("服务 uid ").append(android.os.Process.myUid()).append(" pid ").append(android.os.Process.myPid());
            sb.append("；").append(display == null ? "无虚拟屏" : display.describe());
            sb.append("；应用 ").append(lastApp);
            sb.append("；音频 ").append(audio != null ? "采集 uid " + audioUid : "关");
            try {
                int id = display == null ? -1 : display.displayId();
                if (id >= 0) {
                    StringBuilder t = new StringBuilder();
                    for (ShellActivities.TaskRef r : activities.tasks()) {
                        if (r.displayId == id) t.append(' ').append(r);
                    }
                    sb.append("；虚拟屏上的任务").append(t.length() == 0 ? " 无" : t.toString());
                }
            } catch (RuntimeException e) {
                sb.append("；列任务失败 ").append(e);
            }
            if (lastMoveStatus != null) sb.append("；任务收尾状态 ").append(lastMoveStatus);
            if (!parkWatches.isEmpty()) sb.append("；停止后盯着 ").append(parkWatches.keySet());
            if (!heldAudio.isEmpty()) sb.append("；留着的回环 uid ").append(heldAudio.keySet());
            return sb.toString();
        }
    }

    @Override
    public void destroy() {
        Log.i(TAG, "收到 destroy，收尾后退出");
        try {
            synchronized (lock) {
                cleanupLocked();
            }
        } finally {
            System.exit(0);
        }
    }

    /**
     * 按 StopPlan 收尾：先暂停、把任务退到手机后台（用户 12-20 反馈：不销毁，下次再投接着原来的页面），再释放虚拟屏，
     * 最后撤销回环。持 lock 调用。
     */
    private void cleanupLocked() {
        int id = display != null ? display.displayId() : -1;
        if (id >= 0 && activePackage != null
                && locateApp(activePackage, id, false) != VdAppState.Location.PHONE) {
            pauseMedia(id);
            SystemClock.sleep(StopPlan.SETTLE_MS);
            try {
                int moved = activities.moveAllToMainBackground(id);
                setMoveStatusLocked("全部成功（" + moved + " 个）");
            } catch (VdError.VdException | RuntimeException e) {
                setMoveStatusLocked(e.getMessage() == null ? e.toString() : e.getMessage());
                Log.w(TAG, "收尾时把任务退到手机后台失败，随虚拟屏一起结束", e);
            }
            watchParkedLocked(activePackage);
        }
        if (display != null) display.release();
        if (audio != null) {
            SystemClock.sleep(StopPlan.SETTLE_MS);
            ShellAudio a = audio;
            audio = null;
            audioUid = -1;
            stopOrHoldLocked(a);
        }
        activePackage = null;
        main.removeCallbacks(watchApp);
    }

    /** 「任务收尾状态」记下来，内置助手路径也打一行日志（以前只在 status 文本里，DAY2 验证）。持 lock。 */
    private void setMoveStatusLocked(String status) {
        lastMoveStatus = status;
        Log.i(TAG, "任务收尾状态：" + status);
    }

    // —— DAY2 新问题 A：停止后盯着被投的 App，在手机后台自己接着播就再暂停 ——

    /** 一轮盯：哪个 App、它的 uid、开始时它是不是已经在手机前台、判断逻辑。 */
    private final class ParkWatch implements Runnable {
        final String pkg;
        final int uid;
        final boolean frontAtStart;
        final ParkedPlaybackGuard guard;

        ParkWatch(String pkg, int uid, boolean frontAtStart, ParkedPlaybackGuard guard) {
            this.pkg = pkg;
            this.uid = uid;
            this.frontAtStart = frontAtStart;
            this.guard = guard;
        }

        @Override
        public void run() {
            onParkTick(this);
        }
    }

    /** 持 lock：任务刚退到手机后台，开始盯 pkg（同一个包已在盯就从头算）。 */
    private void watchParkedLocked(String pkg) {
        if (pkg == null) return;
        int uid;
        try {
            uid = activities.resolveUid(pkg);
        } catch (VdError.VdException | RuntimeException e) {
            uid = -1;
        }
        ParkWatch old = parkWatches.remove(pkg);
        if (old != null) main.removeCallbacks(old);
        ParkWatch w = new ParkWatch(pkg, uid, frontOnPhone(pkg), new ParkedPlaybackGuard(SystemClock.uptimeMillis()));
        parkWatches.put(pkg, w);
        Log.i(TAG, "停止投屏：盯着 " + pkg + "（uid " + uid + "）至少 " + ParkedPlaybackGuard.WINDOW_MS
                + " ms，在手机后台接着播就再暂停");
        main.postDelayed(w, ParkedPlaybackGuard.POLL_MS);
    }

    /** 持 lock：不盯了（又投了它），留着的回环一并撤。 */
    private void cancelWatchLocked(String pkg, String why) {
        ParkWatch w = pkg == null ? null : parkWatches.remove(pkg);
        if (w == null) return;
        main.removeCallbacks(w);
        Log.i(TAG, "停止后盯 " + pkg + " 提前结束：" + why + "（补发暂停 " + w.guard.pauses() + " 次）");
        releaseHeldLocked(w.uid, why);
    }

    private void onParkTick(ParkWatch w) {
        synchronized (lock) {
            if (parkWatches.get(w.pkg) != w) return;
            int started = startedPlayers(w.uid);
            boolean sessionPlaying;
            MediaController c = null;
            try {
                c = controller(w.pkg);
                sessionPlaying = state(c) == PlaybackState.STATE_PLAYING;
            } catch (RuntimeException e) {
                sessionPlaying = false;
            }
            boolean playing = started > 0 || sessionPlaying;
            boolean watching = !w.frontAtStart && frontOnPhone(w.pkg);
            ParkedPlaybackGuard.Action a = w.guard.tick(SystemClock.uptimeMillis(), playing, watching);
            switch (a) {
                case PAUSE:
                    String how = pauseParked(w, c);
                    Log.i(TAG, "停止投屏后 " + w.pkg + " 在手机后台接着播（播放器 " + started + " 个 started，媒体会话"
                            + (sessionPlaying ? "在播" : "没在播") + "），补发暂停第 " + w.guard.pauses() + " 次：" + how);
                    main.postDelayed(w, ParkedPlaybackGuard.POLL_MS);
                    break;
                case WAIT:
                    main.postDelayed(w, ParkedPlaybackGuard.POLL_MS);
                    break;
                case DONE:
                default:
                    parkWatches.remove(w.pkg);
                    if (!w.guard.settled()) {
                        // 放弃前最后一下：直接停这个 uid 的播放器（只动它自己的），再撤回环
                        Log.w(TAG, "停止后盯 " + w.pkg + "：" + w.guard.reason() + "，直接停它的播放器 "
                                + pausePlayers(w.uid) + " 个");
                    } else {
                        Log.i(TAG, "停止后盯 " + w.pkg + " 结束：" + w.guard.reason());
                    }
                    releaseHeldLocked(w.uid, w.guard.reason());
                    break;
            }
        }
    }

    /**
     * 只暂停这一个 App：优先它自己的媒体会话（transportControls.pause）；没有会话、或补发过还在播，再直接停它 uid 下
     * started 的播放器（AudioPlaybackConfiguration 的 PlayerProxy，shell 有 MODIFY_AUDIO_ROUTING）。
     * 不发全局媒体键：那会落到「最近在播」的会话上，可能把用户的音乐暂停掉。
     */
    private String pauseParked(ParkWatch w, MediaController c) {
        StringBuilder how = new StringBuilder();
        boolean viaSession = false;
        if (c != null) {
            try {
                c.getTransportControls().pause();
                viaSession = true;
                how.append("媒体会话");
            } catch (RuntimeException e) {
                how.append("媒体会话失败 ").append(e);
            }
        }
        if (!viaSession || w.guard.pauses() > 1) {
            if (how.length() > 0) how.append("，");
            how.append("直接停播放器 ").append(pausePlayers(w.uid)).append(" 个");
        }
        return how.toString();
    }

    /** uid 下状态是 started 的播放器个数；读不到（反射失败、系统抹掉了 uid）返回 -1。持 lock。 */
    private int startedPlayers(int uid) {
        if (uid < 0) return -1;
        try {
            int n = 0;
            for (AudioPlaybackConfiguration pc : playbackConfigs()) {
                if (playerUid(pc) == uid && playerStarted(pc)) n++;
            }
            return n;
        } catch (ReflectiveOperationException | RuntimeException e) {
            logPlaybackError(e);
            return -1;
        }
    }

    /** 直接停 uid 下 started 的播放器，返回停了几个。持 lock。 */
    private int pausePlayers(int uid) {
        if (uid < 0) return 0;
        int n = 0;
        try {
            for (AudioPlaybackConfiguration pc : playbackConfigs()) {
                if (playerUid(pc) != uid || !playerStarted(pc)) continue;
                if (playerProxy == null) playerProxy = AudioPlaybackConfiguration.class.getMethod("getPlayerProxy");
                Object proxy = playerProxy.invoke(pc);
                if (proxy == null) continue;
                proxy.getClass().getMethod("pause").invoke(proxy);
                n++;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            logPlaybackError(e);
        }
        return n;
    }

    private List<AudioPlaybackConfiguration> playbackConfigs() {
        AudioManager am = env.context.getSystemService(AudioManager.class);
        return am.getActivePlaybackConfigurations();
    }

    private int playerUid(AudioPlaybackConfiguration pc) throws ReflectiveOperationException {
        if (clientUid == null) clientUid = AudioPlaybackConfiguration.class.getMethod("getClientUid");
        return (int) clientUid.invoke(pc);
    }

    /** AudioPlaybackConfiguration.PLAYER_STATE_STARTED = 2。 */
    private boolean playerStarted(AudioPlaybackConfiguration pc) throws ReflectiveOperationException {
        if (playerState == null) playerState = AudioPlaybackConfiguration.class.getMethod("getPlayerState");
        return (int) playerState.invoke(pc) == 2;
    }

    private void logPlaybackError(Throwable e) {
        if (playbackErrorLogged) return;
        playbackErrorLogged = true;
        Log.w(TAG, "读播放器状态失败，停止后只按媒体会话判断在不在播", e);
    }

    /** 这个包是不是手机主屏最上面的任务（getRunningTasks 从上到下排）。 */
    private boolean frontOnPhone(String pkg) {
        for (ShellActivities.TaskRef t : activities.tasks()) {
            if (t.displayId == 0) return pkg.equals(t.pkg);
        }
        return false;
    }

    /** 持 lock：撤采音；这个 uid 还在停止后的盯梢里就先留着回环（不写管道），等盯完再撤。 */
    private void stopOrHoldLocked(ShellAudio a) {
        int uid = a.uid();
        boolean watched = false;
        for (ParkWatch w : parkWatches.values()) watched |= w.uid == uid;
        if (!watched) {
            a.stop();
            return;
        }
        a.detach();
        ShellAudio prev = heldAudio.put(uid, a);
        if (prev != null && prev != a) prev.stop();
        Log.i(TAG, "停止投屏：uid " + uid + " 的回环先留着（这时再出声也不会外放），等确认 App 停稳再撤");
    }

    /** 持 lock：撤掉停止时留着的 uid 回环。 */
    private void releaseHeldLocked(int uid, String why) {
        ShellAudio h = heldAudio.remove(uid);
        if (h == null) return;
        Log.i(TAG, "撤掉停止时留着的 uid " + uid + " 回环：" + why);
        h.stop();
    }

    /** 收当前会话（旧接口，没有会话号）。镜投自己已改用 {@link #closeSession(int)}。 */
    @Override
    public void endSession() {
        synchronized (lock) {
            closeSessionLocked(sessions.current(), "endSession");
        }
    }

    /** 镜投助手：这次投屏收尾，回调清掉，进程留着（常驻）。会话号不是当前的（旧会话迟到的收尾）不动（集成检视 A5）。 */
    @Override
    public void closeSession(int session) {
        synchronized (lock) {
            closeSessionLocked(session, "closeSession");
        }
    }

    private void closeSessionLocked(int session, String why) {
        if (!sessions.close(session)) {
            Log.i(TAG, "收到 " + why + "（会话 " + session + "），当前是会话 " + sessions.current() + "，不动");
            return;
        }
        Log.i(TAG, "收到 " + why + "（会话 " + session + "），收尾后留着");
        cleanupLocked();
        unlinkClientLocked();
        callback = null;
        lastApp = null;
    }

    @Override
    public int pid() {
        return android.os.Process.myPid();
    }

    private ShellOps ops() {
        synchronized (lock) {
            if (ops == null) ops = new ShellOps(ShellOps.PROCESS, appPackage);
            return ops;
        }
    }

    // IMPL-SPEC §12.10.13 #25：只开放写死的几个动作（检视 M1），包名只能是镜投自己，不经过 sh

    @Override
    public boolean setSecureSettingsGrant(boolean grant) {
        try {
            boolean ok = ops().setSecureSettingsGrant(grant);
            Log.i(TAG, (grant ? "授予" : "收回") + " WRITE_SECURE_SETTINGS：" + (ok ? "成功" : "失败"));
            return ok;
        } catch (IOException | InterruptedException | RuntimeException e) {
            Log.w(TAG, "pm grant/revoke 出错", e);
            return false;
        }
    }

    @Override
    public int grantSecureSettings(boolean grant) {
        try {
            int r = ops().grantSecureSettings(grant);
            Log.i(TAG, (grant ? "授予" : "收回") + " WRITE_SECURE_SETTINGS：" + r);
            return r;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ShellOps.GRANT_FAILED;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "pm grant/revoke 出错", e);
            return ShellOps.GRANT_FAILED;
        }
    }

    @Override
    public boolean unpairAdbDevice(String fingerprint) {
        try {
            if (fingerprint == null || !fingerprint.matches("[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){15}")) return false;
            AdbManagerBridge m = adbManager();
            java.util.Map<String, String> before = m.pairedDevices();
            // 读不到系统列表，或列表里没有这条指纹，就不调用删除。
            if (before == null || !before.containsKey(fingerprint.toUpperCase(java.util.Locale.US))) return false;
            boolean ok = m.unpair(fingerprint.toUpperCase(java.util.Locale.US));
            Log.i(TAG, "移除一条配对记录：" + (ok ? "成功" : "失败"));
            return ok;
        } catch (RuntimeException e) {
            Log.w(TAG, "移除配对记录失败", e);
            return false;
        }
    }

    @Override
    public String getAdbPairedDevices() {
        try {
            java.util.Map<String, String> devices = adbManager().pairedDevices();
            if (devices == null) return null;
            StringBuilder out = new StringBuilder();
            for (java.util.Map.Entry<String, String> e : devices.entrySet()) {
                out.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
            return out.toString();
        } catch (RuntimeException e) {
            Log.w(TAG, "读取配对记录失败", e);
            throw new IllegalStateException("读取配对记录失败", e);
        }
    }

    private AdbManagerBridge adbManager() {
        synchronized (lock) {
            if (adbManager == null) adbManager = AdbManagerBridge.open();
            return adbManager;
        }
    }

    @Override
    public boolean setIdleWhitelist(boolean add) {
        try {
            boolean ok = ops().setIdleWhitelist(add);
            Log.i(TAG, (add ? "加入" : "移出") + "电池优化白名单：" + (ok ? "成功" : "失败"));
            return ok;
        } catch (IOException | InterruptedException | RuntimeException e) {
            Log.w(TAG, "deviceidle whitelist 出错", e);
            return false;
        }
    }

    @Override
    public String getConnectionTimeout() {
        try {
            return ops().getConnectionTimeout();
        } catch (IOException | InterruptedException | RuntimeException e) {
            throw new IllegalStateException("读授权超时失败：" + e.getMessage());
        }
    }

    @Override
    public boolean putConnectionTimeout(String value) {
        try {
            boolean ok = ops().putConnectionTimeout(value);
            Log.i(TAG, "授权超时写成 " + (value == null ? "系统默认" : value) + "：" + (ok ? "成功" : "失败"));
            return ok;
        } catch (IOException | InterruptedException | RuntimeException e) {
            Log.w(TAG, "写授权超时出错", e);
            return false;
        }
    }

    @Override
    public boolean setWirelessDebugging(boolean on) {
        try {
            boolean ok = ops().setWirelessDebugging(on);
            Log.i(TAG, (on ? "打开" : "关掉") + "无线调试：" + (ok ? "成功" : "失败"));
            return ok;
        } catch (IOException | InterruptedException | RuntimeException e) {
            Log.w(TAG, "写无线调试开关出错", e);
            return false;
        }
    }

    @Override
    public int setOwnAccessibility(boolean on) {
        try {
            int r = ops().setOwnAccessibility(on);
            Log.i(TAG, (on ? "打开" : "关掉") + "镜投的无障碍：" + r);
            return r;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ShellOps.A11Y_FAILED;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "写无障碍列表出错", e);
            return ShellOps.A11Y_FAILED;
        }
    }

    private static void closeQuietly(ParcelFileDescriptor fd) {
        try {
            if (fd != null) fd.close();
        } catch (IOException ignored) {
        }
    }
}
