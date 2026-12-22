package com.jinyule.mirror.sender;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import com.jinyule.mirror.sender.vd.ShizukuDisplaySource;
import com.jinyule.mirror.sender.vd.TouchMapper;
import com.jinyule.mirror.sender.vd.VdAppState.Location;
import com.jinyule.mirror.sender.vd.VdAppState.Playback;
import com.jinyule.mirror.sender.vd.VdError;
import com.jinyule.mirror.sender.vd.VdParams;
import com.jinyule.mirror.sender.vd.VdServiceConnector;
import com.jinyule.mirror.sender.vd.VdStateMachine.State;
import com.jinyule.mirror.sender.vd.VirtualDisplaySource;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 一个会话拥有一个后端。连接只替换视频和 PCM 的 sink。 */
final class VdCaptureSources implements CaptureSources, MirrorSession.VdSource, VirtualDisplaySource.Listener {
    private static final String TAG = "镜投.单独投";
    private final Context context;
    private final HandlerThread thread = new HandlerThread("镜投-虚拟屏控制");
    private final Handler handler;
    private final VirtualDisplaySource source;
    private final Object operations = new Object();
    private final CountDownLatch initialReady = new CountDownLatch(1);
    private final AudioCapture audio;
    private final boolean withAudio;

    private MirrorSession session;
    private volatile VdUi.App app;
    private volatile Location location = Location.UNKNOWN;
    private volatile Playback playback = Playback.UNKNOWN;
    private volatile boolean closed;
    private volatile boolean audioFailed;
    private volatile boolean protectedFrame;
    private volatile boolean previewFailed;
    private volatile boolean hint = true;
    private volatile boolean recovering;
    /**
     * 检视 M3 / V27：App 被用户在手机上打开后撤掉了 UID 回环策略（声音回到手机）。「放回电视」「重新打开」
     * 先重新注册再移任务。只在控制线程（operations 锁内）读写。
     */
    private boolean audioReleasedForPhone;
    private final RebindBudget rebinds = new RebindBudget();
    private boolean portrait;
    private volatile long blackSinceNs;
    private Surface encoderInput;
    private Surface preview;
    private Object previewOwner;
    private int previewW, previewH;
    private VdParams params;

    VdCaptureSources(Context context, String pkg, String label, boolean withAudio) {
        this(context, pkg, label, withAudio, h -> new ShizukuDisplaySource(context, h));
    }

    /** 单测用：换掉虚拟屏来源。 */
    VdCaptureSources(Context context, String pkg, String label, boolean withAudio,
                     java.util.function.Function<Handler, VirtualDisplaySource> sourceFactory) {
        this.withAudio = withAudio;
        audio = new AudioCapture();
        this.context = context.getApplicationContext();
        app = new VdUi.App(pkg, label);
        thread.start();
        handler = new Handler(thread.getLooper());
        source = sourceFactory.apply(handler);
    }

    /** 界面拿当前会话的单独投来源（整屏会话、没有会话时为 null）。 */
    static VdCaptureSources of(MirrorSession session) {
        MirrorSession.VdSource vd = session == null ? null : session.vd();
        return vd instanceof VdCaptureSources ? (VdCaptureSources) vd : null;
    }

    @Override public void start(MirrorSession session) {
        this.session = session;
        handler.post(() -> {
            if (!closed) source.start(this);
        });
    }

    @Override public void setListener(Listener listener) {}
    @Override public boolean hasAudioPermission() { return true; }
    @Override public AudioSlot.Capture createAudio() { return withAudio ? audio : null; }

    @Override public void configure(int width, int height) {
        DisplayMetrics dm = context.getResources().getDisplayMetrics();
        params = VdParams.forTv(width, height, dm.widthPixels, dm.heightPixels, dm.densityDpi, Build.VERSION.SDK_INT);
    }

