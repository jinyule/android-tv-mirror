package com.jinyule.mirror.sender.vd;

import android.content.Context;
import android.graphics.Matrix;
import android.os.Build;
import android.os.Handler;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * {@link VirtualDisplaySource} 的 Shizuku 实现：命令经 {@link IVdService} 交给 shell 进程，PCM 从管道读回。
 */
public final class ShizukuDisplaySource implements VirtualDisplaySource {
    private static final String TAG = "镜投.虚拟屏";

    private final Context context;
    private final Handler handler;
    private final ShizukuClient client;
    private final VdStateMachine sm = new VdStateMachine();
    private final Object lock = new Object();

    private volatile Listener listener;
    private VdServiceBinding connector;
    private volatile IVdService service;

    private volatile int displayId = -1;
    private int surfaceW, surfaceH;
    private volatile TouchMapper mapper;
    private boolean appStarted;
    private String appPackage;
    private volatile boolean appOnPhone;

    private boolean audioOn;
    private volatile int audioGeneration;
    private Thread audioThread;
    private volatile ParcelFileDescriptor audioRead;

    private final IVdCallback.Stub callback = new IVdCallback.Stub() {
        @Override
        public void onDisplayChanged(int id, int w, int h, int rotation, int dpi, boolean on) {
            synchronized (lock) {
                if (id != displayId || surfaceW <= 0) return;
                mapper = new TouchMapper(surfaceW, surfaceH, w, h);
            }
            Log.i(TAG, "虚拟屏 " + id + " 逻辑尺寸 " + w + "x" + h + " 旋转 " + rotation * 90 + "° " + dpi + "dpi");
            Listener l = listener;
            if (l != null) handler.post(() -> {
                l.onDisplayChanged(id, w, h, rotation, dpi);
                l.onDisplayPowerChanged(on);
            });
        }

        @Override
        public void onAppChanged(String pkg, int location, int playback) {
            Listener l = listener;
            if (l != null && location >= 0 && location < VdAppState.Location.values().length) {
                VdAppState.Location at = VdAppState.Location.values()[location];
                handler.post(() -> {
                    synchronized (lock) {
                        if (!pkg.equals(appPackage)) return;
                        appOnPhone = at == VdAppState.Location.PHONE;
                    }
                    l.onAppChanged(pkg, at, VdAppState.Playback.fromAndroidState(playback));
                });
            }
        }

        @Override
        public void onAudioStopped(int generation, int code, String message) {
            if (generation != audioGeneration) return;
            Log.w(TAG, "shell 侧音频停止：" + message);
            Listener l = listener;
            if (l != null) handler.post(() -> {
                if (generation == audioGeneration) l.onAudioStopped(VdError.fromCode(code), message);
            });
        }
    };

    /** @param handler Listener 回调所在线程（一般是主线程） */
    public ShizukuDisplaySource(Context context, Handler handler) {
        this.context = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        this.handler = handler;
        this.client = ShizukuClient.get(this.context);
    }

    @Override
    public void start(Listener l) {
        synchronized (lock) {
            listener = l;
            if (!sm.on(VdStateMachine.Event.CONNECT)) {
                Log.w(TAG, "start() 时状态是 " + sm.state() + "，忽略");
                return;
            }
        }
        notifyState();
        ShizukuStatus st = client.status();
        // §12.10.2 选路：镜投助手就绪 → 用它；Shizuku 就绪 → 用它；12+ 已配对 → 准备镜投助手；都不行按原规则报错
        VdServiceBinding c = com.jinyule.mirror.sender.vd.builtin.VdHelperBinding.choose(context, st.ready());
        if (c == null && !st.ready()) {
            fail(st == ShizukuStatus.NEED_PERMISSION || st == ShizukuStatus.PERMISSION_DENIED
                    ? VdError.NO_PERMISSION : VdError.SHIZUKU_NOT_RUNNING, st.hint);
            return;
        }
        if (c == null) c = new VdServiceConnector(context, client, handler);
        VdServiceBinding binding = c;
        synchronized (lock) {
            connector = c;
        }
        try {
            binding.bind(new VdServiceConnector.Callback() {
                @Override
                public void onServiceConnected(IVdService s) {
                    onConnected(binding, s);
                }

                @Override
                public void onServiceDisconnected(VdError why) {
                    onDisconnected(binding, why);
                }
            }, callback);
        } catch (VdError.VdException e) {
            fail(e.error, e.getMessage());
        }
    }

