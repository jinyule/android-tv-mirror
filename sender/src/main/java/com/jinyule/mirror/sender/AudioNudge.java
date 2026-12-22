package com.jinyule.mirror.sender;

import android.content.Context;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.widget.Toast;

import java.util.Set;

/**
 * A34：把 {@link MediaNudge} 接到系统上。整屏投一次一个，由 {@link ProjectionCaptureSources} 建；
 * 中途接上声音（A28 c）也用同一个，共用次数上限。
 */
final class AudioNudge implements AudioPipeline.SilenceGuard {
    private static final String TAG = "镜投.音频";

    private final Context context;
    private final AudioManager am;
    /** 单独一个 Handler：投屏结束时别处清消息，不能把叫错 App 后的「再暂停」截断。 */
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final MediaNudge nudge;
    private volatile boolean released;
    private volatile boolean emptyLogged;
    private boolean unreadableHinted;

    AudioNudge(Context context) {
        this.context = context;
        am = context.getSystemService(AudioManager.class);
        nudge = new MediaNudge(new MediaNudge.Env() {
            @Override
            public long nowMs() {
                return SystemClock.uptimeMillis();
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
                long t = SystemClock.uptimeMillis();
                am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, keyCode, 0));
                am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, keyCode, 0));
            }

            @Override
            public void postDelayed(Runnable r, long delayMs) {
                handler.postDelayed(r, delayMs);
            }

            @Override
            public void hint(String text) {
                toast(text);
            }
        });
    }

    /** debug 包开始采集声音时记一行：这台手机看不看得到别的 App 的播放器。不含是哪个 App。 */
    void logStart() {
        if (am == null) return;
        Log.i(TAG, "开始采集声音：在播 " + PlayingTracker.active(am).size() + " 个，媒体声"
                + (am.isMusicActive() ? "有" : "没有"));
    }

    /**
     * 有没有「采不到的媒体声音」在放。媒体音频流在出声，还要列表里数得到在播的播放器；数不到时看版本：
     * Android 14 起是 App 自己静了音，不算；13 及以下静音的也在列表里，整张列表是空的只能是读不到，照样触发，
     * 由 {@link #start} 只提示、不发键。
     */
    @Override
    public boolean othersPlaying() {
        if (am == null || !am.isMusicActive()) return false;
        if (!PlayingTracker.active(am).isEmpty()) return true;
        boolean unreadable = unreadable();
        if (!emptyLogged) {
            emptyLogged = true;
            Log.i(TAG, "媒体音频流在出声，但数不到在播的媒体播放器："
                    + (unreadable ? "这台手机读不到，只提示用户" : "当作 App 自己静音，不自动暂停 / 播放"));
        }
        return unreadable;
    }

    @Override
    public void onSilentWhilePlaying() {
        handler.post(this::start);
    }

    private void start() {
        if (released || am == null) return;
        if (PlayingTracker.active(am).isEmpty() && am.isMusicActive() && unreadable()) {
            if (unreadableHinted) return;
            unreadableHinted = true;
            Log.i(TAG, "读不到在播的播放器，不发键，请用户自己暂停再播放");
            toast(Copy.P_AUDIO_SILENT_PAUSE_PLAY);
            return;
        }
        MediaNudge.Result r = nudge.trigger();
        if (r == MediaNudge.Result.BUSY || r == MediaNudge.Result.NOTHING_PLAYING) {
            Log.i(TAG, "不自动暂停 / 播放：" + r);
        }
    }

    private boolean unreadable() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !PlayingTracker.anyVisible(am);
    }

    /** 投屏结束：不再开始、不再发播放；已经发了播放的，盯完剩下的几秒。任意线程。 */
    void release() {
        released = true;
    }

    /** 整屏投时用户拿着手机、多半在别的 App 里：用系统轻提示（文字 Toast 后台也能显示）。 */
    private void toast(String text) {
        try {
            Toast.makeText(context, text, Toast.LENGTH_LONG).show();
        } catch (RuntimeException e) {
            Log.w(TAG, "提示没能显示", e);
        }
    }
}
