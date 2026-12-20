package com.local.mirror.sender;

import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import java.util.List;

/**
 * A34：数「在播的媒体播放器」个数。{@link AudioManager.AudioPlaybackCallback} 只回调正在播放的播放器（普通 App
 * 拿到的是匿名信息，但个数和用途是真的）；还没收到回调时按 {@link AudioManager#getActivePlaybackConfigurations()} 估。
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
