package com.jinyule.mirror.sender;

import android.Manifest;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

/**
 * {@link CaptureSources} 的默认实现：一个 MediaProjection 同时提供整屏镜像（{@link ProjectionFrameSource}）和
 * 系统声音（{@link PlaybackCapturePcmSource}）。建好就注册 MediaProjection.Callback（Android 14+ 要求
 * createVirtualDisplay 之前先注册）。
 */
final class ProjectionCaptureSources implements CaptureSources {
    private final Context context;
    private final MediaProjection projection;
    private final Handler main = new Handler(Looper.getMainLooper());
    final AudioNudge nudge;
    private volatile Listener listener;
    private volatile ProjectionFrameSource frameSource;

    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            judgeStop();
        }

        @Override
        public void onCapturedContentResize(int width, int height) {
            ProjectionFrameSource f = frameSource;
            if (f != null) f.onCapturedContentResize(width, height);
        }
    };

    /** 正式只由 {@link #create} 调；单测直接建（不需要投屏授权）。 */
    ProjectionCaptureSources(Context context, MediaProjection projection) {
        this.context = context.getApplicationContext();
        this.projection = projection;
        nudge = new AudioNudge(this.context);
    }

    static ProjectionCaptureSources create(Context context, MediaProjection projection) {
        ProjectionCaptureSources s = new ProjectionCaptureSources(context, projection);
        projection.registerCallback(s.callback, s.main);
        return s;
    }

    /** 锁屏判据最多再等多久（检视 PH-M7：onStop 比 SCREEN_OFF 广播早约 0.4 秒）。 */
    static final long LOCK_RECHECK_MS = 1000;
    private boolean stopReported;
    private BroadcastReceiver screenOffReceiver;

    /**
     * 判定这次停止是不是锁屏（检视 PH-M7）：onStop 时已锁屏或已灭屏 → 锁屏；否则最多再等 1 秒，
     * 期间收到 SCREEN_OFF 或条件变为成立仍判锁屏，到点还不成立才判「在状态栏停止了共享」。
     */
    private void judgeStop() {
        if (stopReported) return;
        if (lockedOrOff()) {
            report(true);
            return;
        }
        screenOffReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                report(true);
            }
        };
        try {
            context.registerReceiver(screenOffReceiver, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        } catch (Exception e) {
            screenOffReceiver = null;
        }
        main.postDelayed(() -> report(lockedOrOff()), LOCK_RECHECK_MS);
    }

    private void report(boolean screenOff) {
        if (stopReported) return;
        stopReported = true;
        main.removeCallbacksAndMessages(null);
        if (screenOffReceiver != null) {
            try {
                context.unregisterReceiver(screenOffReceiver);
            } catch (Exception ignored) {
            }
            screenOffReceiver = null;
        }
        Listener l = listener;
        if (l != null) l.onCaptureStopped(screenOff);
    }

    private boolean lockedOrOff() {
        KeyguardManager km = context.getSystemService(KeyguardManager.class);
        PowerManager pm = context.getSystemService(PowerManager.class);
        return (km != null && km.isKeyguardLocked()) || (pm != null && !pm.isInteractive());
    }

    @Override
    public void setListener(Listener l) {
        listener = l;
    }

    @Override
    public FrameSource createFrameSource() {
        ProjectionFrameSource f = new ProjectionFrameSource(context, projection);
        frameSource = f;
        return f;
    }

    @Override
    public AudioSlot.Capture createAudio() {
        return createAudio(PlaybackCapturePcmSource.create(context, projection));
    }

    /** 整屏投开始和 A28 c 中途接上声音都走这里，共用一个 {@link AudioNudge}。 */
    AudioPipeline createAudio(PcmSource source) {
        AudioPipeline p = AudioPipeline.create(source, nudge);
        if (p != null && TestExtras.enabled(context.getApplicationInfo().flags)) {
            p.setLevelLog(true);
            nudge.logStart();
        }
        return p;
    }

    @Override
    public boolean hasAudioPermission() {
        return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void release() {
        nudge.release();
        main.post(() -> {
            // 会话已经结束：不再报停止，收掉还在等的锁屏复查
            stopReported = true;
            main.removeCallbacksAndMessages(null);
            if (screenOffReceiver != null) {
                try {
                    context.unregisterReceiver(screenOffReceiver);
                } catch (Exception ignored) {
                }
                screenOffReceiver = null;
            }
        });
        try {
            projection.unregisterCallback(callback);
            projection.stop();
        } catch (Exception ignored) {
        }
    }
}
