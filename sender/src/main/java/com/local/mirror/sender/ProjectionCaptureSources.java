package com.local.mirror.sender;

import android.Manifest;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import java.util.Set;

/**
 * {@link CaptureSources} 的默认实现：一个 MediaProjection 同时提供整屏镜像（{@link ProjectionFrameSource}）和
 * 系统声音（{@link PlaybackCapturePcmSource}）。建好就注册 MediaProjection.Callback（Android 14+ 要求
 * createVirtualDisplay 之前先注册）。
 */
final class ProjectionCaptureSources implements CaptureSources {
    private final Context context;
    private final MediaProjection projection;
    private final Handler main = new Handler(Looper.getMainLooper());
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

    private ProjectionCaptureSources(Context context, MediaProjection projection) {
        this.context = context.getApplicationContext();
        this.projection = projection;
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
        AudioPipeline p = AudioPipeline.create(PlaybackCapturePcmSource.create(context, projection), silenceGuard);
        if (p != null) p.setLevelLog(TestExtras.enabled(context.getApplicationInfo().flags));
        return p;
    }

    /**
     * 持续静音诊断（DAY-audio-silent）：媒体音频流正在出声，而且列表里数得到在播的播放器。只有前一个成立时，
     * 是 App 自己把声音调成了 0（见 {@link PlayingTracker}），不是没采到，不算。
     */
    private boolean mediaPlaying() {
        AudioManager am = context.getSystemService(AudioManager.class);
        if (am == null || !am.isMusicActive()) return false;
        if (!PlayingTracker.active(am).isEmpty()) return true;
        if (!selfMutedLogged) {
            selfMutedLogged = true;
            Log.i("镜投.音频", "媒体音频流在出声，但数不到在播的播放器：当作 App 自己静音，不自动暂停 / 播放");
        }
        return false;
    }

    private volatile boolean selfMutedLogged;

    private final AudioPipeline.SilenceGuard silenceGuard = new AudioPipeline.SilenceGuard() {
        @Override
        public boolean othersPlaying() {
            return mediaPlaying();
        }

        @Override
        public void onSilentWhilePlaying() {
            nudgeHandler.post(ProjectionCaptureSources.this::nudge);
        }
    };

    /**
     * A34 自动暂停 / 播放：一个会话一个（整屏投开始和 A28 c 中途接上声音都走 {@link #createAudio}，共用次数上限）。
     * 用单独的 Handler：{@link #release} 清 {@code main} 的消息时，叫错 App 后的「再暂停」不能被截断。
     */
    private final Handler nudgeHandler = new Handler(Looper.getMainLooper());
    private volatile boolean released;
    private MediaNudge nudge;

    private void nudge() {
        AudioManager am = context.getSystemService(AudioManager.class);
        if (am == null) return;
        if (nudge == null) {
            nudge = new MediaNudge(new MediaNudge.Env() {
                @Override
                public long nowMs() {
                    return android.os.SystemClock.uptimeMillis();
                }

                @Override
                public Set<Object> playing() {
                    return PlayingTracker.active(am);
                }

                @Override
                public boolean casting() {
                    return !released;
                }

                @Override
                public void sendKey(int keyCode) {
                    long t = android.os.SystemClock.uptimeMillis();
                    am.dispatchMediaKeyEvent(new android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, keyCode, 0));
                    am.dispatchMediaKeyEvent(new android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, keyCode, 0));
                }

                @Override
                public void postDelayed(Runnable r, long delayMs) {
                    nudgeHandler.postDelayed(r, delayMs);
                }

                @Override
                public void hint(String text) {
                    // 整屏投时用户拿着手机、多半在别的 App 里：用系统轻提示（文字 Toast 后台也能显示）
                    try {
                        android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show();
                    } catch (RuntimeException e) {
                        Log.w("镜投.音频", "提示没能显示", e);
                    }
                }
            });
        }
        MediaNudge.Result r = nudge.trigger();
        if (r == MediaNudge.Result.BUSY || r == MediaNudge.Result.NOTHING_PLAYING) Log.i("镜投.音频", "不自动暂停 / 播放：" + r);
    }

    @Override
    public boolean hasAudioPermission() {
        return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void release() {
        released = true;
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
