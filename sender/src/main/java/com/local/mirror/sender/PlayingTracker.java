package com.local.mirror.sender;

import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import java.util.List;

/**
 * A34：数「在播的媒体播放器」个数：{@link AudioManager.AudioPlaybackCallback} 的最新列表，还没收到回调时用
 * {@link AudioManager#getActivePlaybackConfigurations()}。注意 Android 16（iQOO 实测）普通 App 在这里数不到别的 App
 * 的播放器（一直是 0），调用方要再用 {@link AudioManager#isMusicActive()} 兜底。
 */
final class PlayingTracker {
    private final AudioManager am;
    private volatile int count = -1;
    private boolean closed;

    private final AudioManager.AudioPlaybackCallback cb = new AudioManager.AudioPlaybackCallback() {
        @Override
        public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
            count = countMedia(configs);
        }
    };

    PlayingTracker(AudioManager am, Handler handler) {
        this.am = am;
        am.registerAudioPlaybackCallback(cb, handler);
    }

    int count() {
        int c = count;
        if (c >= 0) return c;
        try {
            return countMedia(am.getActivePlaybackConfigurations());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    void close() {
        if (closed) return;
        closed = true;
        try {
            am.unregisterAudioPlaybackCallback(cb);
        } catch (RuntimeException ignored) {
        }
    }

    static int countMedia(List<AudioPlaybackConfiguration> configs) {
        int n = 0;
        if (configs == null) return 0;
        for (AudioPlaybackConfiguration c : configs) {
            int u = c.getAudioAttributes().getUsage();
            if (u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME || u == AudioAttributes.USAGE_UNKNOWN) n++;
        }
        return n;
    }
}
