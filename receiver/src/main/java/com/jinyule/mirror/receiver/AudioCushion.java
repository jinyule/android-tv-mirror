package com.jinyule.mirror.receiver;

/**
 * 声音存货：在基准目标延迟上再多留多少（{@link #extraUs}），全都由这里说了算。纯逻辑，时刻由调用方给，单位微秒。
 *
 * <p>平时（{@link #STEADY}）只有一条慢规则：20 秒里为维持目标净删 / 净插超过 25ms，加 20ms，最多 100ms；
 * 连着三个窗口都平稳，退 10ms。
 *
 * <p>声音 25 秒内晚到两次以上（{@link #late}），一次把存货加到盖得住这段时间最晚的那一次，总目标不超过
 * {@link #capUs}，进入 {@link #HOLDING}。这期间慢规则停用；多出来的延迟不切，不够的用变慢 2% 补，不插静音。
 * 连着 {@link #HOLD_US} 没有晚到才开始收（{@link #RELEASING}）：静音块跳过、有声音最多快 2%；收到一半又晚到就停在当时的深度。
 *
 * <p>收到哪里为止：不低于加深之前慢规则已经加到的量，也不低于这台手机平时就要的量（{@link #needAtLeast}）——真手机的声音平时就可能
 * 比采集晚八九十毫秒，硬收到基准会一直欠载。收着收着延迟不再往下走（{@link #STUCK_US}），说明已经到底了：停在当时的深度，
 * 回到平时，多出来的交给慢规则。
 *
 * <p>两种模式一套规则，只有基准和上限不同：low_latency 上限 {@link #CAP_US}，画面不等声音；quality 上限
 * {@link #QUALITY_CAP_US}，就是画面最多能跟着延后到的地方。quality 只晚到一次时不加深，由 {@link AudioPipeline} 的追回期处理；
 * 一加深追回期就结束，不会一边加深一边往回追。
 *
 * <p>除 {@link #extraUs()}、{@link #deepened()} 外只在播放线程调用。
 */
final class AudioCushion {
    static final int STEADY = 0;
    static final int HOLDING = 1;
    static final int RELEASING = 2;

    static final long CAP_US = 500000L;
    /** quality 的上限：平常 220ms，加上画面最多跟着多延后的 400ms（{@link AvFollowCap#MAX_US}）。 */
    static final long QUALITY_CAP_US = 620000L;
    /** 两次晚到相隔不超过这么久才加深；和 {@link #HOLD_US} 一样长：隔得更久的，加深了也会在下一次之前收掉。 */
    static final long TRIGGER_WINDOW_US = 25000000L;
    /** 连着的一串迟到算一次：离上一块迟到的不到这么久就并进去，免得一次停顿凑够两次。 */
    static final long SAME_STALL_US = 1000000L;
    /** 一串迟到拖得比这还久，就不是停了一下，是一直跟不上：后面的另算一次。 */
    static final long LONG_STALL_US = 3000000L;
    static final long HOLD_US = 25000000L;
    static final long MARGIN_US = 20000L;

    private static final long STEP_WINDOW_US = 20000000L;
    private static final long STEP_US = 20000L;
    private static final long STEP_MAX_US = 100000L;
    private static final int STEP_QUIET_WINDOWS = 3;
    /** 平时就要多留的量在这以内算平时（画面照常跟着声音）；再多就是一直跟不上，留在加深里，过一阵再看能不能收。 */
    private static final long USUAL_MAX_US = 150000L;
    /** 比目标多不到这么多就算收完。 */
    private static final double DONE_US = 3000;
    /** 收回时每隔这么久看一次：延迟降下去的不到删掉的一半，就是收不动了（边删边欠载）。 */
    static final long STUCK_US = 2000000L;
    /** 差这么点以内算没差。 */
    private static final double NEAR_US = 10000;

    private long capUs;
    /** 现在的基准目标延迟。 */
    private long baseUs;
    private volatile long extraUs;
    private volatile int phase = STEADY;

    /** 最近这次停顿、上一次停顿：开始时刻和晚了多少；时刻 0 = 没有。 */
    private long stallAtUs;
    private long stallLateUs;
    private long prevAtUs;
    private long prevLateUs;
    private long lastLateUs;
    private long releaseFromUs;
    /** 加深时要盖住的最晚那次。 */
    private long worstUs;
    /** 从这时起连着没有晚到。 */
    private long holdFromUs;
    /** 加深之前慢规则加到了多少。 */
    private long slowUs;
    /** 这台手机平时就要比基准多留多少。 */
    private long needUs;
    /** 保留去毛刺前的测量，来回切模式能按基准差还原。 */
    private long rawNeedUs = Long.MIN_VALUE;
    /** 收回时上次检查的时刻、那时的误差（NaN = 刚开始收）、之后删掉了多少。 */
    private long checkAtUs;
    private double checkErrUs;
    private long checkNetUs;

    private long windowStartUs;
    private long windowNetUs;
    private int quietWindows;