    private void onConnected(VdServiceBinding c, IVdService s) {
        synchronized (lock) {
            if (c != connector) return;
            service = s;
            if (!sm.on(VdStateMachine.Event.SERVICE_CONNECTED)) return;
        }
        notifyState();
    }

    private void onDisconnected(VdServiceBinding c, VdError why) {
        synchronized (lock) {
            if (c != connector) return;
            service = null;
            displayId = -1;
            mapper = null;
            appStarted = false;
            closeAudioReaderLocked();
            audioOn = false;
            audioGeneration++;
        }
        fail(why, why.message);
    }

    @Override
    public boolean unconfirmedLoss() {
        VdServiceBinding c;
        synchronized (lock) {
            c = connector;
        }
        return c != null && c.unconfirmedLoss();
    }

    @Override
    public void resetService() {
        VdServiceBinding previous;
        synchronized (lock) {
            previous = connector;
            connector = null;
            service = null;
            displayId = -1;
            mapper = null;
            appStarted = false;
            audioOn = false;
            closeAudioReaderLocked();
            sm.on(VdStateMachine.Event.FAILURE, VdError.SERVICE_DIED);
        }
        if (previous != null) previous.unbind();
    }

    @Override
    public void parkApp(String pkg) throws VdError.VdException {
        synchronized (lock) {
            try {
                requireService().parkApp(pkg);
            } catch (RemoteException | RuntimeException e) {
                throw wrap(e, "将旧任务移到主屏后台");
            }
        }
    }

    @Override
    public void moveToDisplay(String pkg) throws VdError.VdException {
        synchronized (lock) {
            try {
                requireService().moveToDisplay(pkg);
                appOnPhone = false;
            } catch (RemoteException | RuntimeException e) {
                throw wrap(e, "放回虚拟屏");
            }
        }
    }

    private void fail(VdError e, String detail) {
        Log.w(TAG, "虚拟屏源失败：" + e + " " + detail);
        synchronized (lock) {
            if (!sm.on(VdStateMachine.Event.FAILURE, e)) return;
        }
        notifyState();
    }

    private void notifyState() {
        Listener l = listener;
        if (l == null) return;
        VdStateMachine.State s;
        VdError err;
        synchronized (lock) {
            s = sm.state();
            err = s == VdStateMachine.State.FAILED ? sm.lastError() : null;
        }
        handler.post(() -> l.onStateChanged(s, err));
    }

    @Override
    public VdStateMachine.State state() {
        synchronized (lock) {
            return sm.state();
        }
    }

    private IVdService requireService() throws VdError.VdException {
        IVdService s = service;
        if (s == null || !sm.serviceUsable()) throw new VdError.VdException(VdError.SERVICE_DIED, "服务未连接");
        return s;
    }

    private static VdError.VdException wrap(Exception e, String what) {
        return new VdError.VdException(VdError.classify(e), what + "：" + VdError.detailOf(e.getMessage()), e);
    }

    @Override
    public int bindSurface(Surface surface, int width, int height, int dpi) throws VdError.VdException {
        boolean created = false;
        synchronized (lock) {
            IVdService s = requireService();
            try {
                if (!sm.hasDisplay()) {
                    if (surface == null) throw new VdError.VdException(VdError.NO_DISPLAY, "建屏时 Surface 为空");
                    int flags = VdParams.flagsFor(Build.VERSION.SDK_INT);
                    displayId = s.createDisplay(surface, width, height, dpi, flags);
                    Log.i(TAG, "虚拟屏已建立 id " + displayId + " " + width + "x" + height + "/" + dpi + " "
                            + VdParams.flagsText(flags));
                    sm.on(VdStateMachine.Event.DISPLAY_CREATED);
                    created = true;
                } else {
                    s.setSurface(surface, width, height, dpi);
                }
            } catch (RemoteException | RuntimeException e) {
                throw wrap(e, "绑定 Surface");
            }
            if (surface != null) {
                surfaceW = width;
                surfaceH = height;
                // 逻辑尺寸先按 Surface 尺寸（横屏），App 转屏后由 onDisplayChanged 更新
                TouchMapper m = mapper;
                mapper = m != null && m.surfaceW == width && m.surfaceH == height ? m
                        : new TouchMapper(width, height, width, height);
            }
        }
        if (created) notifyState();
        return displayId;
    }

