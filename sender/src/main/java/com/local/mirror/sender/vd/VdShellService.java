package com.local.mirror.sender.vd;

import android.content.Context;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.IOException;

/**
 * Shizuku UserService：由 Shizuku 用 app_process 以 shell 身份（uid 2000）在单独进程里构造（需要
 * {@code (Context)} 构造函数，Context 是本 App 的包 Context）。只在这个进程里运行，App 进程不要直接 new。
 *
 * <p>所有命令在 {@link #lock} 内串行执行；内部错误转成消息带错误码的 IllegalStateException（{@link VdError#encode}）。
 */
public final class VdShellService extends IVdService.Stub {
    private static final String TAG = "镜投.虚拟屏服务";
    /** 接口版本：IVdService 有不兼容改动时加一。 */
    public static final int VERSION = 2;

    private final Object lock = new Object();
    private final Handler main;
    private final ShellEnv env;
    private final ShellActivities activities;
    private ShellDisplay display;
    private ShellInput input;
    private ShellAudio audio;
    private volatile IVdCallback callback;
    private IBinder shizukuServer;
    private final IBinder.DeathRecipient shizukuDeath = () -> {
        Log.w(TAG, "Shizuku 服务端退出，结束虚拟屏");
        destroy();
    };
    private String lastApp;
    private int audioUid = -1;

    public VdShellService(Context context) {
        Looper l = Looper.getMainLooper();
        main = new Handler(l != null ? l : Looper.myLooper());
        env = new ShellEnv(context);
        activities = new ShellActivities(env.context);
        Log.i(TAG, "虚拟屏服务启动，uid " + android.os.Process.myUid() + " pid " + android.os.Process.myPid());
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
                display = new ShellDisplay(env.context, main, (id, w, h, rot, dpi) -> {
                    IVdCallback cb = callback;
                    if (cb == null) return;
                    try {
                        cb.onDisplayChanged(id, w, h, rot, dpi);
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
        if (input == null) {
            try {
                input = new ShellInput(env.context);
            } catch (ReflectiveOperationException | RuntimeException e) {
                throw new VdError.VdException(VdError.HIDDEN_API, "InputManager.injectInputEvent", e);
            }
        }
        return input;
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
            if (server != shizukuServer) {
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
            callback = cb;
        }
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
    public String startApp(String packageName) {
        synchronized (lock) {
            try {
                int id = display().requireVd().getDisplay().getDisplayId();
                String comp = activities.startApp(packageName, id);
                lastApp = comp;
                return comp;
            } catch (VdError.VdException e) {
                throw toRemote(e);
            } catch (RuntimeException e) {
                throw toRemote(VdError.START_APP_FAILED, e);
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
    public void startAudioCapture(int uid, ParcelFileDescriptor sink) {
        synchronized (lock) {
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
                throw toRemote(VdError.AUDIO_PIPE_BROKEN, e);
            }
            ShellAudio a = new ShellAudio(env.context, uid, own, this::onAudioStopped);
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

    private void onAudioStopped(VdError err, String detail) {
        synchronized (lock) {
            ShellAudio a = audio;
            audio = null;
            audioUid = -1;
            if (a != null) a.stop();
        }
        IVdCallback cb = callback;
        if (cb != null) {
            try {
                cb.onAudioStopped(err.code, detail);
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
            if (a != null) a.stop();
        }
    }

    @Override
    public boolean injectMotion(MotionEvent event) {
        try {
            int id;
            synchronized (lock) {
                id = display == null ? -1 : display.displayId();
            }
            return id >= 0 && input().injectMotion(event, id);
        } catch (VdError.VdException e) {
            throw toRemote(e);
        }
    }

    @Override
    public boolean injectKey(KeyEvent event) {
        try {
            int id;
            synchronized (lock) {
                id = display == null ? -1 : display.displayId();
            }
            return id >= 0 && input().injectKey(event, id);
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
            return sb.toString();
        }
    }

    @Override
    public void destroy() {
        Log.i(TAG, "收到 destroy，收尾后退出");
        try {
            synchronized (lock) {
                // Shizuku 退出时 UserService 仍然存活，先暂停并释放虚拟屏，再撤销回环。
                int id = display != null ? display.displayId() : -1;
                if (id >= 0 && audio != null) {
                    long now = SystemClock.uptimeMillis();
                    try {
                        ShellInput keys = input();
                        keys.injectKey(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0), id);
                        keys.injectKey(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0), id);
                    } catch (VdError.VdException e) {
                        Log.w(TAG, "退出时暂停播放失败", e);
                    }
                    SystemClock.sleep(StopPlan.SETTLE_MS);
                }
                if (display != null) display.release();
                if (audio != null) {
                    SystemClock.sleep(StopPlan.SETTLE_MS);
                    audio.stop();
                    audio = null;
                }
            }
        } finally {
            System.exit(0);
        }
    }

    private static void closeQuietly(ParcelFileDescriptor fd) {
        try {
            if (fd != null) fd.close();
        } catch (IOException ignored) {
        }
    }
}