    @Override
    public FrameSource createFrameSource() {
        return new FrameSource() {
            @Override public void start(Listener listener) {}
            @Override public boolean refresh() { return false; }
            @Override public int width() { return params.width; }
            @Override public int height() { return params.height; }
            @Override public int rotationDeg() { return 0; }
            @Override public boolean fixedSurfaceSize() { return true; }
            @Override public float[] constrainCrop(float[] detected) {
                TouchMapper mapper = source.touchMapper();
                // 系统补出的竖屏两侧黑边是虚拟屏的一部分，电视和手机采用同一 16:9 画面。
                return mapper != null && mapper.logicalH > mapper.logicalW ? BlackBarDetector.FULL : detected;
            }
            @Override public void onBlackSample(boolean black, long nowNs) {
                VdCaptureSources.this.onBlackSample(black, nowNs);
            }
            @Override
            public int bind(Surface surface, int width, int height, int dpi) {
                try {
                    initialReady.await(2 * VdServiceConnector.BIND_TIMEOUT_MS + 1000, TimeUnit.MILLISECONDS);
                    synchronized (operations) {
                        if (closed) return -1;
                        encoderInput = surface;
                        if (recovering) return -1; // READY 回调会重新绑定保存的 Surface
                        return bindAndLaunch();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                } catch (VdError.VdException e) {
                    handler.post(() -> handleFailure(e.error));
                    return -1;
                }
            }
            @Override public void stop() {}
            @Override public void release() {
                synchronized (operations) {
                    encoderInput = null;
                    if (!closed && source.touchMapper() != null) {
                        try {
                            source.bindSurface(null, params.width, params.height, params.dpi);
                        } catch (VdError.VdException e) {
                            Log.w(TAG, "解绑编码 Surface", e);
                        }
                    }
                }
            }
        };
    }

    private int bindAndLaunch() throws VdError.VdException {
        return bindAndLaunch(false);
    }

    /**
     * 开始投屏和 UserService 重绑后恢复都走这里。App 已有任务（上次停止投屏时退到了手机后台、或重绑时落到了主屏）
     * 就把同一个任务移到虚拟屏，不重新启动，接着原来的页面（用户 12-20 反馈）；没有任务才启动。
     *
     * @param recovering UserService 重绑后恢复（只影响日志）
     */
    private int bindAndLaunch(boolean recovering) throws VdError.VdException {
        int id = source.bindSurface(encoderInput, params.width, params.height, params.dpi);
        audioReleasedForPhone = false;
        startAudio(app.pkg);
        try {
            if (recovering) Log.i(TAG, "重绑后恢复 " + app.pkg + "，已有任务就移回来");
            source.launchApp(app.pkg, true);
            VdUi.rememberApp(context, app.pkg);
            location = Location.UNKNOWN;
        } catch (VdError.VdException e) {
            if (e.error == VdError.SERVICE_DIED) throw e;
            Log.w(TAG, "启动 App 失败", e);
            location = Location.EXITED;
        }
        bindPreview();
        session.captureChanged();
        return id;
    }

    private void startAudio(String pkg) {
        if (!withAudio || audioFailed) return;
        try {
            source.startAudio(pkg, audio::deliver);
        } catch (VdError.VdException | RuntimeException e) {
            if (VdError.classify(e) != VdError.SERVICE_DIED) audioFailed(e.getMessage());
        }
    }

    private final class AudioCapture implements AudioSlot.Capture {
        private volatile AudioPipeline.Sink sink;
        @Override public void setSink(AudioPipeline.Sink sink) { this.sink = sink; }
        @Override public void start() {} // 绑定虚拟屏时在启动 App 之前真正注册策略。
        @Override public void stop() {} // VirtualDisplaySource.stop 负责整个 StopPlan。
        void deliver(byte[] pcm, long ptsUs) {
            AudioPipeline.Sink target = sink;
            if (target != null) target.onAudio(pcm, ptsUs);
        }
    }

    private void audioFailed(String detail) {
        if (closed || recovering || audioFailed) return;
        Log.w(TAG, "这次只投画面：" + detail);
        audioFailed = true;
        session.onVdAudioStopped();
    }

    @Override
    public void onStateChanged(State state, VdError error) {
        if (closed) return;
        if (state == State.FAILED) {
            handleFailure(error);
        } else if (state == State.READY) {
            synchronized (operations) {
                if (closed) return;
                recovering = false;
                initialReady.countDown();
                if (encoderInput != null) {
                    try {
                        bindAndLaunch(true);
                        session.onVdRecovered();
                    } catch (VdError.VdException e) {
                        handleFailure(e.error);
                    }
                }
            }
        }
    }

    /**
     * 检视 m7 定论：UserService 断开后自动重绑，同一会话 60 秒内最多 1 次、整个会话最多 3 次；超出（含重绑本身
     * 又失败）就结束投屏（vd_lost）。OEM 反复清理后台时不会无限循环「重绑 → 在新屏上重开 App」。
     */
    static final class RebindBudget {
        static final long WINDOW_MS = 60_000;
        static final int MAX_PER_SESSION = 3;
        private long lastMs = -1;
        private int used;
        private int rolledBack;

        boolean tryUse(long nowMs) {
            if (used >= MAX_PER_SESSION || lastMs >= 0 && nowMs - lastMs < WINDOW_MS) return false;
            used++;
            lastMs = nowMs;
            return true;
        }

        /**
         * 乐观恢复回滚（DAY2 问题 D）：重绑后先暂用、还没确认的助手又死了，算同一次重绑的继续，不另扣额度；
         * 每次重绑最多回滚一次（连接器那边这一轮之后的尝试已不再乐观，这里再兜一层，不会无限循环）。
         */
        boolean tryRollback() {
            if (rolledBack >= used) return false;
            rolledBack++;
            return true;
        }
    }

    private void handleFailure(VdError error) {
        synchronized (operations) {
            if (closed) return;
            if (error == VdError.SERVICE_DIED && source.unconfirmedLoss() && rebinds.tryRollback()) {
                // 乐观恢复：交接后先接上的助手在确认窗口里又死了，撤掉这次接上，回到等确认好的助手（同一次重绑）
                Log.i(TAG, "重绑后先接上的镜投助手确认前又停了，撤回去等确认好的助手（不另算重绑）");
                recovering = true;
                resetAppState();
                source.resetService();
                source.start(this);
                return;
            }
            if (error.retryable && rebinds.tryUse(android.os.SystemClock.elapsedRealtime())) {
                Log.i(TAG, "后台服务断开（" + error + "），自动重绑");
                recovering = true;
                resetAppState();
                source.resetService();
                source.start(this);
                return;
            }
            session.onVdLost();
            initialReady.countDown();
        }
    }

    @Override public void onAudioStopped(VdError error, String detail) {
        if (source.state() == State.RUNNING || source.state() == State.DISPLAY) audioFailed(detail);
    }
    @Override public void onDisplayChanged(int id, int w, int h, int rotation, int dpi) {
        boolean next = h > w;
        if (portrait != next) {
            portrait = next;
            session.onVdGeometryChanged();
        }
        session.captureChanged();
    }

    @Override public void onDisplayPowerChanged(boolean on) {
        if (!closed && VdUi.lockMayStop(Build.VERSION.SDK_INT)) session.onVdDisplayPowerChanged(on);
    }

    @Override
    public void onAppChanged(String pkg, Location at, Playback playing) {
        synchronized (operations) {
            if (closed || recovering || !app.pkg.equals(pkg) || location == at && playback == playing) return;
            if (at == Location.PHONE && !audioReleasedForPhone) {
                // V27：用户在手机上看它，声音回到手机（协调者定论）
                source.stopAudio();
                audioReleasedForPhone = true;
            } else if (at == Location.DISPLAY && audioReleasedForPhone) {
                startAudio(pkg);
                audioReleasedForPhone = false;
            }
            location = at;
            playback = playing;
        }
        session.captureChanged();
    }

    private void resetAppState() {
        location = Location.UNKNOWN;
        playback = Playback.UNKNOWN;
        protectedFrame = false;
        blackSinceNs = 0;
        hint = true;
    }

    private void onBlackSample(boolean black, long nowNs) {
        if (!black || location != Location.DISPLAY) blackSinceNs = 0;
        else if (blackSinceNs == 0) blackSinceNs = nowNs;
        boolean next = blackSinceNs != 0 && nowNs - blackSinceNs >= 3_000_000_000L;
        if (protectedFrame != next) {
            protectedFrame = next;
            session.captureChanged();
        }
    }

    String describe() { return source.describe(); }

    @Override public VdUi.Live snapshot() {
        return new VdUi.Live(app, source.touchMapper(), location, playback, protectedFrame,
                audioFailed, hint, previewFailed, Build.VERSION.SDK_INT);
    }

    void setPreview(Object owner, Surface surface, int w, int h) {
        handler.post(() -> {
            synchronized (operations) {
                if (closed || surface == null && previewOwner != owner) return;
                previewOwner = surface == null ? null : owner;
                preview = surface;
                previewW = w;
                previewH = h;
                if (source.touchMapper() != null) {
                    bindPreview();
                    session.captureChanged();
                }
            }
        });
    }

    private void bindPreview() {
        Surface surface = preview;
        if (Build.VERSION.SDK_INT < 34 || surface != null && !surface.isValid()) return;
        boolean ok = source.setPreviewSurface(surface, previewW, previewH);
        if (surface != null) previewFailed = !ok;
    }

    boolean touch(MotionEvent event) {
        int action = event.getActionMasked();
        boolean sent = !closed && !recovering && (location != Location.EXITED && location != Location.PHONE
                || action == MotionEvent.ACTION_CANCEL) && source.injectTouch(event);
        if (sent && event.getActionMasked() == MotionEvent.ACTION_DOWN && hint) {
            hint = false;
            session.captureChanged();
        }
        return sent;
    }

    /** 镜投页面里按的：没发出去时在页面里提示。 */
    void key(int key) {
        key(key, text -> session.captureNotice(text, !Copy.VD_SNACK_BUSY.equals(text)));
    }

    /** @param tell 播放 / 暂停没发出去时把原因告诉用户（通知上按的用系统轻提示，第 57 节），可能在后台线程上调用 */
    void key(int key, java.util.function.Consumer<String> tell) {
        boolean playPause = key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        if (!closed && recovering && playPause) tell.accept(Copy.VD_SNACK_BUSY);
        if (closed || recovering || location == Location.EXITED || location == Location.PHONE) return;
        handler.post(() -> {
            long now = android.os.SystemClock.uptimeMillis();
            boolean sent = source.injectKey(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0));
            source.injectKey(new KeyEvent(now, now, KeyEvent.ACTION_UP, key, 0));
            if (!sent && playPause && !closed) {
                tell.accept(recovering || !source.canReceiveKeys() ? Copy.VD_SNACK_BUSY : CopyMediaKey.VD_NO_SESSION);
            }
        });
    }

