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

/**
 * 配对窗口期间的「防冻结」前台服务（POC 修订 1 的可选增强）。<b>默认关</b>，由 {@link #MODE_KEY} 控制：
 * <ul>
 *   <li>{@code off}（默认）：不开；</li>
 *   <li>{@code auto}：Android 14+ 用短时前台服务（shortService，系统最多给约 3 分钟，到点 {@link #onTimeout} 自己停），
 *       更早的用普通前台服务（connectedDevice）；</li>
 *   <li>{@code connected}：一律用普通前台服务（connectedDevice）。</li>
 * </ul>
 * 通知复用配对通知（同一个 id），所以不会多出一条。
 *
 * <p>POC 新实测（iQOO 12 / OriginOS 6，12-19）：开着前台服务照样被 fast_freezer 冻结，所以这里只留开关和日志，
 * 主路径不依赖它（填码广播会让系统解冻镜投）。真机试验怎么打开见报告 WP-P1-eng-b §防冻结。
 */
public final class AdbPairingKeepAlive extends Service {
    private static final String TAG = "镜投.配对";
    static final String PREFS = "adb_pairing";
    public static final String MODE_KEY = "keepalive_mode";
    public static final String MODE_OFF = "off";
    public static final String MODE_AUTO = "auto";
    public static final String MODE_CONNECTED = "connected";

    /**
     * 短时前台服务系统最多给约 3 分钟，到点会被系统停掉（还可能记一次 ANR）：提前自己停，不续开
     * （协调者 12-19 裁定）；配对窗口照常由会话计时。
     */
    static final long SHORT_SELF_STOP_MS = 150_000L;

    private static volatile boolean running;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable selfStop = () -> {
        AdbLog.i(TAG, "防冻结前台服务（短时）快到点，自己停掉，不续开");
        stopSelfKeepingNotice();
    };

    public static String mode(Context context) {
        String m = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(MODE_KEY, MODE_OFF);
        return MODE_AUTO.equals(m) || MODE_CONNECTED.equals(m) ? m : MODE_OFF;
    }

    public static void setMode(Context context, String mode) {
        String m = MODE_AUTO.equals(mode) || MODE_CONNECTED.equals(mode) ? mode : MODE_OFF;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(MODE_KEY, m).apply();
        AdbLog.i(TAG, "防冻结前台服务：" + m);
    }

    /** 此刻开着没有（快照里给真机试验看）。 */
    public static boolean running() {
        return running;
    }

    /** 用哪种前台服务类型（纯函数，单测）；不开返回 0。shortService 只在 sdk ≥ 34 时给。 */
    @SuppressLint("InlinedApi") // 常量在编译时内联，已按 sdk 分支
    static int typeFor(String mode, int sdk) {
        if (MODE_AUTO.equals(mode)) {
            return sdk >= 34 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE : ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
        }
        if (MODE_CONNECTED.equals(mode)) return ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
        return 0;
    }

    /** 会话开始时调（用户刚点了「开始配对」，镜投在前台，允许起前台服务）。开关关着什么都不做。 */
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

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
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

    /** 短时前台服务到点（Android 14）：自己停，通知留着。 */
    @Override
    public void onTimeout(int startId) {
        AdbLog.i(TAG, "防冻结前台服务（短时）到点，停掉");
        stopSelfKeepingNotice();
    }

    /** Android 15 起的回调。 */
    @Override
    public void onTimeout(int startId, int fgsType) {
        AdbLog.i(TAG, "防冻结前台服务到点（类型 " + fgsType + "），停掉");
        stopSelfKeepingNotice();
    }

    private void stopSelfKeepingNotice() {
        stopForeground(STOP_FOREGROUND_DETACH);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(selfStop);
        if (running) {
            stopForeground(STOP_FOREGROUND_DETACH);
            AdbLog.i(TAG, "防冻结前台服务已停");
        }
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