    AudioCushion() {
        this(CAP_US);
    }

    AudioCushion(long capUs) {
        this.capUs = capUs;
    }

    long capUs() {
        return capUs;
    }

    /** 比基准目标多留多少。 */
    long extraUs() {
        return extraUs;
    }

    int phase() {
        return phase;
    }

    /** 因为晚到加深了、还没收完。 */
    boolean deepened() {
        return phase != STEADY;
    }

    /** nowUs 报的那次晚到是不是新的一次（没有并进上一次）。 */
    boolean newStall(long nowUs) {
        return stallAtUs == nowUs;
    }

    /**
     * 晚到一次。
     *
     * @param lateUs     这一块比采集晚了多少才到
     * @param outUs      电视输出端最少要提前多久拿到声音
     * @param baseUs     基准目标延迟
     * @param measuredUs 现在实际的声音延迟
     * @return 加深了就返回要记的日志，否则 null
     */
    String late(long nowUs, long lateUs, long outUs, long baseUs, long measuredUs) {
        this.baseUs = baseUs;
        boolean same = stallAtUs != 0 && nowUs - lastLateUs < SAME_STALL_US && nowUs - stallAtUs < LONG_STALL_US;
        lastLateUs = nowUs;
        holdFromUs = nowUs;
        if (same) {
            stallLateUs = Math.max(stallLateUs, lateUs);
        } else {
            prevAtUs = stallAtUs;
            prevLateUs = stallLateUs;
            stallAtUs = nowUs;
            stallLateUs = lateUs;
        }
        boolean again = prevAtUs != 0 && stallAtUs - prevAtUs <= TRIGGER_WINDOW_US;
        if (phase == STEADY && !again) return null;
        long worst = again ? Math.max(stallLateUs, prevLateUs) : stallLateUs;
        long want = Math.min(capUs, worst + outUs + MARGIN_US) - baseUs;
        boolean stopped = phase == RELEASING;
        if (stopped) want = Math.max(want, Math.min(capUs, measuredUs) - baseUs);
        // 两次虽都迟到，但基准足够时不能停用慢规则、退出 quality 追回期。
        if (want <= 0 && extraUs == 0) return null;
        worstUs = Math.max(phase == HOLDING ? worstUs : 0, worst);
        if (phase == HOLDING && want <= extraUs) return null;
        if (phase == STEADY) slowUs = extraUs;
        phase = HOLDING;
        extraUs = Math.max(extraUs, want);
        return "声音又晚到 " + lateUs / 1000 + "ms，" + (stopped ? "不再收，存货停在 " : "存货加深到 ") + extraUs / 1000
                + "ms（目标音频延迟 " + (baseUs + extraUs) / 1000 + "ms）";
    }

    /**
     * 换模式：基准从 oldBaseUs 变成 newBaseUs，上限变成 newCapUs。加深着的存货总量不变，只有超过新上限才降下来；
     * 新上限更高、原来被上限压着没盖住的，补到盖得住。平时保留加量，收回时也守住手机平常所需的延迟，两者都受新上限约束。
     *
     * @param outUs 电视输出端最少要提前多久拿到声音
     * @return 总目标降低了多少（负数 = 升高），调用方按它换算手里的误差；平时返回 0，误差照原来的做法自己慢慢跟
     */
    long switchMode(long oldBaseUs, long newBaseUs, long newCapUs, long outUs) {
        capUs = newCapUs;
        baseUs = newBaseUs;
        if (rawNeedUs != Long.MIN_VALUE) needAtLeast(rawNeedUs + oldBaseUs - newBaseUs);
        long total = oldBaseUs + extraUs;
        long limit = Math.max(0, capUs - newBaseUs);
        slowUs = Math.min(slowUs, limit);
        if (phase == HOLDING) {
            long want = Math.max(total, worstUs + outUs + MARGIN_US);
            extraUs = Math.max(0, Math.min(limit, want - newBaseUs));
            if (extraUs == 0) reset();
        } else {
            // 基准降低时，已经收到手机所需深度的，不能再跟着基准往下收。
            long floor = phase == RELEASING ? Math.min(needUs, total - newBaseUs) : 0;
            extraUs = Math.min(Math.max(extraUs, floor), limit);
            if (phase == STEADY) return 0;
            checkErrUs = Double.NaN; // 两次检查必须相对同一目标
        }
        return total - (newBaseUs + extraUs);
    }

    /**
     * 声音断过、刚接上时：直接接着放的话延迟是 resumeUs。返回开头要跳过多少，让延迟不超过此刻允许的深度。
     * 本来就断着，在这里跳过不多出一处接缝。
     */
    long skipOnResume(long resumeUs, long targetUs) {
        return Math.max(0, resumeUs - (phase == HOLDING ? capUs : targetUs));
    }

