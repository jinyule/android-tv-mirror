package com.local.mirror.sender;

/**
 * 「电视上是黑的？」要不要说、什么时候撤（BEHAVIOR-SPEC 第 53 节），纯 Java。每秒喂一次，只在会话的控制线程上用。
 *
 * <p>没有新权限就拿不到前台是哪个 App，所以按「一段黑」算一次：黑过以后，要在镜投以外的画面上连续亮
 * {@link #NEW_SEGMENT_MS} 才算这一段结束。看视频时点一下屏幕出控制条、几秒后又黑，仍是同一段，不重复说。
 */
final class BlackTipJudge {
    /** 连续黑这么久才说：片头、转场的黑场一般更短。 */
    static final long BLACK_MS = 5_000;
    /** 这段黑里至少有几秒（几次）听得到声音。 */
    static final int SOUND_TICKS = 3;
    /** 亮了这么久就撤掉卡片和通知。 */
    static final long CLEAR_MS = 8_000;
    /** 亮了这么久，下一次再黑算新的一段。 */
    static final long NEW_SEGMENT_MS = 30_000;
    /** 刚弹出通知的这段时间不看「亮了」：横幅自己也会被投出去，会让画面不再全黑。 */
    static final long POPUP_GRACE_MS = 12_000;
    /** 一次投屏最多说几次，免得换着看几个不让录屏的 App 时一直弹。 */
    static final int MAX_PER_SESSION = 3;

    /**
     * 说出去以后还要再连续黑这么久，才让电视也写上（第 60 节）。弹横幅的手机上，横幅会先被投出去；
     * 不等的话电视上的字会先出来、被横幅顶掉、再出来。
     */
    static final long TV_DELAY_MS = 2_000;

    /** 起点抖动在这以内算同一段黑（取样时钟和会话时钟换算有几毫秒误差）。 */
    private static final long SAME_START_MS = 300;

    private long floorMs = Long.MIN_VALUE / 2;
    private long startMs = -1;
    private int soundTicks;
    private long clearSinceMs = -1;
    private long graceUntilMs;
    private long saidAtMs;
    private boolean spoken;
    private boolean on;
    private int count;

    /**
     * @param counting  现在能不能算：正常投着、没在切换、屏幕亮着而且没锁屏
     * @param blackForMs 投出去的画面连续黑了多久，0 = 不黑
     * @param sound     最近一秒有声音（采到的，或系统里有媒体在放）
     * @param selfFront 镜投自己的界面在前台（这时画面亮着是因为用户回来看镜投，不算恢复）
     * @return 该说了
     */
    boolean tick(long nowMs, boolean counting, long blackForMs, boolean sound, boolean selfFront) {
        if (!counting) {
            floorMs = nowMs;
            startMs = -1;
            soundTicks = 0;
            clearSinceMs = -1;
            return false;
        }
        if (blackForMs <= 0) {
            startMs = -1;
            soundTicks = 0;
            if (selfFront || nowMs < graceUntilMs) {
                clearSinceMs = -1;
                return false;
            }
            if (clearSinceMs < 0) clearSinceMs = nowMs;
            if (nowMs - clearSinceMs >= CLEAR_MS) on = false;
            if (nowMs - clearSinceMs >= NEW_SEGMENT_MS) spoken = false;
            return false;
        }
        clearSinceMs = -1;
        long start = Math.max(nowMs - blackForMs, floorMs);
        if (startMs < 0 || start > startMs + SAME_START_MS) {
            startMs = start;
            soundTicks = 0;
        }
        if (sound) soundTicks++;
        return !spoken && count < MAX_PER_SESSION && nowMs - startMs >= BLACK_MS && soundTicks >= SOUND_TICKS;
    }

    /** 真的说出去了。 */
    void said(long nowMs) {
        spoken = true;
        on = true;
        count++;
        saidAtMs = nowMs;
        graceUntilMs = nowMs + POPUP_GRACE_MS;
    }

    /** 用户关掉了卡片。 */
    void dismiss() {
        on = false;
    }

    /** 说过了、画面还没恢复。 */
    boolean on() {
        return on;
    }

    /** 此刻正黑着。 */
    boolean black() {
        return startMs >= 0;
    }

    /** 电视上此刻该写着（第 60 节）：手机上还说着，而且画面正黑着；一亮就不写，不等手机上的提示撤掉。 */
    boolean onTv(long nowMs) {
        return on && startMs >= 0 && nowMs - Math.max(startMs, saidAtMs) >= TV_DELAY_MS;
    }
}