    @Override
    public boolean setPreviewSurface(Surface surface, int width, int height) {
        try {
            return requireService().setPreviewSurface(surface, width, height);
        } catch (VdError.VdException | RemoteException | RuntimeException e) {
            Log.w(TAG, "设置预览失败", e);
            return false;
        }
    }

    @Override
    public String launchApp(String packageName, boolean reuseExisting) throws VdError.VdException {
        String comp;
        synchronized (lock) {
            IVdService s = requireService();
            if (!sm.hasDisplay()) throw new VdError.VdException(VdError.NO_DISPLAY, null);
            try {
                comp = s.startApp(packageName, reuseExisting);
            } catch (RemoteException | RuntimeException e) {
                throw wrap(e, "启动 " + packageName);
            }
            appStarted = true;
            appPackage = packageName;
            appOnPhone = false;
            sm.on(VdStateMachine.Event.APP_STARTED);
        }
        Log.i(TAG, "已在虚拟屏上启动 " + comp);
        notifyState();
        return comp;
    }

    @Override
    public void startAudio(String packageName, PcmSink sink) throws VdError.VdException {
        synchronized (lock) {
            IVdService s = requireService();
            if (audioOn) throw new IllegalStateException("音频已在采集");
            ParcelFileDescriptor[] pipe = null;
            try {
                int uid = s.resolveUid(packageName);
                pipe = ParcelFileDescriptor.createPipe();
                try {
                    s.startAudioCapture(uid, pipe[1], ++audioGeneration);
                } finally {
                    closeQuietly(pipe[1]);
                }
                Log.i(TAG, "开始只采集 " + packageName + "（uid " + uid + "）的声音");
            } catch (RemoteException | RuntimeException | IOException e) {
                if (pipe != null) closeQuietly(pipe[0]);
                throw wrap(e, "音频采集");
            }
            audioOn = true;
            audioRead = pipe[0];
            ParcelFileDescriptor rd = pipe[0];
            Thread t = new Thread(() -> readAudio(rd, sink), "镜投-虚拟屏音频");
            t.setPriority(Thread.MAX_PRIORITY);
            audioThread = t;
            t.start();
        }
    }

