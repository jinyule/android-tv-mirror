package com.jinyule.mirror.receiver;

/**
 * 视频层管线：每一帧写给播放器之前等多久，让画面和声音对得上。
 *
 * <p>quality：声音每写出一块，{@link PlayoutClock#putAudioLatency} 记下「这个采集时刻的声音比采集晚多少」；写同一采集时刻的那一帧时
 * 照这个数等，减去播放器自己的耗时（{@link #pipeUs}）。声音存货加深、收回，画面在同一时刻变同样的量，不用等每秒量一次再追：
 * 量到的画面延迟是平滑过的，比实际晚一秒多，照它追会先跟不上、再冲过头。每秒量到的偏差只用来慢慢修 pipeUs，而且要两边都稳了才修。
 *
 * <p>刚起播、还没对齐过的时候，和 low_latency 一样照老办法：{@link Session#nextAvPaceUs} 每秒按量到的偏差调一次，等一个固定的量。
 *
 * <p>线程：视频写线程（{@link #waitUs}）、监控线程（{@link #shown}）、控制线程（{@link #adapt}）。
 */
final class AvFollow {
    /** 写给播放器到显示出来，一般要这么久（5.0 真电视实测 72～80ms）。 */
    static final long USUAL_PIPE_US = 75000L;
    static final String RAW_TAG = "MirrorAvRaw";
    private static final long PIPE_MIN_US = 20000L;
    private static final long PIPE_MAX_US = 200000L;
    /** 按延后量算出来要等这么久以上，多半是时钟不对，不等。要比 {@link AvFollowCap#VO_MAX_US} 大。 */
    private static final long MAX_WAIT_US = 700000L;
    /** 等的时候隔这么久再看一眼：声音可能刚加深。 */
    private static final long SLICE_US = 20000L;
    /**
     * 停了一阵、一口气到的帧：已经来晚了，但先等声音那边算好接上来以后多深，最多等这么久。前一帧没晚、这一帧晚了才等；
     * 一直晚着的不等，两次至少隔 {@link #BURST_EVERY_US}，免得越等越晚。
     */
    private static final long BURST_WAIT_US = 60000L;
    private static final long BURST_EVERY_US = 500000L;
    /** 换回 low_latency：延后量每秒最多减这么多，1.5 秒左右追到位；一下减完播放器会积压。 */
    private static final long RAMP_US_PER_S = 250000L;
    /** 换模式以后量到的延迟要过这么久才跟上实际。 */
    private static final long RAMP_SETTLE_US = 4000000L;
    /** 声音的深度变过、或者有帧来得太晚，过这么久才算稳。 */
    private static final long CALM_US = 2000000L;
    private static final long MOVED_US = 15000L;
    /** 起播这么久还没对齐过、声音又大变了，就不等老办法对齐了。 */
    private static final long LEARN_US = 3000000L;
    private static final long NEAR_US = 10000L;
    private static final long FROZEN_US = 50000L;

    private final PlayoutClock clock;
    private final AvFollowCap cap;
    private final long llAllowUs;

    /** 老办法用的固定延后量。 */
    private long fixedUs;
    /** 跟着声音走了（只在 quality 下）。 */
    private boolean following;
    private long pipeUs = USUAL_PIPE_US;
    /** 最近一帧用的延后量。 */
    private long lastUs;
    private boolean lastQuality;
    private long rampAtUs;
    private long rampFromUs;
    private long rampHoldUntilUs;
    private long lastWriteUs;
    private long burstUntilUs;
    private boolean lastLate;
    private long firstAdaptUs;
    private long prevAudioUs;
    private long disturbedUs;
    /** 这一秒里量到的偏差：和、次数、最大的一次（微秒，正 = 声音比画面晚）。 */
    private long offSumUs;
    private int offCount;
    private long offWorstUs;
    private int frozen;

    AvFollow(PlayoutClock clock, AvFollowCap cap, long initialUs, long llAllowUs) {
        this.clock = clock;
        this.cap = cap;
        this.llAllowUs = llAllowUs;
        fixedUs = initialUs;
        lastUs = initialUs;
    }

    /** 调试：debug.mirror.av_raw=1 时把声音、画面实际出来的时刻一条条记进日志（默认关）。 */
    static boolean rawLog() {
        return "1".equals(VideoPipeline.sysProp("debug.mirror.av_raw").trim());
    }

    /** 现在的延后量（统计用）。 */
    synchronized long paceUs() {
        return lastUs;
    }

    /**
     * 采集时刻 ptsUs 的这一帧还要等多久再写：0 = 现在就写。返回的不一定是全部，睡完再问一次。
     *
     * @param sinceUs 这一帧第一次问的时刻
     */
    synchronized long waitUs(long ptsUs, long nowUs, long sinceUs, boolean quality) {
        long pace = paceFor(ptsUs, nowUs, quality);
        lastUs = pace;
        boolean first = nowUs == sinceUs;
        long wait = clock.hasOffset() && pace > 0 ? clock.senderToLocal(ptsUs) + pace - nowUs : 0;
        boolean follows = following && quality;
        if (first && follows) {
            boolean late = wait <= 0;
            if (late) disturbedUs = nowUs;
            if (late && !lastLate && nowUs - burstUntilUs > BURST_EVERY_US) burstUntilUs = nowUs + BURST_WAIT_US;
            lastLate = late;
        }
        if (wait > 1000L && wait < MAX_WAIT_US) return follows ? Math.min(wait, SLICE_US) : wait;
        if (follows && nowUs < burstUntilUs && clock.audioNewestPtsUs() < ptsUs) return 5000L;
        lastWriteUs = nowUs;
        return 0;
    }

