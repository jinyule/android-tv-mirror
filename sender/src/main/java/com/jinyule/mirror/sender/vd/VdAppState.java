package com.jinyule.mirror.sender.vd;

/** App 可操作性和播放状态相互独立。 */
public final class VdAppState {
    public enum Location { UNKNOWN, DISPLAY, EXITED, PHONE }
    public enum Playback { UNKNOWN, PLAYING, PAUSED;
        public static Playback fromAndroidState(int state) {
            switch (state) {
                case 3: // PlaybackState.STATE_PLAYING
                    return PLAYING;
                case 1: // STATE_STOPPED
                case 2: // STATE_PAUSED
                    return PAUSED;
                default:
                    return UNKNOWN;
            }
        }
    }

    private VdAppState() {}
}