    void select(VdUi.App next, boolean moveBack) {
        handler.post(() -> {
            synchronized (operations) {
                if (closed) return;
                if (recovering || source.touchMapper() == null) {
                    // 检视 m8 定论：重绑中或还没有虚拟屏时不排队，给轻提示
                    session.captureNotice(Copy.VD_SNACK_BUSY, false);
                    return;
                }
                VdUi.App old = app;
                boolean swap = !next.pkg.equals(old.pkg);
                // 旧 App 在手机上（V27）：parkApp 不暂停它、也不移动它；声音已经回到手机
                boolean oldOnPhone = audioReleasedForPhone;
                boolean returning = !swap && audioReleasedForPhone;
                boolean parked = false;
                try {
                    if (swap) {
                        source.parkApp(old.pkg);
                        parked = true;
                        source.stopAudio();
                        startAudio(next.pkg);
                        audioReleasedForPhone = false;
                    } else if (returning) {
                        // 放回电视 / 重新打开：先重新注册回环，再把任务移回虚拟屏，避免从手机外放
                        startAudio(next.pkg);
                        audioReleasedForPhone = false;
                    }
                    if (moveBack) source.moveToDisplay(next.pkg);
                    else source.launchApp(next.pkg);
                    if (swap) {
                        app = next;
                        VdUi.rememberSelection(context, next.pkg);
                        VdUi.rememberApp(context, next.pkg);
                        session.captureNotice(Copy.f(Copy.VD_SNACK_SWAPPED, next.label), false);
                    }
                    resetAppState();
                    session.captureChanged();
                } catch (VdError.VdException e) {
                    if (e.error == VdError.SERVICE_DIED) return; // 由断开回调处理重绑
                    if (parked) {
                        source.stopAudio();
                        if (oldOnPhone) {
                            audioReleasedForPhone = true;
                        } else {
                            startAudio(old.pkg);
                            try {
                                source.launchApp(old.pkg);
                            } catch (VdError.VdException restore) {
                                Log.w(TAG, "恢复原 App 失败", restore);
                            }
                        }
                    } else if (returning) {
                        source.stopAudio();
                        audioReleasedForPhone = true;
                    }
                    session.captureNotice(Copy.VD_APP_ACTION_FAILED, true);
                }
            }
        });
    }

    @Override public void release() { release(false); }

    @Override public void release(boolean moveToPhone) {
        closed = true;
        initialReady.countDown();
        synchronized (operations) {
            source.stop(moveToPhone);
            source.close();
        }
        thread.quitSafely();
    }
}
