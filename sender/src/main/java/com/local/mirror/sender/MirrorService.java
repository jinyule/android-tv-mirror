package com.local.mirror.sender;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.IBinder;

/**
 * 前台服务（mediaProjection 类型）：持有投屏会话，通知栏带"停止"按钮。
 * 界面通过静态方法查询状态（同进程，足够简单）。
 */
public class MirrorService extends Service implements MirrorSession.Callback {
    private static final String TAG = "镜投.服务";
    static final String ACTION_START = "com.local.mirror.sender.START";
    static final String ACTION_STOP = "com.local.mirror.sender.STOP";
    static final String ACTION_MODE = "com.local.mirror.sender.MODE";
    static final String EXTRA_HOST = "host";
    static final String EXTRA_PORT = "port";
    static final String EXTRA_MODE = "mode";
    static final String EXTRA_RESULT_CODE = "resultCode";
    static final String EXTRA_RESULT_DATA = "resultData";

    private static final String CHANNEL_ID = "mirror";
    private static final int NOTIFICATION_ID = 1;

    private static volatile MirrorSession session;
    private static volatile String lastEndReason;

    /** 当前会话，没有时返回 null。 */
    static MirrorSession session() {
        return session;
    }

    static String lastEndReason() {
        return lastEndReason;
    }

    static void start(Context ctx, String host, int port, String mode, int resultCode, Intent data) {
        Intent i = new Intent(ctx, MirrorService.class).setAction(ACTION_START)
                .putExtra(EXTRA_HOST, host).putExtra(EXTRA_PORT, port).putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_RESULT_CODE, resultCode).putExtra(EXTRA_RESULT_DATA, data);
        ctx.startForegroundService(i);
    }

    static void stop(Context ctx) {
        MirrorSession s = session;
        if (s != null) s.stop("已手动停止", "user");
    }

    static void setMode(String mode) {
        MirrorSession s = session;
        if (s != null) s.setMode(mode);
    }

    static void setFit(String fit) {
        MirrorSession s = session;
        if (s != null) s.setFit(fit);
    }

    static void setResolution(int res) {
        MirrorSession s = session;
        if (s != null) s.setResolution(res);
    }

    static void setAutoCrop(boolean on) {
        MirrorSession s = session;
        if (s != null) s.setAutoCrop(on);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        FileLog.init(this);
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stop(this);
            if (session == null) stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_MODE.equals(action)) {
            setMode(intent.getStringExtra(EXTRA_MODE));
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String host = intent.getStringExtra(EXTRA_HOST);
        int port = intent.getIntExtra(EXTRA_PORT, 27183);
        String mode = intent.getStringExtra(EXTRA_MODE);
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
        Intent data = resultData(intent);

        // 必须先进入 mediaProjection 类型的前台状态，才能拿 MediaProjection
        startForeground(NOTIFICATION_ID, buildNotification("正在投屏到 " + host + ":" + port),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);

        MirrorSession old = session;
        if (old != null) old.stop("开始了新的投屏", "user");

        MediaProjection projection = null;
        try {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            if (data != null && resultCode == Activity.RESULT_OK) projection = mpm.getMediaProjection(resultCode, data);
        } catch (Exception e) {
            Log.e(TAG, "获取 MediaProjection 失败", e);
        }
        if (projection == null) {
            lastEndReason = "没有获得屏幕采集授权";
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        lastEndReason = null;
        MirrorSession s = new MirrorSession(this, projection, host, port, mode,
                DeviceHistory.loadResolution(this), DeviceHistory.loadAutoCrop(this), this);
        session = s;
        s.start();
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation")
    private static Intent resultData(Intent intent) {
        if (android.os.Build.VERSION.SDK_INT >= 33) return intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent.class);
        return intent.getParcelableExtra(EXTRA_RESULT_DATA);
    }

    @Override
    public void onSessionEnded(MirrorSession s, String reason) {
        lastEndReason = reason;
        if (session != s) return;
        session = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        MirrorSession s = session;
        if (s != null) s.stop("服务被销毁", "user");
        super.onDestroy();
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, "投屏状态", NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent stopPi = PendingIntent.getService(this, 1,
                new Intent(this, MirrorService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent openPi = PendingIntent.getActivity(this, 2,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_upload)
                .setContentTitle("镜投")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(null, "停止", stopPi).build())
                .build();
    }
}
