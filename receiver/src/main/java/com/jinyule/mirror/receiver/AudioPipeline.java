package com.jinyule.mirror.receiver;

import android.os.Process;
import android.util.Log;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * 音频管线：队列 → 播放线程 → AudioTrack（PCM 16bit）。
 *
 * 控制量是"音频延迟" L = 某采样实际被听到的本机时刻 − 它的采集时刻（pts 换算到本机）。目标 L* 按模式取：
 * low_latency 取本机能稳定播放的最小值附近，quality 多留一些抗抖动余量（视频再按它延后对齐，见 {@link Session}）。
 *
 * 不再整块（10ms）丢弃或补静音——那样每次都是一下咔哒声。纠正分三档：
 * 1. |e| = |L 平滑值 − L*| 小于 3ms：原样写；
 * 2. 3ms ≤ |e| ≤ 60ms：把这一块的 480 个采样线性插值成 480±k 个（k ≤ 5，即变速 ≤ 1%，听不出来），逐渐拉回；
 * 3. |e| > 60ms（起播时缓冲必须先填满、断流后等）：做一次 5ms 交叉淡化的跳变，切掉或补上多出来的部分；
 * 只有积压超过 L* + 500ms 才整段丢弃队列里的块。
 *
 * 声音中断超过 {@link #RESYNC_GAP_US}（比如手机那边的采集重启）后来的第一块当新起点：重建输出，按这一块的采集时刻
 * 直接对到 L*，不沿用旧 track（欠载很久的 track 时间戳会偏几百毫秒，按它纠偏会先插一大段静音、再整段丢，DAY2 问题 D）。
 * 新 track 要等缓冲写满才开始放，所以先垫至少一整个缓冲的静音让它马上放；这样多出来的延迟从新来的声音开头整块跳过
 * （还没出声，听不出来），而不是放起来以后再切。
 *
 * 晚到（DAY2 音画拥塞）：采集时刻连续、只是送到得晚（网络短暂拥塞，相邻两块到达间隔超过 {@link #LATE_GAP_US}）时，
 * quality 模式下优先保证声音连续：多出来的延迟不超过 {@link #CATCHUP_MAX_US} 的部分不切，而是慢慢追回——静音块整块
 * 跳过（听不出来）、有声音的块最多变速 2%（{@link #CATCHUP_STRETCH_FRAMES}），视频按音频延后跟上（{@link Session} 的音画对齐），
 * 音画仍然对齐，代价是这几秒整体延迟高一些；超过 {@link #CATCHUP_MAX_US} 的部分照旧交叉淡化切掉（视频最多只能延后这么多）。
 * 晚到超过 {@link #RESYNC_GAP_US} 也照旧重建输出，但开头只跳过超出 {@link #CATCHUP_MAX_US} 的部分。
 * 采集时刻也断开的（助手被杀那种真断流）照旧当新起点。
 *
 * low_latency 延迟优先、视频不等音频：偶尔晚到一次，断过之后在刚接上的地方一次跳过多出来的部分，回到 L*。
 *
 * 两种模式下 25 秒内晚到两次以上，都把声音存货加深（{@link AudioCushion}），之后同样的停顿不再断。加深以后到收完之前，追回期
 * 不再进、已经在追的也停。low_latency 的视频照样不等，这一阵声音比画面晚；quality 的视频跟着一起延后。
 *
 * L 用 AudioTimestamp 估计（拿不到时用播放头位置 + 输出延迟），本机 HAL 一次取 4096 帧（约 85ms），
 * 估计值有锯齿，所以用 0.5 秒左右的指数平滑后再控制。
 */
final class AudioPipeline {
    private static final String TAG = "MirrorAudio";
    /**
     * 目标音频延迟的基准。本机 AudioFlinger 每 85ms 一次取走 4096 帧，track 里必须随时备着这么多，
     * 实测（Wi‑Fi，testsender）40 秒内欠载次数：150ms 2 次、180ms 1 次、200ms 0 次；每次欠载约 85ms 静音。
     */
    static final long LOW_LATENCY_TARGET_US = 200000L;
    static final long QUALITY_TARGET_US = 220000L;
    private static final long DEADBAND_US = 3000L;
    private static final long JUMP_THRESHOLD_US = 60000L;
    private static final long BACKLOG_DROP_US = 500000L;
    /** 相邻两块到达间隔或采集时刻断开超过这么久，就当新起点重新对齐。 */
    static final long RESYNC_GAP_US = 500000L;
    /** 新起点一次最多垫多少静音。 */
    private static final long MAX_PAD_US = 500000L;
    /** 新起点之后这么久内不测误差（新 track 头几次时间戳不准，真机上见过刚开始放就报 -78ms 而补静音）。 */
    private static final long RESYNC_SETTLE_US = 500000L;
    /**
     * 一块比一块晚的时候，断过以后等久一点再量：加上 {@link #RESUME_AVG_CHUNKS} 块要过 1 秒（{@link AudioCushion#SAME_STALL_US}），
     * 这时才切回去；又赶不上就算第二次。
     */
    private static final long MISSED_SETTLE_US = 800000L;
    private static final long CUT_WAIT_US = 3000000L;
    /** low_latency 一次要切这么多以上时整块跳过。 */
    private static final long SKIP_CUT_US = 100000L;
    /** 判晚到时，实际延迟比目标深的最多认这么多。 */
    private static final long DEEPER_OK_US = 30000L;
    /** 存货加深后，在断口上最多多等这么久补足；再多就靠变慢补。 */
    private static final long RESUME_PAD_MAX_US = 120000L;
    /** low_latency 声音断过再接上：{@link #RESYNC_SETTLE_US} 之后先取这么多块的平均，再决定怎么纠偏（只看一两块会切过头又补）。 */
    private static final int RESUME_AVG_CHUNKS = 30;
    /** 每块最多增减的采样数（480 个里的 5 个 ≈ 1% 变速）。 */
    private static final int MAX_STRETCH_FRAMES = 5;
    /** 晚到判定：相邻两块到达间隔超过这么久，而采集时刻差不超过 {@link #LATE_PTS_TOLERANCE_US}。 */
    static final long LATE_GAP_US = 150000L;
    static final long LATE_PTS_TOLERANCE_US = 30000L;
    /** 一块比一块晚的时候，隔这么久报一次。 */
    private static final long MISSED_EVERY_US = 200000L;
    /** 量「平时晚多少」看最近这么多秒：比 {@link AudioCushion#HOLD_US} 短一点，开始收的时候里面没有停顿。 */
    private static final int USUAL_SECONDS = 24;
    /** 同一次迟到里，比已经报过的又晚了这么多就再报。 */
    private static final long MISSED_WORSE_US = 10000L;
    /**
     * 存货加深着，比总上限还多出这么多才切一次，不到就慢慢收。断得短时 HAL 没放空，接上来会比估的深一个 HAL 延迟再加
     * 半个周期（约 130ms），这种不能切，不然一次停顿两处接缝。
     */
    private static final long OVER_CAP_CUT_US = 200000L;
    /** 晚到后慢慢追回：多出来的延迟最多留这么多（Session 的视频延后上限也是 400ms，再多音画就对不齐了）。 */
    static final long CATCHUP_MAX_US = 400000L;
    /** 慢慢追回时每块最多删的采样数（480 个里的 10 个 ≈ 2% 变速）。 */
    private static final int CATCHUP_STRETCH_FRAMES = 10;
    /** 晚到超出 {@link #CATCHUP_MAX_US} 不到这么多时不切，一样慢慢追。 */
    private static final long CATCHUP_CUT_MIN_US = 20000L;
    /** 误差超过这么多才算开始追（之后回到死区内就算追回了，追回期结束）。 */
    private static final long CATCHUP_START_US = 30000L;
    /** 追回期最长多久，过了还没追回就按平常的跳变处理。 */
    private static final long CATCHUP_WINDOW_US = 30000000L;
    /**
     * 晚到新起点开头少留这么多：新 track 的起播时刻、HAL 周期取数都有几十毫秒的出入，正好留满 {@link #CATCHUP_MAX_US}
     * 的话测出来常常超出一点、又切一刀（DAY2-review2 M2，接近真实时钟的单测里见过）。少留的部分在还没出声的开头跳过。
     */
    private static final long RESYNC_KEEP_MARGIN_US = 30000L;
    /** 峰值低于这个（约 -40dBFS）的块算静音块，追回时整块跳过。 */
    private static final int QUIET_PEAK = 330;
    /** 峰值不超过这个算全静音（补的静音是全零）。 */
    private static final int SILENT_PEAK = 4;
    /** 画面走视频层、跟着声音往回收的时候，隔这么多块才跳一个静音块（每秒约 100ms）：再快画面跟不上。 */
    private static final int SKIP_EVERY = 10;
    /** 晚到追回期里给画面用的延迟平滑得快一些：声音一下晚了几百毫秒，等 {@link #SMOOTH_ALPHA} 要一秒。 */
    private static final double FOLLOW_ALPHA = 0.2;
    /** 每增减 1 个采样对应的误差。 */
    private static final long US_PER_STRETCH_FRAME = 4000L;
    private static final double SMOOTH_ALPHA = 0.02;
    private static final int FADE_FRAMES = 240; // 5ms @48k

    interface Host {
        /** quality 模式下音频目标延迟更大（视频对齐到音频）。 */
        boolean isQualityMode();

        /** 走 MediaCodec 兜底管线且为 quality 时，视频以音频为主时钟（{@link PlayoutClock#setAudioMap}）。 */
        boolean audioIsMasterClock();

        /** 本条管线第一次把手机的音频真正写进了输出（只回调一次，播放线程里调用；A28 c 检视 M3）。 */
        void onAudioPlaying();
    }

    private static final class Format {
        final boolean supported;
        final int rate;
        final int channels;

        Format(boolean supported, int rate, int channels) {
            this.supported = supported;
            this.rate = rate;
            this.channels = channels;
        }
    }

    /** 队列里的标记：后面那一块晚到了，比采集晚 lateUs 才送到。 */
    private static final class Late {
        final long lateUs;
        /** 停顿以后一口气送来的；false = 没有明显停顿，一块比一块晚，已经赶不上播放。 */
        final boolean burst;
        /** 晚到的是全静音：照样要接好，但断了也听不见，不算进「要不要加深」。 */
        final boolean silent;
        /** 停顿以后头几块是静音，这是同一口气里第一块带声音、自己也晚到了的：前面已经接上了，只补算次数和深度。0 = 不是，否则是它的采集时刻。 */
        final long soundAtUs;

        Late(long lateUs, boolean burst, boolean silent) {
            this(lateUs, burst, silent, 0);
        }

        Late(long lateUs, boolean burst, boolean silent, long soundAtUs) {
            this.lateUs = lateUs;
            this.burst = burst;
            this.silent = silent;
            this.soundAtUs = soundAtUs;
        }
    }

    /** 到达和播放必须使用同一单调时钟。测试可以同步控制等待；生产只有这一种实现。 */
    static class Timing {
        long nowUs() { return Protocol.nowUs(); }
        Object poll(FrameQueue queue) throws InterruptedException { return queue.poll(100); }
        void sleep(long ms) throws InterruptedException { Thread.sleep(ms); }
    }

    private static final Timing SYSTEM = new Timing();
    private final Timing timing;
    private final Host host;
    private final Stats stats;
    private final PlayoutClock clock;
    private final AudioSink.Factory sinkFactory;
    /** PCM 录制目录（应用的 files/），null 表示不能录。 */
    private final File dumpDir;
    private final FrameQueue queue = new FrameQueue(300);
    private volatile boolean running;
    private Thread thread;
    /** 比基准目标多留多少（播放线程改，控制线程经 targetUs() 读）。 */
    private final AudioCushion cushion;
    private final long lowLatencyCapUs;
    private final long qualityCapUs;

    // 只在播放线程访问
    private Format format;
    private volatile AudioSink track;
    private boolean started;
    private long written;
    private int bytesPerFrame;
    private int bufferFrames;
    private volatile long halLatencyUs = 50000L;
    private final long[] ts = new long[2];
    private boolean timestampOk;
    private double smoothErrUs = Double.NaN;
    /** 声音断过再接上后已经平均了几块；到 {@link #RESUME_AVG_CHUNKS} 以后按平常的指数平滑。 */
    private int resumeAvg = RESUME_AVG_CHUNKS;
    /** 这一块前面有晚到的标记（low_latency）。 */
    private Late lateChunk;
    /** 停顿以后头一块是静音的那次：接上来的时刻、那时写到第几个采样、断了没有。 */
    private long headAtUs;
    private long headWritten;
    private boolean headBroke;
    private boolean lastQuality;
    private long startedAtUs;
    /** 这场投屏第一次有声音的时刻（重建输出不重新算）。 */
    private long firstStartedAtUs;
    /** 上一块的最后一帧，交叉淡化/插值衔接用。 */
    private short[] lastFrame = new short[2];
    private short[] work = new short[4096];
    private byte[] out = new byte[16384];
    /** 变速时放原样的一块；加深、收回时连着十几秒每块都变速，不每块新建。 */
    private short[] stretchSrc = new short[0];
    private long targetOverrideUs = -1;
    /** 跳变待切掉/待补上的帧数（可跨块）。 */
    private long pendingCutFrames;
    private long pendingInsertFrames;
    /** 跳变后这段时间内不再判断（等测量跟上）。 */
    private long holdUntilUs;
    private boolean fadeIn;
    /** 上一块交给 play 的本机时刻和它的采集结束时刻（新起点判断用；0 = 还没有）。 */
    private long lastChunkAtUs;
    private long lastPtsEndUs;
    /** 新起点：下一块先垫静音到目标延迟。 */
    private boolean resyncPad;
    /** 新起点垫了一整个缓冲后，新来的声音开头还要整块跳过多少帧（还没出声）。 */
    private long startSkipFrames;
    /** 新起点之后到这个时刻之前不测误差（见 {@link #RESYNC_SETTLE_US}）。 */
    private long settleUntilUs;
    /**
     * 晚到追回期（DAY2-review2 M2 的明确状态）：到这个时刻为止（0 = 不在追回期）。只在 {@link #resyncIfGap} 判出晚到时进入
     * （晚到又超过 500ms 的新起点也是这里进，不再等 {@link #padToTarget} 补上），重建 track、首次播放、队列处理都不清它；
     * 只有追回了（新起点稳定期过后误差回到死区内）、追回期到时、切到 low_latency、真断流（采集时刻也断开）和格式变化才退出。
     * 追回期里整段丢积压的门槛抬高 {@link #CATCHUP_MAX_US}，普通门槛不会抢先丢。
     */
    private long catchUpUntilUs;
    /** 这个追回期里已经在追（误差超过过 {@link #CATCHUP_START_US}）；之后误差回到死区内就算追回了。 */
    private boolean catchingUp;
    /** 这次新起点是晚到（采集时刻连续）：开头只跳过超出 {@link #CATCHUP_MAX_US} 的部分。 */
    private boolean resyncKeep;
    /** 2% / 1% 变速用的跨块相位连续插值（DAY2-review2 m1）。 */
    private final PhaseResampler resampler = new PhaseResampler();
    /** MediaCodec quality 下视频跟音频主时钟延后的上限（DAY2-review2 m2）；构造时建。 */
    private final AvFollowCap avCap;
    /** 连续写入出错的块数，达到 {@link #MAX_WRITE_ERRORS} 就重建 track。 */
    private int writeErrors;
    private static final int MAX_WRITE_ERRORS = 3;
    // 只在读线程访问：上一块到的时刻和它的采集结束时刻（晚到判断用；播放线程正写着缓冲时，那边看不出停顿有多长）
    private long lastArrivalUs;
    private long lastArrivalPtsEndUs;
    private int arrivalBytesPerSec = 48000 * 4;
    private long lastMissedUs;
    private long missedWorstUs;
    /** 上一块比采集晚多少到。 */
    private long lastArrivalLateUs;
    /**
     * 停顿以后头一块是静音、还没见到带声音的：它到的时刻（0 = 没有）、停顿之前最后一块晚多少、这次停顿到现在最多晚多少。
     * 分几截到、每截头一块都是静音的，前两个都认第一截的：后面几截之前的那一块自己就被憋住了，不能当平常。
     */
    private long silentHeadAtUs;
    private long silentHeadBaseUs;
    private long silentHeadLateUs;
    /** 最近每一秒里最晚的一块晚多少，循环存。 */
    private final long[] lateSeconds = new long[USUAL_SECONDS];
    private int lateSecondCount;
    private long lateSecondAtUs;
    private long lateSecondMaxUs;
    /** 这台手机的声音平时晚多少到（播放线程读）；负数 = 还没量够。 */
    private volatile long usualLateUs = -1;
    /** 上次跳静音块以后过了几块。 */
    private int sinceSkip = SKIP_EVERY;
    /** 给画面用的延迟：追回期里平滑得快的那个（NaN = 没在用）；刚接上、切过，还没量准时打算的深度（0 = 没有）。 */
    private double fastLateUs = Double.NaN;
    private long aimUs;
    private final boolean rawLog = AvFollow.rawLog();
    private int rawCount;
    private int rawTrack;
    /**
     * 声音最多晚到这么久还赶得上播放：目标延迟（实际更浅就按实际，更深最多多认 {@link #DEEPER_OK_US}）减去这台电视输出端的延迟。播放线程算、读线程用；这场刚开始放的
     * 3 秒里不判断。
     */
    private volatile long reachUs = Long.MAX_VALUE;
    /** 最近一块晚到「切回基准目标就会断」的时刻（读线程写）。 */
    private volatile long lastTightUs;
    /** low_latency 断过刚接上：到 {@link #settleUntilUs} 之前，又断了就接着等。这时的延迟（0 = 没在等）和每次等多久。 */
    private long resumeFloorUs;
    private long resumeSettleUs;
    /** 上次断过再接上的时刻。 */
    private long resumedAtUs;
    /** 调试对照：debug.mirror.audio_legacy=1 时用第四轮及以前的做法（待播超过 100ms 就整块丢），用来测改动前的杂音。 */
    private boolean legacy;

    // PCM 录制（调试：debug.mirror.audio_dump_s=N 录前 N 秒实际写进 AudioTrack 的数据）
    private FileOutputStream dump;
    private long dumpLimitBytes;
    private long dumpBytes;

    AudioPipeline(Host host, Stats stats, PlayoutClock clock, File dumpDir) {
        this(host, stats, clock, dumpDir, AudioSink.AudioTrackSink.FACTORY);
    }

    AudioPipeline(Host host, Stats stats, PlayoutClock clock, File dumpDir, AudioSink.Factory sinkFactory) {
        this(host, stats, clock, dumpDir, sinkFactory, SYSTEM);
    }

    AudioPipeline(Host host, Stats stats, PlayoutClock clock, File dumpDir, AudioSink.Factory sinkFactory, Timing timing) {
        this.timing = timing;
        this.host = host;
        this.stats = stats;
        this.clock = clock;
        this.dumpDir = BuildConfig.DEBUG ? dumpDir : null;
        this.sinkFactory = sinkFactory;
        long cap = parseLong(VideoPipeline.sysProp("debug.mirror.audio_cap_ms"), 0) * 1000L;
        this.lowLatencyCapUs = cap > 0 ? cap : AudioCushion.CAP_US;
        cap = parseLong(VideoPipeline.sysProp("debug.mirror.audio_cap_q_ms"), 0) * 1000L;
        this.qualityCapUs = cap > 0 ? cap : AudioCushion.QUALITY_CAP_US;
        this.cushion = new AudioCushion(lowLatencyCapUs);
        this.avCap = new AvFollowCap(stats, "视频跟音频主时钟延后",
                Math.max(AvFollowCap.MAX_US, qualityCapUs - QUALITY_TARGET_US));
    }

    /** 已经回调过 {@link Host#onAudioPlaying}（只在播放线程里读写）。 */
    private boolean playingReported;

    void start() {
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "镜投-音频");
        thread.start();
    }

    void stop() {
        running = false;
        queue.wakeAll();
        final AudioSink t = track;
        if (t != null) {
            // 系统媒体服务卡死时 pause 不返回：另起线程，最多等 1 秒，不然收不了尾、播放页回不去（第 58 节）
            Thread p = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        t.pause();
                    } catch (Exception ignored) {
                    }
                }
            }, "镜投-停声音");
            p.start();
            try {
                p.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        if (thread != null) {
            try {
                thread.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        queue.clear();
    }

    int queueSize() {
        return queue.size();
    }

    /** 当前模式下的目标音频延迟（微秒）。 */
    long targetUs() {
        if (targetOverrideUs > 0) return targetOverrideUs;
        return baseTargetUs() + cushion.extraUs();
    }

    /**
     * 给视频对齐用的声音延迟：errUs 是 {@link Stats#audioErrMs}。low_latency 下存货加深、收回的时候视频不跟着等，
     * 只按基准目标算。
     */
    long latencyForVideoUs(long errUs) {
        // 播放线程随时会改：加深先改状态、清掉先改量，所以读量的前后各看一次状态
        boolean deep = cushion.deepened();
        long us = targetUs() + errUs;
        return (deep || cushion.deepened()) && !host.isQualityMode() ? Math.min(us, baseTargetUs()) : us;
    }

    /** 不含加量的基准目标（视频跟音频延后的上限从这里算，加的量也算在 400ms 以内）。 */
    private long baseTargetUs() {
        if (targetOverrideUs > 0) return targetOverrideUs;
        return host.isQualityMode() ? QUALITY_TARGET_US : LOW_LATENCY_TARGET_US;
    }

    // ---------------- 读线程调用 ----------------

    void onFormat(KeyValues kv) {
        String enc = kv.get("encoding", Protocol.AUDIO_PCM_S16LE);
        int rate = kv.getInt("rate", 48000);
        int ch = kv.getInt("channels", 2);
        boolean ok = Protocol.AUDIO_PCM_S16LE.equals(enc) && rate >= 8000 && rate <= 96000 && (ch == 1 || ch == 2);
        Log.i(TAG, "AUDIO_FORMAT " + kv + (ok ? "" : "（不支持，忽略音频）"));
        lastArrivalUs = 0;
        lastMissedUs = 0;
        silentHeadAtUs = 0;
        if (ok) arrivalBytesPerSec = rate * ch * 2;
        offer(new Format(ok, rate, ch));
    }

    void enqueue(Message m) {
        stats.audioChunks.incrementAndGet();
        long now = timing.nowUs();
        long gap = now - lastArrivalUs;
        long ptsGap = m.ptsUs - lastArrivalPtsEndUs;
        long late = clock.hasOffset() ? now - clock.senderToLocal(m.ptsUs) : gap;
        boolean silent = isSilent(m);
        if (silentHeadAtUs != 0 && !stillHeldUp(now - silentHeadAtUs, late - silentHeadBaseUs, ptsGap)) {
            silentHeadAtUs = 0; // 这一口气完了，憋着的全是静音：断了也听不见，不算
        }
        if (lastArrivalUs != 0 && isLate(gap, ptsGap)) {
            missed(now, late); // 跟着一口气到的几块不另报
            offer(new Late(late, true, silent));
            if (!silent) {
                silentHeadAtUs = 0;
            } else if (silentHeadAtUs == 0) {
                silentHeadAtUs = now;
                silentHeadBaseUs = lastArrivalLateUs;
                silentHeadLateUs = late;
            } else {
                silentHeadLateUs = Math.max(silentHeadLateUs, late);
            }
        } else if (silentHeadAtUs != 0 && !silent) {
            silentHeadAtUs = 0;
            // 深度按整段停顿算：一口气到的，越靠后晚得越少，只看这一块就少算了静音头那么长
            long worst = Math.max(silentHeadLateUs, late);
            missed(now, worst);
            offer(new Late(worst, true, false, clock.senderToLocal(m.ptsUs)));
        } else if (lastArrivalUs != 0 && (isMissed(late, reachUs, ptsGap) && now - lastMissedUs > MISSED_EVERY_US
                || isMissed(late, missedWorstUs + MISSED_WORSE_US, ptsGap)
                && now - lastMissedUs < AudioCushion.SAME_STALL_US)) {

            missed(now, late);
            offer(new Late(late, false, silent));
        }
        if (late > LOW_LATENCY_TARGET_US - halLatencyUs) lastTightUs = now;
        if (!silent && clock.hasOffset()) countUsual(now, late);
        lastArrivalUs = now;
        lastArrivalLateUs = late;
        lastArrivalPtsEndUs = m.ptsUs + m.length * 1000000L / arrivalBytesPerSec;
        offer(m);
    }

    /**
     * 停顿以后的这一口气还没完：离头一块到不超过 {@link AudioCushion#SAME_STALL_US}，采集时刻连着，而且这一块自己也被憋住了
     * （比停顿之前多晚 {@link #LATE_GAP_US} 以上，和判晚到同一条线）。暂停以后重新放、换视频时，苹果端补的静音晚到，声音本身
     * 是准时的，不满足最后一条。
     */
    static boolean stillHeldUp(long sinceHeadUs, long extraLateUs, long ptsGapUs) {
        return sinceHeadUs < AudioCushion.SAME_STALL_US && Math.abs(ptsGapUs) <= LATE_PTS_TOLERANCE_US
                && extraLateUs > LATE_GAP_US;
    }

    /** 整块几乎全零。苹果端没声音可送时自己补静音，补的本来就晚一百多毫秒，不是网络的事。 */
    private static boolean isSilent(Message m) {
        byte[] p = m.payload;
        for (int i = m.offset, end = m.offset + m.length - 1; i < end; i += 2) {
            int v = (short) ((p[i] & 0xFF) | (p[i + 1] << 8));
            if (v > SILENT_PEAK || v < -SILENT_PEAK) return false;
        }
        return true;
    }

    /** 平时晚多少：每秒取最晚的一块，最近 {@link #USUAL_SECONDS} 秒里排在八成的那个，偶尔晚一下不算。 */
    private void countUsual(long now, long late) {
        if (lateSecondAtUs == 0) lateSecondAtUs = now;
        if (now - lateSecondAtUs >= 1000000L) {
            lateSeconds[lateSecondCount++ % USUAL_SECONDS] = lateSecondMaxUs;
            lateSecondAtUs = now;
            lateSecondMaxUs = 0;
            if (lateSecondCount >= USUAL_SECONDS) {
                long[] s = lateSeconds.clone();
                java.util.Arrays.sort(s);
                usualLateUs = s[USUAL_SECONDS * 4 / 5];
            }
        }
        lateSecondMaxUs = Math.max(lateSecondMaxUs, late);
    }

    /** 记下这次迟到到此为止最晚多少：断过以后没量准的那一会儿 reachUs 不能用，还在变晚就靠它接着报，报的都并进同一次。 */
    private void missed(long now, long late) {
        missedWorstUs = now - lastMissedUs < AudioCushion.SAME_STALL_US ? Math.max(missedWorstUs, late) : late;
        lastMissedUs = now;
    }

    /** 晚到：到达间隔大，采集时刻却是连着的。 */
    static boolean isLate(long arrivalGapUs, long ptsGapUs) {
        return arrivalGapUs > LATE_GAP_US && Math.abs(ptsGapUs) <= LATE_PTS_TOLERANCE_US;
    }

    /** 也算晚到：没有大的间隔（网速不够、抖动），可是采集时刻连着、来得已经赶不上播放。 */
    static boolean isMissed(long lateUs, long reachUs, long ptsGapUs) {
        return lateUs > reachUs && Math.abs(ptsGapUs) <= LATE_PTS_TOLERANCE_US;
    }

    private void offer(Object o) {
        if (queue.put(o)) return;
        int n = queue.dropAllFrames();
        stats.audioDropped.addAndGet(n);
        Log.w(TAG, "音频队列满，丢 " + n + " 块");
        queue.put(o);
    }

    // ---------------- 播放线程 ----------------

    private void loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        // 强制目标和旧版丢块仅供对照。正式包保留按机型调上限、正常自适应和音画统计。
        if (BuildConfig.DEBUG) {
            long dbg = parseLong(VideoPipeline.sysProp("debug.mirror.audio_target_ms"), -1);
            targetOverrideUs = dbg > 0 ? dbg * 1000L : -1;
            legacy = "1".equals(VideoPipeline.sysProp("debug.mirror.audio_legacy").trim());
            if (legacy) Log.w(TAG, "调试：使用旧的整块丢弃策略");
        }
        try {
            while (running) {
                Object o;
                try {
                    o = timing.poll(queue);
                } catch (InterruptedException e) {
                    break;
                }
                if (o == null) continue; // 断流：AudioTrack 自己放完后输出静音，来数据后按误差重新对齐
                try {
                    handle(o);
                } catch (RuntimeException e) {
                    // 任何异常都只丢掉当前输出、下一块重建，不让本场会话从此没有声音
                    Log.e(TAG, "音频播放出错，重建 AudioTrack 继续", e);
                    releaseTrackQuietly();
                    sleepQuietly(50);
                }
            }
        } finally {
            releaseTrackQuietly();
            if (BuildConfig.DEBUG) closeDump();
        }
    }

    private void handle(Object o) {
        if (o instanceof Format) {
            format = (Format) o;
            releaseTrack();
            catchUpUntilUs = 0;
            catchingUp = false;
            cushion.reset();
            return;
        }
        checkMode();
        if (o instanceof Late) {
            onLate((Late) o);
            return;
        }
        Message m = (Message) o;
        if (format == null) format = new Format(true, 48000, 2);
        if (!format.supported) {
            stats.audioDropped.incrementAndGet();
            return;
        }
        resyncIfGap(m);
        resumeAfterLate(m);
        if (track == null && !createTrack()) {
            stats.audioDropped.incrementAndGet();
            sleepQuietly(200);
            return;
        }
        play(m);
        // play() 里遇到格式变化或写错误时会释放 track
        AudioSink t = track;
        if (t != null) stats.audioHeadFrames = t.headFrames();
    }

    /** 换到 quality：加深的存货交给那边的追回期慢慢追，不切。 */
    private void checkMode() {
        boolean q = host.isQualityMode();
        if (q == lastQuality) return;
        lastQuality = q;
        lateChunk = null;
        if (targetOverrideUs > 0) return;
        long oldBase = q ? LOW_LATENCY_TARGET_US : QUALITY_TARGET_US;
        retarget(cushion.switchMode(oldBase, baseTargetUs(), q ? qualityCapUs : lowLatencyCapUs, outUs()));
        if (cushion.deepened()) {
            Log.i(TAG, "换模式：加深的存货留着，不切不断，目标音频延迟 " + targetUs() / 1000 + "ms");
        }
    }

    /** 目标低了 lowerUs：手里的误差换算到新目标上。 */
    private void retarget(long lowerUs) {
        smoothErrUs += lowerUs; // NaN 加什么都还是 NaN
    }

    private void onLate(Late l) {
        if (legacy || targetOverrideUs > 0) return;
        if (l.soundAtUs != 0) {
            onSoundAfterSilentHead(l);
            return;
        }
        if (l.burst && l.silent) {
            headAtUs = timing.nowUs();
            headWritten = written;
            headBroke = brokeAboveUs(l.lateUs) > targetUs() + (Double.isNaN(smoothErrUs) ? 0 : (long) smoothErrUs);
            Log.i(TAG, "停顿后头一块是静音，比采集晚 " + l.lateUs / 1000 + "ms：先不计");
        }
        long before = cushion.extraUs();
        long measured = targetUs() + (Double.isNaN(smoothErrUs) ? 0 : (long) smoothErrUs);
        String log = l.silent ? null : countLate(l, measured);
        if (host.isQualityMode() && !cushion.deepened()) {
            // 只晚到一次：不切，慢慢追回
            if (track != null && started) startCatchUp(l.lateUs);
            return;
        }
        // 存货加深了就不往回追，只听 AudioCushion 的
        catchUpUntilUs = 0;
        catchingUp = false;
        if (lateChunk == null || l.burst) lateChunk = l;
        if (log == null) return;
        retarget(before - cushion.extraUs());
        Log.i(TAG, log);
    }

    private String countLate(Late l, long measuredUs) {
        long now = timing.nowUs();
        String log = cushion.late(now, l.lateUs, outUs(), baseTargetUs(), measuredUs);
        if (log == null && !cushion.deepened() && cushion.newStall(now)) {
            Log.i(TAG, "声音晚到 " + l.lateUs / 1000 + "ms，记一次");
        }
        return log;
    }

    /**
     * 停顿以后头几块是静音，现在来了同一口气里带声音的：补算一次晚到。要加深的话趁还没出声补足——先少跳一点开头，不够再多等一下，
     * 都落在静音里，不多一处接缝。
     */
    private void onSoundAfterSilentHead(Late l) {
        long before = cushion.extraUs();
        long now = timing.nowUs();
        long measured = targetUs() + (Double.isNaN(smoothErrUs) ? 0 : (long) smoothErrUs);
        String log = countLate(l, measured);
        if (host.isQualityMode() && !cushion.deepened()) return; // 追回期在头一块那里已经进了
        catchUpUntilUs = 0;
        catchingUp = false;
        if (log == null) return;
        retarget(before - cushion.extraUs());
        Log.i(TAG, log + "，停顿后头几块是静音");
        if (track == null || !started || !clock.hasOffset()) return;
        // 照现在这样接下去，延迟是多少
        boolean resumed = now < settleUntilUs && aimUs > 0;
        if (!resumed && !headBroke) return; // 没断：靠变慢补
        long us = resumed ? aimUs
                : headAtUs + resumedUs(0, true) + (written - headWritten) * 1000000L / format.rate - l.soundAtUs;
        long shortUs = targetUs() - us;
        if (shortUs <= 0) return;
        long unskip = Math.min(startSkipFrames, shortUs * format.rate / 1000000L);
        startSkipFrames -= unskip;
        long keptUs = unskip * 1000000L / format.rate;
        long padUs = resumePadUs(shortUs - keptUs);
        pendingCutFrames = 0;
        pendingInsertFrames += padUs * format.rate / 1000000L;
        smoothErrUs = Double.NaN;
        resumeAvg = 0;
        resampler.reset();
        resumeSettleUs = RESYNC_SETTLE_US;
        settleUntilUs = now + resumeSettleUs;
        resumeFloorUs = us + keptUs + padUs;
        aimUs = resumeFloorUs;
        resumedAtUs = now;
    }

    /** quality 下只晚到一次：多出来的延迟不切，慢慢追回。 */
    private void startCatchUp(long lateUs) {
        if (catchUpUntilUs == 0) {
            Log.i(TAG, "声音晚到 " + lateUs / 1000 + "ms（采集时刻连续）：多出来的延迟不切，慢慢追回（最多留 "
                    + CATCHUP_MAX_US / 1000 + "ms）");
        }
        catchUpUntilUs = timing.nowUs() + CATCHUP_WINDOW_US;
    }

    /** 输出端每个周期整块取走，周期约是缓冲的一半：最坏要提前一个周期加 HAL 延迟拿到声音。 */
    private long outUs() {
        return halLatencyUs + periodUs();
    }

    /** 断过以后按 {@link AudioCushion} 的办法接：low_latency 一直是，quality 只在存货加深着时是（平时走追回期）。 */
    private boolean cushionRules() {
        return !host.isQualityMode() || cushion.deepened();
    }

    private long periodUs() {
        return format == null ? 0 : bufferFrames * 500000L / format.rate;
    }

    /**
     * 晚到的声音接上来（quality 只在存货加深着时走这里）：存货没盖住就已经断过了，在这里一次跳过多出来的部分（本来就断着，不多一处接缝），
     * 之后等测量稳了再纠偏。不等的话，断的时候误差是按旧时间戳算的，会切过头又补，一次停顿听到好几下。
     */
    private void resumeAfterLate(Message m) {
        Late late = lateChunk;
        if (late == null) return;
        lateChunk = null;
        if (track == null || !started || resyncPad || !clock.hasOffset()) return;
        long now = timing.nowUs();
        if (!late.burst && (now < settleUntilUs || startSkipFrames > 0)) return; // 刚处理过，还没量准
        long lateUs = now - clock.senderToLocal(m.ptsUs);
        long target = targetUs();
        if (brokeAboveUs(lateUs) <= target + (Double.isNaN(smoothErrUs) ? 0 : (long) smoothErrUs)) return; // 盖住了，没断
        long resumeUs = resumedUs(lateUs, late.burst);
        // 不是一口气送来的，后面的也还晚着：跳了马上又断，先让它自己变深，等测量稳了再说
        long skipUs = late.burst ? cushion.skipOnResume(resumeUs, target) : 0;
        startSkipFrames = skipUs * format.rate / 1000000L;
        if (late.burst) fadeIn = true;
        // 加深了、接上来还差一点：就在这处断口多等一下补足。只靠变慢补要好几秒，下次停顿又会断
        long padUs = resumePadUs(target - resumeUs);
        pendingCutFrames = 0;
        pendingInsertFrames = padUs * format.rate / 1000000L;
        smoothErrUs = Double.NaN;
        resumeAvg = 0;
        resampler.reset();
        resumeSettleUs = late.burst ? RESYNC_SETTLE_US : MISSED_SETTLE_US;
        settleUntilUs = now + resumeSettleUs;
        resumeFloorUs = resumeUs - skipUs + padUs;
        aimUs = resumeFloorUs;
        resumedAtUs = now;
        if (late.burst) Log.i(TAG, "声音断过、刚接上：延迟约 " + resumeUs / 1000 + "ms，"
                + (padUs > 0 ? "再等 " + padUs / 1000 + "ms 补足存货" : "开头跳过 " + skipUs / 1000 + "ms"));
    }

    /**
     * 晚到 lateUs 的声音，实际延迟不到多少就断了。输出端每个周期取一次，正好赶上哪一段说不准：平时按平均算；存货加深着时
     * 只认肯定断了的，没断却当断了会白白多补一段静音。
     */
    private long brokeAboveUs(long lateUs) {
        return lateUs + halLatencyUs + (cushion.phase() == AudioCushion.HOLDING ? 0 : periodUs() / 2);
    }

    /**
     * 断过以后晚到 lateUs 的声音接上来，实际延迟是多少。5.0 真电视断声时混音端不往 HAL 送东西，HAL 放空了，接上来就少等
     * 这一段；一口气到的、加深以后都按放空算，不然跳多了又要补，或者补不够、下次停顿还会断。
     */
    private long resumedUs(long lateUs, boolean burst) {
        return lateUs + periodUs() / 2 + (burst || cushion.phase() == AudioCushion.HOLDING ? 0 : halLatencyUs);
    }

    /** 存货加深着、断口接上来离目标还差 shortUs：在断口上补多少。 */
    private long resumePadUs(long shortUs) {
        if (cushion.phase() != AudioCushion.HOLDING) return 0;
        return Math.max(0, Math.min(RESUME_PAD_MAX_US, shortUs));
    }

    /** 断过刚接上、还没量准的时候又断了：接着等，等到不再断才量。 */
    private void extendSettle(long now, long captureLocal) {
        if (resumeFloorUs == 0) return;
        if (now >= settleUntilUs) {
            resumeFloorUs = 0;
            return;
        }
        // 输出缓冲还有一个周期以上就没断：这一块只是在队列里等着写
        if (written - track.headFrames() >= bufferFrames / 2 || brokeAboveUs(now - captureLocal) <= resumeFloorUs + 10000L) return;
        long us = resumedUs(now - captureLocal, false);
        long padUs = resumePadUs(targetUs() - us);
        pendingInsertFrames += padUs * format.rate / 1000000L;
        resumeFloorUs = us + padUs;
        aimUs = resumeFloorUs;
        settleUntilUs = now + resumeSettleUs;
    }

    /** low_latency：断过还没量准，或者已经量出偏差、马上要一次切完，都不整段丢。 */
    private boolean waitForOneCut(long now) {
        return resumeAvg < RESUME_AVG_CHUNKS || cutTooEarly(now) || smoothErrUs > JUMP_THRESHOLD_US;
    }

    /** 现在切回目标马上又会断：声音还没追上来。最多等 {@link #CUT_WAIT_US}，一直追不上就切，再断就算第二次晚到。 */
    private boolean cutTooEarly(long now) {
        return !host.isQualityMode() && now - lastTightUs < 300000L && now - resumedAtUs < CUT_WAIT_US;
    }

    /** 声音断开太久：丢掉旧 track 和纠偏状态，这一块按新起点处理（见类说明）。 */
    private void resyncIfGap(Message m) {
        long now = timing.nowUs();
        int bpf = 2 * format.channels;
        long durUs = (long) (m.length / bpf) * 1000000L / format.rate;
        long arrivalGap = now - lastChunkAtUs;
        long ptsGap = m.ptsUs - lastPtsEndUs;
        boolean gap = lastChunkAtUs != 0 && (arrivalGap > RESYNC_GAP_US || Math.abs(ptsGap) > RESYNC_GAP_US);
        boolean late = lastChunkAtUs != 0 && arrivalGap > LATE_GAP_US && Math.abs(ptsGap) <= LATE_PTS_TOLERANCE_US
                && host.isQualityMode() && !legacy && !cushion.deepened();
        lastChunkAtUs = now;
        lastPtsEndUs = m.ptsUs + durUs;
        if (late && track != null && started) startCatchUp(arrivalGap);
        // 存货加深着：大半停顿盖住了，输出没断多久，时间戳还能用，不重建（重建一定断一下）
        if (gap && lateChunk != null && cushion.deepened() && Math.abs(ptsGap) <= LATE_PTS_TOLERANCE_US
                && arrivalGap - cushion.extraUs() <= RESYNC_GAP_US) gap = false;
        if (!gap) keepDepthOverHole(ptsGap);
        if (!gap || legacy || track == null || !started) return;
        resyncKeep = late;
        catchingUp = false;
        // 晚到：追回期上面已经进了（或续上了），新起点不清它；真断流不是晚到，退出追回期
        if (!late) catchUpUntilUs = 0;
        // 加深着又晚到：不垫多余的静音，只跳过超出存货的部分
        if (lateChunk != null && cushion.deepened()) resyncKeep = true;
        // 真断流也不清存货：网络堵得手机自己丢掉一段时也是这样。真停了一阵再来的，过了 25 秒没有晚到自己会收
        Log.i(TAG, "声音中断 " + arrivalGap / 1000 + "ms（采集时刻差 " + ptsGap / 1000
                + "ms），这一块当新起点：重建输出，直接垫到目标延迟" + (late ? "（晚到：开头只跳过超出 "
                + CATCHUP_MAX_US / 1000 + "ms 的部分）" : ""));
        releaseTrack();
        pendingCutFrames = 0;
        pendingInsertFrames = 0;
        startSkipFrames = 0;
        resumeFloorUs = 0;
        holdUntilUs = 0;
        smoothErrUs = Double.NaN;
        resampler.reset();
        resyncPad = true;
        stats.audioResyncs.incrementAndGet();
    }

    /**
     * 网太堵时手机会自己丢掉一小段声音（采集时刻跳一截，不到重建输出的程度）：直接接着放的话，丢多少存货就少多少，后面又盖不住。
     * 存货加深着就在这个缺口里等够，这里本来就缺一段，不多一处断口。
     */
    private void keepDepthOverHole(long holeUs) {
        if (holeUs <= LATE_PTS_TOLERANCE_US || holeUs > RESYNC_GAP_US || cushion.phase() != AudioCushion.HOLDING
                || legacy || track == null || !started || Double.isNaN(smoothErrUs)) return;
        long padUs = (long) Math.max(0, Math.min(holeUs, holeUs - smoothErrUs));
        pendingInsertFrames += padUs * format.rate / 1000000L;
        smoothErrUs -= holeUs - padUs;
    }

    private void releaseTrackQuietly() {
        try {
            releaseTrack();
        } catch (RuntimeException e) {
            Log.w(TAG, "释放 AudioTrack 出错", e);
            track = null;
            started = false;
            written = 0;
        }
    }

    private boolean createTrack() {
        AudioSink t = sinkFactory.create(format.rate, format.channels);
        if (t == null) return false;
        track = t;
        bytesPerFrame = 2 * format.channels;
        bufferFrames = t.bufferFrames();
        halLatencyUs = t.halLatencyUs();
        started = false;
        written = 0;
        smoothErrUs = Double.NaN;
        // 新 track 开始放之前拿不到可靠的听到时刻（还在等缓冲写满），不能沿用旧 track 的「时钟可用」去判整段丢积压
        timestampOk = false;
        resampler.reset();
        lastFrame = new short[format.channels];
        Log.i(TAG, "AudioTrack 已创建 rate=" + format.rate + " ch=" + format.channels + " 缓冲=" + bufferFrames
                + " 帧（" + bufferFrames * 1000L / format.rate + "ms） 输出延迟估计=" + halLatencyUs / 1000
                + "ms 目标音频延迟=" + targetUs() / 1000 + "ms");
        if (BuildConfig.DEBUG) openDump();
        rawTrack++;
        return true;
    }

    private void releaseTrack() {
        reachUs = Long.MAX_VALUE;
        AudioSink t = track;
        track = null;
        writeErrors = 0;
        if (t != null) {
            try {
                t.pause();
                t.flush();
            } catch (Exception ignored) {
            }
            t.release();
        }
        started = false;
        written = 0;
        headBroke = false; // 记的是旧输出写了多少，新输出从 0 数起，不能再拿来算；新输出自己会垫到目标
        clock.clearAudioMap();
    }

    private void play(Message m) {
        int ch = format.channels;
        int frames = m.length / bytesPerFrame;
        if (frames <= 0) return;
        if (!started) {
            track.play();
            started = true;
            startedAtUs = timing.nowUs();
        }
        if (resyncPad) {
            resyncPad = false;
            padToTarget(m, ch);
        }
        if (startSkipFrames > 0) {
            if (startSkipFrames >= frames) {
                startSkipFrames -= frames;
                stats.audioFramesDropped.addAndGet(frames);
                return;
            }
            startSkipFrames = 0; // 不足一块的余数交给微调
        }
        if (legacy) {
            long head = track.headFrames();
            long pendingUs = (written - head) * 1000000L / format.rate;
            long maxPendingUs = head == 0 ? bufferFrames * 1000000L / format.rate + 20000L : 100000L;
            if (pendingUs > maxPendingUs) {
                stats.audioDropped.incrementAndGet();
                return;
            }
            decode(m, frames, ch);
            writeWork(frames, ch, true);
            if (clock.hasOffset()) {
                stats.audioLatencyMs = (int) ((timing.nowUs() + pendingUs + halLatencyUs - clock.senderToLocal(m.ptsUs)) / 1000L);
            }
            return;
        }
        long now = timing.nowUs();
        long target = targetUs();
        boolean haveClock = clock.hasOffset();
        long captureLocal = clock.senderToLocal(m.ptsUs);
        long hear = estimateHearLocal(written, now);
        long rawL = hear - captureLocal;

        // 积压过大（如网络卡顿后一下涌来）：整段丢弃，只在这种情况下丢整块。晚到追回期里本来就留着最多
        // CATCHUP_MAX_US 的多余延迟，门槛相应抬高，丢也只丢到留着的那一档
        extendSettle(now, captureLocal);
        long keepUs = catchUpUntilUs != 0 || cushion.deepened() ? CATCHUP_MAX_US : 0;
        if (haveClock && rawL > target + keepUs + BACKLOG_DROP_US && timestampOk
                && (!cushionRules() || !waitForOneCut(now))) {
            int n = 1;
            while (queue.size() > 0 && rawL - n * 10000L > target + keepUs + 50000L) {
                try {
                    Object o = queue.poll(0);
                    if (o instanceof Format) {
                        format = (Format) o;
                        releaseTrack();
                        cushion.reset();
                        return;
                    }
                    if (o instanceof Late) {
                        onLate((Late) o);
                        continue;
                    }
                    // 自己丢的，不是手机那边断流：不然下一块又当新起点重建输出，多一处接缝
                    if (o instanceof Message && cushionRules()) {
                        Message d = (Message) o;
                        lastPtsEndUs = d.ptsUs + d.length / bytesPerFrame * 1000000L / format.rate;
                    }
                } catch (InterruptedException e) {
                    return;
                }
                n++;
            }
            stats.audioDropped.addAndGet(n);
            stats.audioBacklogDrops.incrementAndGet();
            Log.w(TAG, "音频积压 " + rawL / 1000 + "ms，整段丢弃 " + n + " 块");
            smoothErrUs = Double.NaN;
            fadeIn = true;
            resampler.reset();
            return;
        }

        // 平滑误差。播放头动起来之前（缓冲首次填满前）估计值不可靠，不参与控制
        boolean playing = track.headFrames() > 0;
        boolean cutting = resumeAvg < RESUME_AVG_CHUNKS && (pendingCutFrames > 0 || pendingInsertFrames > 0);
        if (haveClock && playing && now >= settleUntilUs && !cutting) {
            double err = rawL - target;
            double alpha = resumeAvg < RESUME_AVG_CHUNKS ? 1.0 / ++resumeAvg : SMOOTH_ALPHA;
            smoothErrUs = Double.isNaN(smoothErrUs) ? err : smoothErrUs + (err - smoothErrUs) * alpha;
        }
        decode(m, frames, ch);
        sinceSkip++;
        int outFrames = frames;
        boolean dropQuiet = false;
        if (catchUpUntilUs != 0 && (now > catchUpUntilUs || !host.isQualityMode()
                || (catchingUp && now >= settleUntilUs && !Double.isNaN(smoothErrUs) && smoothErrUs < DEADBAND_US))) {
            if (catchingUp) Log.i(TAG, now > catchUpUntilUs ? "晚到追回期到了，按平常纠偏" : "晚到多出来的延迟已追回");
            catchUpUntilUs = 0;
            catchingUp = false;
        }
        if (!Double.isNaN(smoothErrUs) && pendingCutFrames == 0 && pendingInsertFrames == 0 && now >= holdUntilUs
                && resumeAvg >= RESUME_AVG_CHUNKS) {
            double e = smoothErrUs;
            int phase = cushion.phase();
            // 存货加深着：比目标深不收（收要等连着一阵没有晚到），除非超过总上限
            if (phase == AudioCushion.HOLDING && e > 0) e = Math.max(0, e - Math.max(0, cushion.capUs() - target));
            boolean soft = phase == AudioCushion.RELEASING || phase == AudioCushion.HOLDING && e <= OVER_CAP_CUT_US;
            boolean gentle = (catchUpUntilUs != 0 || soft) && e > 0;
            if (gentle && !soft && e > CATCHUP_START_US) catchingUp = true;
            if (gentle && !soft && e > CATCHUP_MAX_US + CATCHUP_CUT_MIN_US) {
                // 晚到太多：超出能留的部分照旧切掉，余下的慢慢追回
                long jumpFrames = (long) (e - CATCHUP_MAX_US) * format.rate / 1000000L;
                pendingCutFrames += jumpFrames;
                stats.audioJumps.incrementAndGet();
                holdUntilUs = now + 300000L;
                Log.i(TAG, String.format(java.util.Locale.US, "声音晚到 %.0fms，超出 %dms 的 %dms 切掉（交叉淡化），余下慢慢追回",
                        e / 1000, CATCHUP_MAX_US / 1000, jumpFrames * 1000 / format.rate));
                smoothErrUs -= jumpFrames * 1e6 / format.rate;
            } else if (gentle && e >= DEADBAND_US) {
                if (isQuiet(frames, ch) && e >= frames * 1e6 / format.rate && maySkipQuiet(phase)) {
                    // 静音块整块跳过：听不出来
                    dropQuiet = true;
                    sinceSkip = 0;
                    smoothErrUs -= frames * 1e6 / format.rate;
                } else {
                    int k = (int) Math.min(CATCHUP_STRETCH_FRAMES, Math.round(e / US_PER_STRETCH_FRAME));
                    if (k == 0) k = 1;
                    outFrames = frames - k;
                    smoothErrUs -= k * 1e6 / format.rate;
                }
            } else if (soft && e <= -DEADBAND_US) {
                // 存货还不够深：变慢补上，不插静音。差 10ms 以上一直用满 2%，赶在下次停顿前补完
                int k = (int) Math.max(1, Math.min(CATCHUP_STRETCH_FRAMES, Math.round(-e / 1000)));
                outFrames = frames + k;
                smoothErrUs += k * 1e6 / format.rate;
            } else if (e > JUMP_THRESHOLD_US && cutTooEarly(now)) {
                // 等它追上来再一次切完
            } else if (Math.abs(e) > JUMP_THRESHOLD_US) {
                // 大偏差：一次性跳变（交叉淡化），然后重新平滑
                long jumpFrames = (long) (Math.abs(e) - 10000L) * format.rate / 1000000L;
                if (e > 0) {
                    // 音频太晚：从本块起丢掉 jumpFrames 帧（可能跨块，余下的在后续块里丢）
                    pendingCutFrames += jumpFrames;
                } else {
                    pendingInsertFrames += jumpFrames;
                }
                stats.audioJumps.incrementAndGet();
                holdUntilUs = now + 300000L;
                Log.i(TAG, String.format(java.util.Locale.US, "音频延迟偏差 %.0fms（目标 %dms），%s %dms（交叉淡化）",
                        e / 1000, target / 1000, e > 0 ? "切掉" : "补上", jumpFrames * 1000 / format.rate));
                smoothErrUs = Double.NaN;
                aimUs = target;
                if (cushionRules() && now - startedAtUs > 3000000L) {
                    resumeAvg = 0;
                    if (e > SKIP_CUT_US) {
                        // 一块块地切要切很久，听着像快放：整块跳过，只有一处接缝
                        pendingCutFrames = 0;
                        startSkipFrames = jumpFrames;
                        fadeIn = true;
                        resampler.reset();
                    }
                }
            } else if (Math.abs(e) >= DEADBAND_US) {
                int k = (int) Math.min(MAX_STRETCH_FRAMES, Math.round(Math.abs(e) / US_PER_STRETCH_FRAME));
                if (k == 0) k = 1;
                outFrames = e > 0 ? frames - k : frames + k;
                // 已经纠正的部分立即计入，避免平滑滞后导致过冲
                smoothErrUs += (e > 0 ? -k : k) * 1e6 / format.rate;
            }
        }
        boolean measured = now - startedAtUs >= 3000000L && now >= settleUntilUs && resumeAvg >= RESUME_AVG_CHUNKS
                && !Double.isNaN(smoothErrUs);
        if (firstStartedAtUs == 0) firstStartedAtUs = now;
        // 还没量准就按目标算。比目标深的最多认 DEEPER_OK_US：刚断过的时候深好几百毫秒，那会儿盖得住，追回去还是要断；
        // 声音平时就晚的手机实际比目标深几十毫秒，偶尔再晚一点其实没断，不能算
        reachUs = now - firstStartedAtUs < 3000000L ? Long.MAX_VALUE
                : target + (measured ? (long) Math.min(DEEPER_OK_US, smoothErrUs) : 0) - halLatencyUs;
        long before = stats.audioFramesDropped.get() - stats.audioFramesInserted.get();
        if (dropQuiet) {
            outFrames = 0;
            stats.audioFramesDropped.addAndGet(frames);
            resampler.reset();
        } else if (pendingCutFrames > 0) {
            resampler.passThrough(work, frames, ch);
            outFrames = cut(frames, ch);
        } else if (pendingInsertFrames > 0) {
            resampler.passThrough(work, frames, ch);
            outFrames = insert(frames, ch);
        } else if (outFrames != frames) {
            int planned = outFrames;
            outFrames = resample(frames, outFrames, ch);
            // 相位带到下一块，实际帧数和计划的最多差 1：按实际的计
            smoothErrUs -= (planned - outFrames) * 1e6 / format.rate;
            if (outFrames < frames) stats.audioFramesDropped.addAndGet(frames - outFrames);
            else stats.audioFramesInserted.addAndGet(outFrames - frames);
        } else {
            resampler.passThrough(work, frames, ch);
        }
        // 起播后 3 秒内的对齐不计入存货的调整
        if (now - startedAtUs > 3000000L) {
            long net = stats.audioFramesDropped.get() - stats.audioFramesInserted.get() - before;
            boolean deep = cushion.deepened();
            long extra = cushion.extraUs();
            long usual = usualLateUs;
            cushion.needAtLeast(usual < 0 ? Long.MIN_VALUE : usual + outUs() - baseTargetUs());
            String log = cushion.tick(now, smoothErrUs, net * 1000000L / format.rate);
            if (deep) retarget(extra - cushion.extraUs());
            if (log != null) Log.i(TAG, log);
        }
        if (fadeIn && outFrames > 0) {
            applyFadeIn(outFrames, ch);
            fadeIn = false;
        }
        // 写之前就报：写会一直等到输出有空，画面正等着这个数
        if (haveClock && outFrames > 0) {
            long follow = followLatencyUs(rawL, now);
            clock.putAudioLatency(m.ptsUs, follow);
            // 调试：采集时刻、从第几个采样开始写、报给画面的延迟、最近一次系统时间戳（第几个采样在什么时刻响），事后可以独立再算
            if (rawLog && rawCount++ % 5 == 0) {
                Log.i(AvFollow.RAW_TAG, "声 " + captureLocal + " " + written + " " + follow + " " + ts[0] + " " + ts[1] / 1000 + " " + rawTrack);
            }
        }
        writeWork(outFrames, ch, true);
        if (haveClock) {
            int lat = (int) (rawL / 1000L);
            stats.audioLatencyMs = lat;
            if (host.audioIsMasterClock()) {
                // 视频跟着音频走，但比正常目标最多晚 400ms（和视频层管线的延后上限一样，DAY2-review2 m2）
                long base = baseTargetUs();
                long follow = avCap.apply(rawL - base, now);
                clock.setAudioMap(hear - m.ptsUs - Math.max(0, rawL - base - follow), now);
            } else {
                clock.clearAudioMap();
            }
        }
        stats.audioTargetMs = (int) (targetUs() / 1000);
        stats.audioErrMs = Double.isNaN(smoothErrUs) ? 0 : (int) Math.round(smoothErrUs / 1000);
        stats.audioDeepMs = cushion.phase() == AudioCushion.HOLDING ? (int) (cushion.extraUs() / 1000)
                : cushion.phase() == AudioCushion.RELEASING ? Math.max(0, stats.audioErrMs) : 0;
    }

    /**
     * 新起点（刚重建的 track、什么都还没写）：按这一块的采集时刻算出它现在写进去会在多久后被听到。新 track 要等缓冲写满
     * 才开始放（AudioFlinger 的 FS_FILLING），垫得比一个缓冲少的话真正开始放的时刻会被后来的声音拖后、延迟超过目标，
     * 放起来以后还得切。所以垫 max（到目标差的那段，一整个缓冲）的静音，让它马上开始放；垫多了的部分从接下来的声音开头
     * 整块跳过（{@link #startSkipFrames}）。拿不到时钟就不垫，交给平常的纠偏。这一块之后淡入。
     *
     * <p>晚到（采集时刻连续，{@link #resyncKeep}）时多出来的延迟留下不超过 {@link #CATCHUP_MAX_US} 的部分慢慢追回，
     * 只跳过超出的部分。队列里没被跳过的晚到声音够填满缓冲时少垫（不垫）；不够时照样垫满一整个缓冲——队列里的声音
     * 正是开头要跳过的那段，不能算进填缓冲（DAY2-review2 M2）。
     */
    private void padToTarget(Message m, int ch) {
        boolean keep = resyncKeep;
        resyncKeep = false;
        if (!clock.hasOffset()) return;
        long now = timing.nowUs();
        settleUntilUs = now + RESYNC_SETTLE_US;
        long target = targetUs();
        long rawL = estimateHearLocal(written, now) - clock.senderToLocal(m.ptsUs);
        long bufUs = (long) bufferFrames * 1000000L / format.rate;
        // 垫 P、开头跳过 S 之后延迟是 rawL + P - S，要它等于目标（晚到时再多留 keep）；同时新 track 要马上开始放：
        // AudioFlinger 要写进去的帧数 ≥ 缓冲帧数才放（按毫秒取整少 1 帧都不行），写进去的是垫的 P 加上队列里没被跳过的部分。
        // 原来晚到时把队列里的声音全算进填缓冲，而它们正是开头要跳过的那段：真机 s3 只垫 140ms，新 track 要等跳过之后的声音
        // 来了才凑满，晚开始放约 110ms，按旧门槛整段丢了两次（DAY2-review2 M2）。
        long keepUs = keep && !cushionRules() ? CATCHUP_MAX_US - RESYNC_KEEP_MARGIN_US : 0;
        aimUs = target + keepUs;
        long d = (target + keepUs - rawL) * format.rate / 1000000L; // P - S（帧）
        long maxPad = MAX_PAD_US * format.rate / 1000000L;
        long pad;
        long skip;
        long queued = (queue.size() + 1L) * (m.length / bytesPerFrame);
        if (keep && d + queued >= bufferFrames) {
            // 队列里的晚到声音够填满缓冲：少垫、少跳
            skip = Math.max(0, -d);
            pad = d + skip;
        } else {
            pad = Math.max(bufferFrames, d);
            skip = pad - d;
        }
        if (pad > maxPad) {
            pad = maxPad;
            skip = Math.max(0, pad - d);
        }
        int frames = (int) pad;
        long padUs = pad * 1000000L / format.rate;
        long skipUs = skip * 1000000L / format.rate;
        fadeIn = true;
        if (frames > 0) {
            int n = frames * ch;
            if (work.length < n) work = new short[n];
            java.util.Arrays.fill(work, 0, n, (short) 0);
            java.util.Arrays.fill(lastFrame, (short) 0);
            // 垫的是静音：不算「接上了手机的声音」，等第一块真声音写出去才回调（DAY2 检视 Minor 4）
            writeWork(frames, ch, false);
            stats.audioFramesInserted.addAndGet(frames);
        }
        startSkipFrames = skip;
        Log.i(TAG, "新起点垫静音 " + padUs / 1000 + "ms（缓冲 " + bufUs / 1000 + "ms），开头跳过 " + skipUs / 1000
                + "ms，到目标音频延迟 " + target / 1000 + "ms" + (keepUs > 0 ? "（晚到：多出来的最多留 " + keepUs / 1000
                + "ms 慢慢追回）" : ""));
    }

    /** 画面走视频层时要跟着声音一起往回收，静音块不能一口气全跳掉。 */
    private boolean maySkipQuiet(int phase) {
        return !host.isQualityMode() || host.audioIsMasterClock() || phase == AudioCushion.HOLDING || sinceSkip >= SKIP_EVERY;
    }

    /** 这一块听到时比采集晚多少，给画面对齐用：平时用平滑过的；刚接上、还没量准时用打算的深度。 */
    private long followLatencyUs(long rawL, long now) {
        long target = targetUs();
        if (Double.isNaN(smoothErrUs)) {
            fastLateUs = Double.NaN;
            return aimUs > 0 ? aimUs : rawL;
        }
        double slow = target + smoothErrUs;
        if (catchUpUntilUs == 0 || !timestampOk || now < settleUntilUs) {
            fastLateUs = Double.NaN;
            return (long) slow;
        }
        // 刚晚到：断过再接上，一下就深了几百毫秒，从量到的开始
        if (Double.isNaN(fastLateUs)) fastLateUs = Math.abs(rawL - slow) > CATCHUP_START_US ? rawL : slow;
        else fastLateUs += (rawL - fastLateUs) * FOLLOW_ALPHA;
        return (long) fastLateUs;
    }

    /** work[] 里这一块的峰值低于 {@link #QUIET_PEAK}。 */
    private boolean isQuiet(int frames, int ch) {
        int n = frames * ch;
        for (int i = 0; i < n; i++) {
            int v = work[i];
            if (v > QUIET_PEAK || v < -QUIET_PEAK) return false;
        }
        return true;
    }

    /** 把消息里的 PCM 解成 work[]（交错 short）。 */
    private void decode(Message m, int frames, int ch) {
        int n = frames * ch;
        if (work.length < n + 64 * ch) work = new short[(n + 64 * ch) * 2];
        byte[] p = m.payload;
        int o = m.offset;
        for (int i = 0; i < n; i++) {
            work[i] = (short) ((p[o] & 0xFF) | (p[o + 1] << 8));
            o += 2;
        }
    }

    /** frames 帧 → 约 outFrames 帧（跨块相位连续，见 {@link PhaseResampler}），结果写回 work[]，返回实际帧数。 */
    private int resample(int frames, int outFrames, int ch) {
        if (stretchSrc.length < frames * ch) stretchSrc = new short[frames * ch];
        System.arraycopy(work, 0, stretchSrc, 0, frames * ch);
        if (work.length < (outFrames + 2) * ch) work = new short[(outFrames + 2) * ch * 2];
        return resampler.process(stretchSrc, frames, outFrames, ch, work);
    }

    /**
     * 切掉 pendingCutFrames（通常留下 FADE_FRAMES 帧做淡化；短块留一半，单帧直接切掉）。
     * 切口处交叉淡化：原本紧接着要播的 work[j] 淡出，切口后的 work[c+j] 淡入。返回剩余帧数。
     */
    private int cut(int frames, int ch) {
        int c = (int) Math.min(pendingCutFrames, frames > FADE_FRAMES ? frames - FADE_FRAMES : frames - frames / 2);
        if (c <= 0) return frames;
        pendingCutFrames -= c;
        stats.audioFramesDropped.addAndGet(c);
        int remain = frames - c;
        int fade = Math.min(FADE_FRAMES, remain);
        for (int j = 0; j < remain; j++) {
            for (int k = 0; k < ch; k++) {
                int v = work[(c + j) * ch + k];
                if (j < fade) {
                    double g = (double) j / fade;
                    v = (int) Math.round(work[j * ch + k] * (1 - g) + v * g);
                }
                work[j * ch + k] = (short) v;
            }
        }
        return remain;
    }

    /** 在本块前补 pendingInsertFrames 帧（从上一块末样本淡出到 0，再淡入本块）。 */
    private int insert(int frames, int ch) {
        // 要补的一次补完：分几块补的话，中间夹着一小截一小截的声音，听着是碎的
        int add = (int) Math.min(pendingInsertFrames, MAX_PAD_US * format.rate / 1000000L);
        pendingInsertFrames -= add;
        stats.audioFramesInserted.addAndGet(add);
        int total = add + frames;
        if (work.length < total * ch) {
            short[] w = new short[total * ch * 2];
            System.arraycopy(work, 0, w, 0, frames * ch);
            work = w;
        }
        System.arraycopy(work, 0, work, add * ch, frames * ch);
        int fade = Math.min(FADE_FRAMES, add);
        for (int j = 0; j < add; j++) {
            double g = j < fade ? 1.0 - (double) j / fade : 0.0;
            for (int k = 0; k < ch; k++) work[j * ch + k] = (short) Math.round(lastFrame[k] * g);
        }
        int fin = Math.min(FADE_FRAMES, frames);
        for (int j = 0; j < fin; j++) {
            double g = (double) j / fin;
            for (int k = 0; k < ch; k++) {
                int idx = (add + j) * ch + k;
                work[idx] = (short) Math.round(work[idx] * g);
            }
        }
        return total;
    }

    private void applyFadeIn(int frames, int ch) {
        int fin = Math.min(FADE_FRAMES, frames);
        for (int j = 0; j < fin; j++) {
            double g = (double) j / fin;
            for (int k = 0; k < ch; k++) work[j * ch + k] = (short) Math.round(work[j * ch + k] * g);
        }
    }

    /** @param sound 写的是手机的声音（不是垫的静音）：第一次写出去时回调 {@link Host#onAudioPlaying}。 */
    private void writeWork(int frames, int ch, boolean sound) {
        if (frames <= 0) return;
        int bytes = frames * ch * 2;
        if (out.length < bytes) out = new byte[bytes * 2];
        for (int i = 0; i < frames * ch; i++) {
            short v = work[i];
            out[2 * i] = (byte) v;
            out[2 * i + 1] = (byte) (v >> 8);
        }
        for (int k = 0; k < ch; k++) lastFrame[k] = work[(frames - 1) * ch + k];
        int done = 0;
        int err = 0;
        while (done < bytes && running) {
            int n = track.write(out, done, bytes - done);
            if (n <= 0) {
                err = n;
                break;
            }
            done += n;
        }
        written += done / bytesPerFrame;
        if (err < 0) {
            // 例如 mediaserver 重启后旧 track 失效（ERROR_DEAD_OBJECT）：连续几块都写不进去就重建
            if (++writeErrors >= MAX_WRITE_ERRORS) {
                Log.w(TAG, "AudioTrack 连续 " + writeErrors + " 块写入出错（" + err + "），重建");
                releaseTrack();
                return;
            }
        } else if (done > 0) {
            writeErrors = 0;
        }
        if (sound && done > 0 && !playingReported) {
            playingReported = true;
            host.onAudioPlaying();
        }
        if (BuildConfig.DEBUG && dump != null) {
            try {
                dump.write(out, 0, done);
                dumpBytes += done;
                if (dumpBytes >= dumpLimitBytes) closeDump();
            } catch (IOException e) {
                closeDump();
            }
        }
    }

    /** 估计第 frame 个采样（自 play 起）被听到的本机时刻（微秒）。 */
    private long estimateHearLocal(long frame, long nowUs) {
        try {
            if (track.timestamp(ts) && ts[0] > 0) {
                long tsUs = ts[1] / 1000L;
                if (nowUs - tsUs < 1000000L) {
                    if (!timestampOk) Log.i(TAG, "AudioTimestamp 可用");
                    timestampOk = true;
                    return tsUs + (frame - ts[0]) * 1000000L / format.rate;
                }
            }
        } catch (Exception ignored) {
        }
        long head = track.headFrames();
        if (head > 0) timestampOk = true;
        return nowUs + (frame - head) * 1000000L / format.rate + halLatencyUs;
    }

    // ---------------- PCM 录制（调试） ----------------

    private void openDump() {
        closeDump();
        long secs = parseLong(VideoPipeline.sysProp("debug.mirror.audio_dump_s"), 0);
        if (secs <= 0) return;
        try {
            File dir = dumpDir;
            if (dir == null || (!dir.exists() && !dir.mkdirs())) return;
            File f = new File(dir, "audio_dump.pcm");
            dump = new FileOutputStream(f, false);
            dumpLimitBytes = secs * format.rate * bytesPerFrame;
            dumpBytes = 0;
            Log.i(TAG, "录制写入 AudioTrack 的 PCM " + secs + " 秒 → " + f);
        } catch (IOException e) {
            Log.w(TAG, "打开 PCM 录制文件失败", e);
            dump = null;
        }
    }

    private void closeDump() {
        if (dump == null) return;
        try {
            dump.close();
        } catch (IOException ignored) {
        }
        Log.i(TAG, "PCM 录制结束，" + dumpBytes + " 字节");
        dump = null;
    }

    private static long parseLong(String s, long def) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private void sleepQuietly(long ms) {
        if (ms <= 0) return;
        try {
            timing.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
