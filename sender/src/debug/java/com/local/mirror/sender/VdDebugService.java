package com.local.mirror.sender;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

/**
 * debug 构建专用的前台服务：让虚拟屏调试管线在镜投退到后台、手机锁屏时继续跑（否则进程会被冻结）。
 * 现有 MirrorService 是 mediaProjection 类型、必须持有投射，这里另用 mediaPlayback 类型。只在 debug 清单里声明。
 */
public final class VdDebugService extends Service {
    static final String ACTION_START = "com.local.mirror.sender.vd.debug.START";
    static final String ACTION_STOP = "com.local.mirror.sender.vd.debug.STOP";
    static final String EXTRA_HOST = "host";
    static final String EXTRA_PORT = "port";
    static final String EXTRA_PKG = "pkg";
    static final String EXTRA_MODE = "mode";
    static final String EXTRA_AUDIO = "audio";
    static final String EXTRA_MOVE_TO_PHONE = "moveToPhone";
    private static final String CHANNEL = "vd_debug";
    private static final int NOTIFICATION_ID = 0x5644;

    /** 当前管线（调试用，进程内单例）。 */
    static volatile VdDebugPipeline pipeline;
    /** 管线状态变化时通知界面（主线程）。 */
    static volatile VdDebugPipeline.Ui ui;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_START.equals(action)) {
            startForegroundCompat();
            VdDebugPipeline old = pipeline;
            if (old != null) old.stop(false);
            VdDebugPipeline p = new VdDebugPipeline(this, intent.getStringExtra(EXTRA_HOST),
                    intent.getIntExtra(EXTRA_PORT, com.local.mirror.proto.Protocol.DEFAULT_PORT),
                    intent.getStringExtra(EXTRA_PKG), intent.getStringExtra(EXTRA_MODE),
                    intent.getBooleanExtra(EXTRA_AUDIO, true), text -> {
                        VdDebugPipeline.Ui u = ui;
                        if (u != null) u.onStatus(text);
                    });
            pipeline = p;
            p.start();
        } else if (ACTION_STOP.equals(action)) {
            VdDebugPipeline p = pipeline;
            pipeline = null;
            if (p != null) p.stop(intent.getBooleanExtra(EXTRA_MOVE_TO_PHONE, false));
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void startForegroundCompat() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "虚拟屏调试", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("镜投虚拟屏调试")
                .setContentText("虚拟屏投屏中（debug 构建）")
                .setOngoing(true)
                .build();
        startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
    }

    @Override
    public void onDestroy() {
        VdDebugPipeline p = pipeline;
        pipeline = null;
        if (p != null) p.stop(false);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