    /** 平时要比基准多留多少才不欠载（Long.MIN_VALUE 表示还不知道）；收回和慢规则都不退到它以下。 */
    void needAtLeast(long overBaseUs) {
        rawNeedUs = overBaseUs;
        needUs = overBaseUs < NEAR_US ? 0 : overBaseUs; // 只差几毫秒是量出来的毛刺，照旧回到基准
    }

    /** 收回时收到比基准多多少为止；本来就没那么深的不往上加。 */
    private long releaseToUs() {
        return Math.min(extraUs, Math.max(slowUs, needUs));
    }

    /**
     * 每块调用。
     *
     * <p>开始收时目标一下降到 {@link #releaseToUs}，调用方要把手里的误差换算到新目标上，再按变速慢慢追。
     *
     * @param errUs   实际延迟比目标多多少（平滑后），NaN = 还不知道
     * @param netUs   这一块为维持目标删掉（正）或插入（负）了多少
     * @return 要记的日志，或 null
     */
    String tick(long nowUs, double errUs, long netUs) {
        if (phase == HOLDING) {
            if (nowUs - holdFromUs < HOLD_US) return null;
            if (needUs > USUAL_MAX_US && releaseToUs() > extraUs - NEAR_US) {
                holdFromUs = nowUs; // 一直就这么晚，没有可收的：过一阵再看
                return null;
            }
            phase = RELEASING;
            releaseFromUs = nowUs;
            extraUs = releaseToUs();
            checkErrUs = Double.NaN;
            return null; // 收完再记一行
        }
        if (phase == RELEASING) return release(nowUs, errUs, netUs);
        return step(nowUs, netUs);
    }

    private String release(long nowUs, double errUs, long netUs) {
        if (Double.isNaN(errUs)) return null;
        boolean done = errUs <= DONE_US;
        if (!done) {
            if (Double.isNaN(checkErrUs)) {
                checkAtUs = nowUs;
                checkErrUs = errUs;
                checkNetUs = 0;
                return null;
            }
            checkNetUs += netUs;
            if (nowUs - checkAtUs < STUCK_US) return null;
            boolean moving = checkErrUs - errUs >= Math.max(DONE_US, checkNetUs / 2.0);
            checkAtUs = nowUs;
            checkErrUs = errUs;
            checkNetUs = 0;
            if (moving) return null;
            done = errUs <= NEAR_US;
        }
        long ms = (nowUs - releaseFromUs) / 1000;
        if (done && extraUs > 0 && needUs > USUAL_MAX_US) {
            // 一直晚这么多，不是平时该有的：接着按加深算，过一阵再看能不能收
            phase = HOLDING;
            holdFromUs = nowUs;
            return "存货收到 " + extraUs / 1000 + "ms，声音一直就这么晚，先不再收，用了 " + ms + "ms";
        }
        if (!done) extraUs = Math.min(extraUs + (long) errUs + MARGIN_US, Math.max(extraUs, capUs - baseUs));
        slowUs = extraUs;
        reset();
        return done ? "声音连着 " + HOLD_US / 1000000L + " 秒没有晚到，存货已收回，还多留 " + extraUs / 1000 + "ms，用了 " + ms + "ms"
                : "存货收不下去了（再收就欠载），停在多留 " + extraUs / 1000 + "ms，用了 " + ms + "ms";
    }

    private String step(long nowUs, long netUs) {
        if (windowStartUs == 0) windowStartUs = nowUs;
        windowNetUs += netUs;
        if (nowUs - windowStartUs < STEP_WINDOW_US) return null;
        long net = Math.abs(windowNetUs);
        boolean cut = windowNetUs > 0;
        windowStartUs = nowUs;
        windowNetUs = 0;
        long limit = Math.min(STEP_MAX_US, capUs - baseUs);
        if (net > 25000L && extraUs < limit) {
            extraUs = Math.min(limit, extraUs + STEP_US);
            quietWindows = 0;
            return "20 秒内净" + (cut ? "删" : "插") + " " + net / 1000 + "ms 采样（疑似欠载或网络抖动），存货加深到 "
                    + extraUs / 1000 + "ms";
        }
        if (net > 10000L) quietWindows = 0;
        if (net <= 10000L && extraUs > 0 && Math.max(0, extraUs - 10000L) >= needUs && ++quietWindows >= STEP_QUIET_WINDOWS) {
            extraUs = Math.max(0, extraUs - 10000L);
            quietWindows = 0;
            return "音频平稳，存货回落到 " + extraUs / 1000 + "ms";
        }
        return null;
    }

    /** 换格式：晚到的记录和加深全部作废，回到加深之前（慢规则加的留着）。返回之前是不是加深着。 */
    boolean reset() {
        boolean was = deepened();
        // 先改量再改状态：控制线程随时会读，不能让它读到「没加深、却还多着几百毫秒」
        if (was) extraUs = slowUs;
        phase = STEADY;
        stallAtUs = 0;
        prevAtUs = 0;
        worstUs = 0;
        windowStartUs = 0;
        windowNetUs = 0;
        quietWindows = 0;
        return was;
    }
}
