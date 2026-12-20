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
     * 持续静音诊断（DAY-audio-silent）：普通 App 拿不到别的播放器的播放状态（getPlayerState 是系统接口），
     * 用「媒体音频流正在出声」判断；App 自己静音的预览也算在播。
     */
    private boolean mediaPlaying() {
        AudioManager am = context.getSystemService(AudioManager.class);
        return am != null && am.isMusicActive();
    }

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
     * 用单独的 Handler：{@link #release} 清 {@code main} 的消息时不会把进行到一半的「暂停 → 播放」截断。
     */
    private final Handler nudgeHandler = new Handler(Looper.getMainLooper());
    private MediaNudge nudge;
    private PlayingTracker playing;

    private void nudge() {
        AudioManager am = context.getSystemService(AudioManager.class);
        if (am == null) return;
        if (nudge == null) {
            playing = new PlayingTracker(am, nudgeHandler);
            nudge = new MediaNudge(new MediaNudge.Env() {
                @Override
                public int playingCount() {
                    // Android 16 实测：普通 App 拿到的播放回调 / 列表里数不到别的 App 的播放器（DAY-audio-silent §A34），
                    // 数到了就用个数，数不到就用「媒体音频流有没有在出声」当 0 / 1
                    int n = playing.count();
                    int music = am.isMusicActive() ? 1 : 0;
                    if (TestExtras.enabled(context.getApplicationInfo().flags)) {
                        Log.i("镜投.音频", "在播个数：回调 / 列表 " + n + "，媒体流 " + music);
                    }
                    return Math.max(n, music);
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
        nudgeHandler.post(() -> {
            // 播放器个数的监听只在「暂停 → 播放」走完后才撤（最多约 2 秒），避免截断
            if (playing != null) nudgeHandler.postDelayed(playing::close, MediaNudge.MAX_DURATION_MS + 500);
        });
        try {
            projection.unregisterCallback(callback);
            projection.stop();
        } catch (Exception ignored) {
        }
    }
}