    private long paceFor(long ptsUs, long nowUs, boolean quality) {
        if (quality != lastQuality) {
            lastQuality = quality;
            if (quality) {
                if (clock.audioNewestPtsUs() != PlayoutClock.NO_PTS) follow(nowUs);
            } else {
                toLowLatency(nowUs);
            }
        }
        if (!quality) {
            return rampAtUs == 0 ? fixedUs : Math.max(fixedUs, rampFromUs - (nowUs - rampAtUs) * RAMP_US_PER_S / 1000000L);
        }
        if (!following) return fixedUs;
        long audio = clock.audioLatencyAtUs(ptsUs);
        return audio < 0 ? lastUs : clamp(audio - pipeUs, 0, AvFollowCap.VO_MAX_US);
    }

    private void toLowLatency(long nowUs) {
        if (!following) return;
        following = false;
        // 画面不等加深的声音：直接到平时该在的地方，量到的延迟跟上以前不再调
        fixedUs = Math.max(0, AudioPipeline.LOW_LATENCY_TARGET_US - llAllowUs - pipeUs);
        rampFromUs = lastUs;
        rampAtUs = nowUs;
        rampHoldUntilUs = nowUs + RAMP_SETTLE_US;
    }

    private void follow(long nowUs) {
        following = true;
        rampAtUs = 0;
        disturbedUs = nowUs;
    }

    /** 屏幕上现在是采集时刻 ptsUs 的那一帧。 */
    synchronized void shown(long ptsUs, long nowUs) {
        long audio = clock.audioLatencyAtUs(ptsUs);
        if (audio < 0 || !clock.hasOffset()) return;
        if (nowUs - lastWriteUs > pipeUs + FROZEN_US) {
            frozen++; // 没有新的帧可显示（网络停着，或者正等声音）：画面停在这一帧，不是错开
            return;
        }
        long off = audio - (nowUs - clock.senderToLocal(ptsUs));
        offSumUs += off;
        offCount++;
        if (Math.abs(off) > Math.abs(offWorstUs)) offWorstUs = off;
    }

    /**
     * 每秒一次。
     *
     * @param audioUs   给画面对齐用的声音延迟（{@link AudioPipeline#latencyForVideoUs}）
     * @param latencyUs 量到的画面延迟（平滑过的）
     * @return 这一秒里同一采集时刻的声音比画面晚多少：平均 / 最大，「停 N」= 有 N 次看到画面停着没算；记日志用
     */
    synchronized String adapt(long nowUs, long audioUs, long latencyUs, boolean quality) {
        long mean = offCount == 0 ? 0 : offSumUs / offCount;
        String log = (offCount == 0 ? "未知" : mean / 1000 + "/" + offWorstUs / 1000 + "ms") + (frozen > 0 ? "停" + frozen : "");
        frozen = 0;
        int n = offCount;
        offSumUs = 0;
        offCount = 0;
        offWorstUs = 0;
        if (firstAdaptUs == 0) firstAdaptUs = nowUs;
        long moved = prevAudioUs == 0 ? 0 : Math.abs(audioUs - prevAudioUs);
        prevAudioUs = audioUs;
        if (quality && following) {
            if (moved > MOVED_US) disturbedUs = nowUs;
            long want = audioUs - pipeUs;
            cap.apply(want, nowUs);
            // 到顶了画面本来就跟不上，不能当成播放器耗时变了
            if (n > 0 && nowUs - disturbedUs > CALM_US && want < AvFollowCap.VO_MAX_US && Math.abs(mean) > NEAR_US) {
                pipeUs = clamp(pipeUs - mean / 2, PIPE_MIN_US, PIPE_MAX_US);
            }
            return log;
        }
        if (!quality && nowUs < rampHoldUntilUs) return log;
        rampAtUs = 0;
        long err = audioUs - latencyUs - (quality ? 0 : llAllowUs);
        if (quality && n >= 2 && Math.abs(mean) <= 2 * NEAR_US && fixedUs > 0 && moved <= MOVED_US) {
            // 量到的延迟还没跟上，照它接着调会冲过头；同一采集时刻的偏差没有滞后，它对上了就是对上了
            pipeUs = clamp(audioUs - fixedUs - mean, PIPE_MIN_US, PIPE_MAX_US);
            follow(nowUs);
        } else if (quality && moved > 2 * MOVED_US && nowUs - firstAdaptUs > LEARN_US) {
            follow(nowUs);
        } else if (err > NEAR_US || (err < -NEAR_US && fixedUs > 0)) {
            fixedUs = cap.apply(Session.nextAvPaceUs(fixedUs, err, quality), nowUs);
        }
        return log;
    }

    private static long clamp(long v, long lo, long hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
