package com.jinyule.mirror.sender.adb;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;

/** 默认关闭的可选前台服务。复用配对通知，部分系统仍会冻结，配对主流程不依赖它。 */
public final class AdbPairingKeepAlive extends Service {
    private static final String TAG = "镜投.配对";
    static final String PREFS = "adb_pairing";
    public static final String MODE_KEY = "keepalive_mode";
    public static final String MODE_OFF = "off";
    public static final String MODE_AUTO = "auto";
    public static final String MODE_CONNECTED = "connected";

    /** 短时服务在系统限制前自行停止，保留通知，不续开。 */
    static final long SHORT_SELF_STOP_MS = 150_000L;

    private static volatile boolean running;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable selfStop = () -> {
        AdbLog.i(TAG, "防冻结前台服务（短时）快到点，自己停掉，不续开");
        stopSelfKeepingNotice();
    };

    private static String normalized(String mode) {
        return MODE_AUTO.equals(mode) || MODE_CONNECTED.equals(mode) ? mode : MODE_OFF;
    }

    public static String mode(Context context) {
        return normalized(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(MODE_KEY, MODE_OFF));
    }

    public static void setMode(Context context, String mode) {
        String m = normalized(mode);
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(MODE_KEY, m).apply();
        AdbLog.i(TAG, "防冻结前台服务：" + m);
    }

    public static boolean running() { return running; }

    @SuppressLint("InlinedApi") // 常量在编译时内联，已按 sdk 分支
    static int typeFor(String mode, int sdk) {
        if (MODE_AUTO.equals(mode) && sdk >= 34) return ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE;
        return MODE_OFF.equals(normalized(mode)) ? 0 : ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
    }

    static void start(Context context) {
        String m = mode(context);
        if (MODE_OFF.equals(m)) return;
        try {
            context.startForegroundService(new Intent(context, AdbPairingKeepAlive.class));
            AdbLog.i(TAG, "防冻结前台服务：请求开启（" + m + "）");
        } catch (RuntimeException e) {
            // 后台起不来（ForegroundServiceStartNotAllowedException 等）：只记日志，主路径不受影响
            AdbLog.w(TAG, "防冻结前台服务开不了", e);
        }
    }

    static void stop(Context context) {
        if (!running) return;
        context.stopService(new Intent(context, AdbPairingKeepAlive.class));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        int type = typeFor(mode(this), Build.VERSION.SDK_INT);
        Notification n = AdbPairingNotifier.buildCurrent(this);
        if (type == 0 || n == null) {
            AdbLog.i(TAG, "防冻结前台服务：开关已关或没有配对通知，不开");
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForeground(AdbPairingNotifier.ID, n, type);
            running = true;
            handler.removeCallbacks(selfStop);
            if (type == ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE) handler.postDelayed(selfStop, SHORT_SELF_STOP_MS);
            AdbLog.i(TAG, "防冻结前台服务已开（类型 " + type + "）");
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "防冻结前台服务 startForeground 失败", e);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override public void onTimeout(int startId) {
        AdbLog.i(TAG, "防冻结前台服务（短时）到点，停掉");
        stopSelfKeepingNotice();
    }

    @Override public void onTimeout(int startId, int fgsType) {
        AdbLog.i(TAG, "防冻结前台服务到点（类型 " + fgsType + "），停掉");
        stopSelfKeepingNotice();
    }

    private void stopSelfKeepingNotice() {
        stopForeground(STOP_FOREGROUND_DETACH);
        stopSelf();
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(selfStop);
        if (running) {
            stopForeground(STOP_FOREGROUND_DETACH);
            AdbLog.i(TAG, "防冻结前台服务已停");
        }
        running = false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
