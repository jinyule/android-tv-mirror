package com.jinyule.mirror.sender.vd;

/** App 可操作性和播放状态相互独立。 */
public final class VdAppState {
    public enum Location { UNKNOWN, DISPLAY, EXITED, PHONE }
    public enum Playback { UNKNOWN, PLAYING, PAUSED;
        public static Playback fromAndroidState(int state) {
            return switch (state) {
                case 3 -> PLAYING;    // PlaybackState.STATE_PLAYING
                case 1, 2 -> PAUSED;  // STOPPED, PAUSED
                default -> UNKNOWN;
            };
        }
    }

    private VdAppState() {}
}
