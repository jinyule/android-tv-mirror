package com.jinyule.mirror.sender;

import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A34：此刻在播的媒体播放器。普通 App 从 {@link AudioManager#getActivePlaybackConfigurations()} 看得到别的 App 在播的播放器，
 * 但系统抹掉了是哪个 App（uid 等），只留下播放器编号（piid）：分不出是谁，认得出是不是同一个。
 *
 * <p>Android 14 起，App 自己把音量调到 0 的播放器（B 站首页的静音预览）不在这个列表里，而
 * {@link AudioManager#isMusicActive()} 仍是 true。这种声音暂停再播放也还是静音，不用处理。
 */
final class PlayingTracker {
    private static final Pattern PIID = Pattern.compile("\\bpiid:(\\d+)");

    private PlayingTracker() {
    }

    /** 在播的播放器，读不到时为空。同一个播放器每次返回的元素相等。 */
    static Set<Object> active(AudioManager am) {
        try {
            return keys(am.getActivePlaybackConfigurations());
        } catch (RuntimeException e) {
            return Collections.emptySet();
        }
    }

    /** 列表里有没有任何播放器（不分用途，导航播报、提示音也算）。13 及以下用来分辨「读不到」和「没有媒体在播」。 */
    static boolean anyVisible(AudioManager am) {
        try {
            return !am.getActivePlaybackConfigurations().isEmpty();
        } catch (RuntimeException e) {
            return false;
        }
    }

    static Set<Object> keys(List<AudioPlaybackConfiguration> configs) {
        Set<Object> out = new HashSet<>();
        if (configs == null) return out;
        for (AudioPlaybackConfiguration c : configs) {
            int u = c.getAudioAttributes().getUsage();
            if (u == AudioAttributes.USAGE_MEDIA || u == AudioAttributes.USAGE_GAME || u == AudioAttributes.USAGE_UNKNOWN) {
                out.add(key(c.toString(), c));
            }
        }
        return out;
    }

    /**
     * 优先用说明文字里的编号：Android 12～13 的 equals 还比输出设备，同一个播放器刚开播、设备还没定下来时会不相等。
     * 文字里没有编号（Android 10）就用对象自己的 equals，那几版比的就是编号。
     */
    static Object key(String text, Object config) {
        Matcher m = PIID.matcher(text);
        return m.find() ? (Object) Integer.valueOf(m.group(1)) : config;
    }
}