    private void readAudio(ParcelFileDescriptor fd, PcmSink sink) {
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
            PcmFraming.Frame f;
            while ((f = PcmFraming.read(in)) != null) sink.onPcm(f.pcm, f.ptsUs);
            Log.i(TAG, "音频管道正常结束");
        } catch (IOException e) {
            // 本端主动关掉读端（stopAudio / 服务断开）时 audioRead 已被换掉，属于预期内
            if (audioRead == fd) {
                Log.w(TAG, "音频管道中断", e);
                Listener l = listener;
                if (l != null) handler.post(() -> {
                    if (audioRead == fd) l.onAudioStopped(VdError.AUDIO_PIPE_BROKEN, e.getMessage());
                });
            }
        }
    }

    @Override
    public void stopAudio() {
        synchronized (lock) {
            stopAudioLocked();
        }
    }

    private void stopAudioLocked() {
        audioGeneration++;
        IVdService s = service;
        if (audioOn && s != null) {
            try {
                s.stopAudioCapture();
            } catch (RemoteException | RuntimeException e) {
                Log.w(TAG, "stopAudioCapture 失败", e);
            }
        }
        audioOn = false;
        closeAudioReaderLocked();
    }

    private void closeAudioReaderLocked() {
        ParcelFileDescriptor r = audioRead;
        audioRead = null;
        // 关掉读端会让读线程的 read 抛异常退出（标记为预期内）
        closeQuietly(r);
        Thread t = audioThread;
        audioThread = null;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean injectTouch(MotionEvent e) {
        int id = displayId;
        TouchMapper m = mapper;
        IVdService s = service;
        if (id < 0 || m == null || s == null) return false;
        int idx = e.getActionIndex();
        int action = e.getActionMasked();
        if ((action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)
                && m.map(e.getX(idx), e.getY(idx)) == null) {
            return false;
        }
        MotionEvent t = MotionEvent.obtain(e);
        try {
            Matrix mx = new Matrix();
            mx.setTranslate(-m.left, -m.top);
            mx.postScale((float) m.logicalW / m.rectW, (float) m.logicalH / m.rectH);
            t.transform(mx);
            s.injectMotion(t, id);
            return true;
        } catch (RemoteException | RuntimeException ex) {
            Log.w(TAG, "注入触控失败", ex);
            return false;
        } finally {
            t.recycle();
        }
    }

    @Override
    public boolean injectKey(KeyEvent e) {
        IVdService s = service;
        if (s == null) return false;
        try {
            return s.injectKey(e);
        } catch (RemoteException | RuntimeException ex) {
            Log.w(TAG, "注入按键失败", ex);
            return false;
        }
    }

    @Override
    public boolean canReceiveKeys() {
        IVdService s = service;
        return s != null && sm.hasDisplay() && s.asBinder().pingBinder();
    }

    private boolean tapKey(IVdService s, int keyCode) {
        long now = SystemClock.uptimeMillis();
        try {
            boolean a = s.injectKey(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
            boolean b = s.injectKey(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
            return a && b;
        } catch (RemoteException | RuntimeException e) {
            Log.w(TAG, "注入按键 " + keyCode + " 失败", e);
            return false;
        }
    }

    @Override
    public TouchMapper touchMapper() {
        return mapper;
    }

    @Override
    public void stop(boolean moveToPhone) {
        synchronized (lock) {
            IVdService s = service;
            boolean has = sm.hasDisplay();
            if (s == null || !has && !audioOn) return;
            sm.on(VdStateMachine.Event.STOP);
            List<StopPlan.Step> plan = StopPlan.plan(moveToPhone, has, audioOn, appStarted, appOnPhone);
            Log.i(TAG, "结束虚拟屏（" + (moveToPhone ? "移回手机" : "退到手机后台") + "）：" + plan);
            for (StopPlan.Step step : plan) {
                try {
                    switch (step) {
                        case PAUSE_MEDIA:
                            tapKey(s, KeyEvent.KEYCODE_MEDIA_PAUSE);
                            break;
                        case SETTLE:
                            SystemClock.sleep(StopPlan.SETTLE_MS);
                            break;
                        case MOVE_TO_PHONE:
                            Log.i(TAG, "移回主屏的任务数：" + s.moveAppsToMainDisplay());
                            break;
                        case PARK_ON_PHONE:
                            Log.i(TAG, "退到手机后台的任务数：" + s.moveAppsToMainBackground());
                            break;
                        case STOP_AUDIO:
                            stopAudioLocked();
                            break;
                        case RELEASE_DISPLAY:
                            s.releaseDisplay();
                            break;
                    }
                } catch (RemoteException | RuntimeException e) {
                    // 一步失败不影响后面的步骤（尤其是最后撤销音频策略）
                    if (step == StopPlan.Step.MOVE_TO_PHONE || step == StopPlan.Step.PARK_ON_PHONE) {
                        String state;
                        try {
                            state = s.status();
                        } catch (RemoteException | RuntimeException ignored) {
                            state = "状态读取失败";
                        }
                        Log.w(TAG, "结束步骤 " + step + " 失败，当前状态：" + state, e);
                    } else {
                        Log.w(TAG, "结束步骤 " + step + " 失败", e);
                    }
                }
            }
            displayId = -1;
            mapper = null;
            appStarted = false;
            appPackage = null;
            sm.on(VdStateMachine.Event.STOPPED);
        }
        notifyState();
    }

    @Override
    public void close() {
        stop(false);
        VdServiceBinding c;
        synchronized (lock) {
            c = connector;
            connector = null;
            service = null;
            closeAudioReaderLocked();
            sm.on(VdStateMachine.Event.CLOSE);
        }
        if (c != null) c.unbind();
        notifyState();
    }

    @Override
    public String describe() {
        StringBuilder sb = new StringBuilder();
        synchronized (lock) {
            sb.append("状态 ").append(sm.state());
            if (sm.state() == VdStateMachine.State.FAILED) sb.append("（").append(sm.lastError()).append("）");
            sb.append("，虚拟屏 ").append(displayId).append("，应用 ").append(appPackage).append("，音频 ").append(audioOn ? "开" : "关");
            TouchMapper m = mapper;
            if (m != null) sb.append("，逻辑尺寸 ").append(m.logicalW).append('x').append(m.logicalH);
        }
        IVdService s = service;
        if (s != null) {
            try {
                sb.append('\n').append(s.status());
            } catch (RemoteException | RuntimeException e) {
                sb.append("\n（服务状态查询失败：").append(e.getMessage()).append('）');
            }
        }
        return sb.toString();
    }

    private static void closeQuietly(ParcelFileDescriptor fd) {
        if (fd == null) return;
        try {
            fd.close();
        } catch (IOException ignored) {
        }
    }
}
