package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.Protocol;

import java.util.ArrayDeque;

/**
 * 拥塞控制（DESIGN.md 第 6 节）。纯 Java，不依赖 Android，所有方法加锁，可在任意线程调用。
 *
 * <p>核心量是"网络积压时延" netDelay：收到 RECV_REPORT 时，找出第一条还没被对端读到的消息
 * （按 已发送字节 - RECV_REPORT.bytes 定位），它的发送时刻距现在多久。没有积压时它约等于 RTT；
 * 链路或路由器缓存积压时它直接反映积压了多少毫秒，不依赖码率换算，也不受报告间隔（100ms）影响。
 * 另外 RECV_REPORT 本身断档（超过 500ms 没收到）也按拥塞处理。
 *
 * <ul>
 *   <li>low_latency：netDelay 超过 150ms+RTT 或报告断档 500ms → 停发视频（含关键帧），下调码率；
 *       积压降到 50ms+RTT 以下后请求同步帧，从新关键帧恢复；平稳 2s 后每秒上调码率。</li>
 *   <li>quality 下调：netDelay 超过 250ms+RTT 并持续 500ms 才下调码率（一次很快消退的尖峰不算）。</li>
 *   <li>quality 停发：超过 1s+RTT（或断档 2s）才停发视频。</li>
 *   <li>quality 回升：平稳 4s 后每 2s 小幅上调；可信下调（非应用受限）后 60 秒内画面在动、链路平稳时，
 *       先每秒 +15% 回到下调前码率的 80%，再小幅试探。都受容量天花板约束。</li>
 *   <li>单次下调不低于当前的 0.7 倍（low_latency 或链路容量估计可信时 0.5 倍）；码率已在估计容量以下时不再降。</li>
 *   <li>应用受限（实发明显低于目标）时不用接收速率估链路容量，这期间的下调在链路平稳后直接恢复
 *       （10 秒内有效，受天花板限制）。</li>
 *   <li>例外：积压连续几次报告都在上涨、且对端一直稳定接收（链路容量真的降了）时，按这几次报告测得的接收速率下调，
 *       不受应用受限判定和单次下限约束，quality 下天花板只压 5 秒（其他 15 秒）。quality 下只有预测积压会很快冲高
 *       （{@link #Q_RISE_PEAK_MS}）才不等持续期立即下调；low_latency 下在进入拥塞时使用（2 个样本即可）。</li>
 *   <li>音频不丢，除非积压超过 1s。</li>
 * </ul>
 */
final class CongestionController {
    interface Actions {
        void setVideoBitrate(int bps);

        void requestKeyFrame();

        /** 拥塞状态变化等事件（用于日志）。 */
        void onEvent(String msg);
    }

    /** 1920×1080 框、30fps 时两种模式的默认视频码率（DESIGN 第 6 节）；其他帧率/分辨率按 {@link #defaultVideoBps} 换算。 */
    static final int LOW_LATENCY_DEFAULT_BPS = 8_000_000;
    static final int QUALITY_DEFAULT_BPS = 12_000_000;
    static final int MIN_BPS = 1_000_000;
    /** 48k 立体声 s16 = 1.536Mbps，加上每 10ms 一个 16 字节头。 */
    static final int AUDIO_BPS = 1_536_000 + 100 * 16 * 8;

    // 阈值（毫秒）
    static final long LL_CONGEST_MS = 150;
    static final long LL_RECOVER_MS = 50;
    static final long LL_REPORT_GAP_MS = 500;
    static final long Q_DECREASE_MS = 250;
    /** quality：积压超过 Q_DECREASE_MS 要持续这么久才下调（一次很快消退的尖峰不算，DESIGN 允许约 1s 在途）。 */
    static final long Q_DECREASE_HOLD_MS = 500;
    /**
     * 单次下调后码率不低于当前的这个倍数。默认 0.7；low_latency（拥塞时视频停发，收敛要快）和
     * "链路容量估计可信"（非应用受限、有链路全程忙的样本）时放宽到 0.5。
     */
    static final double MAX_STEP_DOWN = 0.7;
    static final double MAX_STEP_DOWN_FAST = 0.5;
    /** 实发速率低于目标（视频码率 + 音频）的这个比例，就算应用受限（画面静止，编码器用不满码率）。 */
    static final double APP_LIMITED_FRACTION = 0.7;
    /**
     * 积压"持续上涨"的判定（DESIGN 第 6 节 C1）：连续 RISE_REPORTS 次报告积压每次都涨了至少 RISE_MIN_STEP_MS，
     * 且这几个区间链路全程忙、对端一直在稳定接收（每个区间都不低于 STEADY_MIN_RECV_BPS）——这是链路容量
     * 真的降到发送速率以下的特征，这几个区间的接收速率就是新的链路容量。电视端读线程卡顿、Wi-Fi 省电造成的
     * 短暂积压期间对端几乎读不走数据（真机 12-17 19:12:47 约 229kbps），不满足"稳定接收"。
     */
    static final int RISE_REPORTS = 3;
    /**
     * low_latency 进入拥塞时只要这么多个上涨样本就用测得的容量：拥塞阈值 150ms+RTT 骤降后三四次报告就到，
     * 骤降后第一个区间通常还不算"链路全程忙"，要求 3 个会经常拿不到，退回逐级下调、每级再拥塞一次（复检 L1）。
     */
    static final int LL_RISE_REPORTS = 2;
    static final long RISE_MIN_STEP_MS = 10;
    static final long STEADY_MIN_RECV_BPS = 1_000_000;
    /** quality：积压持续上涨且预测峰值（{@link #predictedPeakMs}）超过这个值（再加 RTT）才不等持续期立即下调。 */
    static final long Q_RISE_PEAK_MS = 400;
    /**
     * 容量天花板时长：由"链路全程忙"区间估出的 15 秒；quality 下由"积压持续上涨"（只有几百毫秒样本）估出的 5 秒
     * （复检第三节）。low_latency 仍用 15 秒：它每秒 +15% 回升、没有"快速回升又撞上就只慢速试探"的保护，
     * 5 秒天花板会让容量一直差时每 5 秒多撞一次拥塞（CcSim 6M→4M：2 次 → 4 次）。
     */
    static final long CEILING_US = 15_000_000;
    static final long RISING_CEILING_US = 5_000_000;
    /** quality 快速回升目标的有效期（从记下它的那次可信下调算起），过期后只慢速试探（复检 L2）。 */
    static final long FAST_RECOVER_VALID_US = 60_000_000;
    /** {@link #decrease} 的 risingBps 参数：没有"积压持续上涨"测得的容量。 */
    private static final long NO_RISING_CAPACITY = -1;
    /**
     * quality 可信下调之后的快速回升：画面在动（不应用受限）且链路平稳时，先每秒 +15% 回到下调前码率的
     * 这个比例，再按每 2 秒 +5% 慢速试探。仍受容量天花板约束。
     */
    static final double FAST_RECOVER_FRACTION = 0.8;
    /** 应用受限期间下调的码率，超过这么久没恢复就作废（之后按正常的慢速回升）。 */
    static final long PROVISIONAL_VALID_US = 10_000_000;
    static final long Q_CONGEST_MS = 1000;
    static final long Q_RECOVER_MS = 300;
    static final long Q_REPORT_GAP_MS = 2000;
    static final long AUDIO_DROP_MS = 1000;
    /** 本地发送队列里排队超过这个时长的视频帧直接丢（low_latency / quality）。 */
    static final long LL_STALE_MS = 150;
    static final long Q_STALE_MS = 1000;

    private final Actions actions;
    private String mode;
    private long capBps;
    private int lowLatencyDefaultBps;
    private int qualityDefaultBps;
    private boolean audioOn;
    /** HELLO_ACK / CAPS 的总码率上限（<=0 未给出），setAudioOn 时重算视频上限用。 */
    private long maxBitrate;
    private int bitrate;

    private long sentBytes;
    /** 已写出但未被确认的消息：{结束偏移, 开始写的时刻 us}。 */
    private final ArrayDeque<long[]> sendLog = new ArrayDeque<>();
    private long ackedBytes;
    private final ArrayDeque<long[]> ackHistory = new ArrayDeque<>();
    /** {时刻, 累计已发送字节}，和 ackHistory 同一时间窗，用来判断链路是否已跑满。 */
    private final ArrayDeque<long[]> sendHistory = new ArrayDeque<>();
    /**
     * "链路全程忙"的报告区间：{结束时刻, 区间内对端读走的字节, 区间时长 us}。
     * 区间开始时的积压量大于区间内读走的量，说明整段时间都有数据等着送，这段的接收速率才是链路容量。
     */
    private final ArrayDeque<long[]> busySamples = new ArrayDeque<>();
    /**
     * 最近连续"积压上涨 + 稳定接收"的报告区间：{区间内对端读走的字节, 区间时长 us, 区间内积压涨了多少 ms}，
     * 最多保留 5 个。
     */
    private final ArrayDeque<long[]> riseSamples = new ArrayDeque<>();
    private long prevReportDelayMs = -1;
    private final long startUs;
    private long lastReportUs = -1;
    private long netDelayUs;
    /** 基准 RTT：本连接里观测到的最小 RTT（上限 100ms）。不能用最新样本——
     * 本端发出的 PING 排在积压数据后面，拥塞时测出的 RTT 会大到几百毫秒，把阈值一起带宽。 */
    private long rttUs = 20_000;
    private long minRttUs = Long.MAX_VALUE;
    /** 链路跑满时估出的视频码率天花板，到期前码率回升不超过它（减少锯齿式反复拥塞）。 */
    private long ceilingBps = Long.MAX_VALUE;
    private long ceilingUntilUs;

    private boolean congested;
    private boolean waitingForKey = true;
    private long lastDecreaseUs;
    /** 上次下调码率时的积压（ms）：积压还在明显上涨就不等冷却期，继续下调。 */
    private long lastDecreaseDelayMs;
    private long lastIncreaseUs;
    /** quality 快速回升的目标（可信下调前码率 × FAST_RECOVER_FRACTION），0 表示没有。 */
    private long fastRecoverBps;
    /** fastRecoverBps 的有效期。 */
    private long fastRecoverUntilUs;
    /** 上次下调之后做过快速回升：再撞上拥塞说明下调前的码率确实过高，之后只慢速试探。 */
    private boolean fastStepSinceDecrease;
    private long lastKeyRequestUs;
    private long calmSinceUs = -1;
    /** quality 下积压超过下调阈值的起始时刻，-1 表示当前没超过。 */
    private long slowSinceUs = -1;
    /**
     * 应用受限期间做的下调是"没被流量证明过"的：链路平稳后允许直接恢复到这个码率（即使仍是静止画面）。
     * 0 表示没有待恢复的下调。
     */
    private int provisionalRestoreBps;
    /** provisionalRestoreBps 的有效期（最后一次应用受限下调后 PROVISIONAL_VALID_US）。 */
    private long provisionalUntilUs;
    /** 最近一次丢视频帧的时刻：本端丢帧（拥塞停发、等关键帧）造成的低发送速率不算应用受限。 */
    private long lastVideoDropUs = Long.MIN_VALUE / 2;

    private long droppedVideo;
    private long droppedAudio;
    private long congestionEvents;

    /**
     * @param initialSentBytes 握手阶段已经写出的字节数（前导 + HELLO），保证和对端的 bytes 计数口径一致
     * @param maxBitrate       HELLO_ACK.maxBitrate（总码率上限），<=0 表示未给出
     */
    CongestionController(Actions actions, String mode, long maxBitrate, boolean audioOn, long initialSentBytes,
                         long nowUs) {
        this(actions, mode, maxBitrate, LOW_LATENCY_DEFAULT_BPS, QUALITY_DEFAULT_BPS, audioOn, initialSentBytes, nowUs);
    }

    /**
     * @param lowLatencyDefaultBps / qualityDefaultBps 两种模式的默认（最高）视频码率，见 {@link #defaultVideoBps}
     */
    CongestionController(Actions actions, String mode, long maxBitrate, int lowLatencyDefaultBps,
                         int qualityDefaultBps, boolean audioOn, long initialSentBytes, long nowUs) {
        this.actions = actions;
        this.lowLatencyDefaultBps = lowLatencyDefaultBps;
        this.qualityDefaultBps = qualityDefaultBps;
        this.audioOn = audioOn;
        this.maxBitrate = maxBitrate;
        this.capBps = videoCap(maxBitrate, audioOn);
        this.sentBytes = initialSentBytes;
        this.ackedBytes = 0;
        this.startUs = nowUs;
        this.mode = mode;
        this.bitrate = modeMaxBps();
    }

    // ---------------- 模式与码率 ----------------

    synchronized void setMode(String newMode, long nowUs) {
        if (newMode.equals(mode)) return;
        mode = newMode;
        int target = modeMaxBps();
        if (congested || netDelayUs / 1000 > recoverMs()) target = Math.min(target, bitrate);
        setBitrate(target);
        calmSinceUs = -1;
        lastIncreaseUs = nowUs;
        provisionalRestoreBps = 0;
        fastRecoverBps = 0;
    }

    private static long videoCap(long maxBitrate, boolean audioOn) {
        long cap = maxBitrate > 0 ? maxBitrate - (audioOn ? AUDIO_BPS : 0) : Long.MAX_VALUE;
        return Math.max(MIN_BPS, cap);
    }

    /**
     * 电视端能力变化（CAPS）、用户换清晰度：更新总码率上限和两种模式的默认码率。
     * <ul>
     *   <li>上限变低（1080p 换成 720p）：只降不升，取新上限和当前码率里小的，之后按正常回升走。网络慢时码率早就在新上限
     *       以下，跳上去只会马上又堵住，而用户换 720p 正是为了不卡。应用受限时临时压下来的（见
     *       {@link #provisionalRestoreBps}）不算网络慢，按压之前的码率比；回升要用的记录都留着，好网络上不会变慢。</li>
     *   <li>上限不变或变高（换回 1080p）：当前码率顶着旧上限的直接到新上限，临时压低的同样按压之前的码率算；低于旧上限的是
     *       被网络压下来的，码率不动，按正常回升走，否则慢网上会先堵一两秒。拥塞中或积压未消退时都不往上调。</li>
     * </ul>
     */
    synchronized void setCaps(long maxBitrate, int lowLatencyDefaultBps, int qualityDefaultBps, long nowUs) {
        int oldMax = modeMaxBps();
        this.maxBitrate = maxBitrate;
        this.capBps = videoCap(maxBitrate, audioOn);
        this.lowLatencyDefaultBps = lowLatencyDefaultBps;
        this.qualityDefaultBps = qualityDefaultBps;
        int target = modeMaxBps();
        boolean backlog = congested || netDelayUs / 1000 > recoverMs();
        long now = bitrate;
        if (!backlog && nowUs < provisionalUntilUs && provisionalRestoreBps > now) {
            long restore = nowUs < ceilingUntilUs ? Math.min(provisionalRestoreBps, ceilingBps) : provisionalRestoreBps;
            now = Math.max(now, restore);
        }
        if (target < oldMax) {
            if (now > bitrate) provisionalRestoreBps = 0;
            setBitrate((int) Math.min(target, now));
        } else if (!backlog && now >= oldMax) {
            setBitrate(target);
            provisionalRestoreBps = 0;
            fastRecoverBps = 0;
        }
        calmSinceUs = -1;
        lastIncreaseUs = nowUs;
    }

    /**
     * 声音开关变化（A28 c 中途接上声音、A20 切换提交时按当前状态对齐）：给音频预留 / 释放 {@link #AUDIO_BPS}。
     * 打开时当前码率超过新的视频上限就立即降到上限；关闭时不主动上调（按正常回升走）。
     */
    synchronized void setAudioOn(boolean on) {
        if (on == audioOn) return;
        audioOn = on;
        capBps = videoCap(maxBitrate, on);
        int max = modeMaxBps();
        if (bitrate > max) setBitrate(max);
    }

    synchronized boolean audioOn() {
        return audioOn;
    }

    synchronized String mode() {
        return mode;
    }

    synchronized int bitrate() {
        return bitrate;
    }

    /** 当前模式下的视频码率上限。 */
    synchronized int modeMaxBps() {
        int def = isLowLatency() ? lowLatencyDefaultBps : qualityDefaultBps;
        return (int) Math.max(MIN_BPS, Math.min(def, capBps));
    }

    /**
     * 按电视端给的编码上限（maxFps、maxSize 框）换算默认视频码率：以 1920×1080@30 为基准（low_latency 8Mbps、
     * quality 12Mbps），按"像素率的 0.6 次方"缩放，取 0.5Mbps 的整数倍。帧率翻倍时帧间相关性更强，
     * 每帧需要的比特更少，所以不是线性放大。结果：1080p60 为 12 / 18Mbps，720p60 为 7.5 / 11Mbps，720p30 为 5 / 7.5Mbps。
     * 总码率上限（maxBitrate）由构造函数里的 capBps 另外限制。
     */
    static int defaultVideoBps(boolean lowLatency, int fps, int boxLong, int boxShort) {
        double ratio = (double) boxLong * boxShort / (1920.0 * 1080.0) * Math.max(1, fps) / 30.0;
        double base = lowLatency ? LOW_LATENCY_DEFAULT_BPS : QUALITY_DEFAULT_BPS;
        long bps = Math.round(Math.min(120, base * Math.pow(ratio, 0.6) / 500_000.0)) * 500_000L;
        return (int) Math.max(MIN_BPS, Math.min(60_000_000L, bps));
    }

    private boolean isLowLatency() {
        return !Protocol.MODE_QUALITY.equals(mode);
    }

    private void setBitrate(int bps) {
        if (bps == bitrate) return;
        bitrate = bps;
        actions.setVideoBitrate(bps);
    }

    // ---------------- 发送侧记账 ----------------

    /** 每写出一条消息（含控制消息）后调用。 */
    synchronized void onSent(int wireBytes, long sendStartUs) {
        sentBytes += wireBytes;
        sendLog.addLast(new long[] {sentBytes, sendStartUs});
    }

    synchronized void onRttSample(long rtt) {
        if (rtt <= 0) return;
        minRttUs = Math.min(minRttUs, rtt);
        rttUs = Math.min(minRttUs, 100_000);
    }

    /** 收到 RECV_REPORT。 */
    synchronized void onReport(long bytes, long nowUs) {
        // 写线程记账可能稍晚于对端回报。超出的量不能拿来确认下一次写入。
        if (bytes > ackedBytes) ackedBytes = Math.min(sentBytes, bytes);
        while (!sendLog.isEmpty() && sendLog.peekFirst()[0] <= ackedBytes) sendLog.pollFirst();
        netDelayUs = sendLog.isEmpty() ? 0 : Math.max(0, nowUs - sendLog.peekFirst()[1]);
        lastReportUs = nowUs;
        if (!ackHistory.isEmpty() && !sendHistory.isEmpty()) {
            long[] prevAck = ackHistory.peekLast();
            long[] prevSent = sendHistory.peekLast();
            long dt = nowUs - prevAck[0];
            long delivered = ackedBytes - prevAck[1];
            long backlogAtStart = prevSent[1] - prevAck[1];
            boolean busy = dt >= 50_000 && dt <= 500_000 && backlogAtStart - delivered > 1500;
            if (busy) {
                busySamples.addLast(new long[] {nowUs, delivered, dt});
            }
            long delayMs = netDelayUs / 1000;
            boolean steady = busy && bitsPerSecond(delivered, dt) >= STEADY_MIN_RECV_BPS;
            if (steady && prevReportDelayMs >= 0 && delayMs >= prevReportDelayMs + RISE_MIN_STEP_MS) {
                riseSamples.addLast(new long[] {delivered, dt, delayMs - prevReportDelayMs});
                if (riseSamples.size() > 5) riseSamples.pollFirst();
            } else {
                riseSamples.clear();
            }
        }
        prevReportDelayMs = netDelayUs / 1000;
        while (!busySamples.isEmpty() && nowUs - busySamples.peekFirst()[0] > 2_000_000) busySamples.pollFirst();
        ackHistory.addLast(new long[] {nowUs, ackedBytes});
        while (ackHistory.size() > 2 && nowUs - ackHistory.peekFirst()[0] > 1_500_000) ackHistory.pollFirst();
        sendHistory.addLast(new long[] {nowUs, sentBytes});
        while (sendHistory.size() > 2 && nowUs - sendHistory.peekFirst()[0] > 1_500_000) sendHistory.pollFirst();
        evaluate(nowUs);
    }

    /** 发送线程空闲或每发一条消息时调用，用于检测报告断档、补发关键帧请求。 */
    synchronized void tick(long nowUs) {
        evaluate(nowUs);
    }

    // ---------------- 丢弃决策 ----------------

    /**
     * 视频帧即将写出前调用（发送线程）。返回 false 表示丢弃。
     * CODEC_CONFIG 永远发送；拥塞时停发所有视频帧；丢过帧后必须等到关键帧才能恢复。
     */
    synchronized boolean shouldSendVideo(boolean keyFrame, boolean config, long enqueueUs, long nowUs) {
        if (config) return true;
        if (congested) {
            dropVideo(nowUs);
            return false;
        }
        long staleMs = isLowLatency() ? LL_STALE_MS : Q_STALE_MS;
        if ((nowUs - enqueueUs) / 1000 > staleMs) {
            // 本地队列积压（socket 写阻塞）：旧帧没有意义，丢掉并请求新关键帧
            dropVideo(nowUs);
            requestKeyFrame(nowUs);
            return false;
        }
        if (waitingForKey) {
            if (!keyFrame) {
                dropVideo(nowUs);
                return false;
            }
            waitingForKey = false;
        }
        return true;
    }

    /** 本地队列满、视频帧在入队时就被丢弃时调用。 */
    synchronized void onLocalVideoDrop() {
        // 入队时丢弃，没有时刻参数：用最近一次报告时刻近似（报告每 100ms 一次）
        dropVideo(lastReportUs >= 0 ? lastReportUs : startUs);
    }

    synchronized boolean shouldSendAudio(long enqueueUs, long nowUs) {
        if (netDelayUs / 1000 > AUDIO_DROP_MS || (nowUs - enqueueUs) / 1000 > AUDIO_DROP_MS) {
            droppedAudio++;
            return false;
        }
        return true;
    }

    synchronized void onLocalAudioDrop() {
        droppedAudio++;
    }

    /** 新连接开始或编码器重建时：在关键帧到来之前不发非关键帧。 */
    synchronized void expectKeyFrame() {
        waitingForKey = true;
    }

    private void dropVideo(long nowUs) {
        droppedVideo++;
        waitingForKey = true;
        lastVideoDropUs = Math.max(lastVideoDropUs, nowUs);
    }

    // ---------------- 核心判定 ----------------

    private long recoverMs() {
        return (isLowLatency() ? LL_RECOVER_MS : Q_RECOVER_MS) + rttUs / 1000;
    }

    private void evaluate(long nowUs) {
        long rttMs = rttUs / 1000;
        long delayMs = netDelayUs / 1000;
        long gapMs = (nowUs - (lastReportUs < 0 ? startUs : lastReportUs)) / 1000;
        boolean lowLatency = isLowLatency();

        boolean bad;
        boolean good;
        if (lowLatency) {
            bad = delayMs > LL_CONGEST_MS + rttMs || gapMs > LL_REPORT_GAP_MS;
            good = delayMs < LL_RECOVER_MS + rttMs && gapMs < 300;
            // 积压持续上涨、对端稳定接收时按测得的容量降（不受应用受限和单次下限约束）；
            // 只在进入拥塞时用，短时的轻微上涨不动码率
            if (bad && decreaseAllowed(nowUs, 1_000_000, delayMs)) {
                decrease(nowUs, 0.7, 0.8, risingCapacityBps(LL_RISE_REPORTS));
            }
        } else {
            bad = delayMs > Q_CONGEST_MS + rttMs || gapMs > Q_REPORT_GAP_MS;
            good = delayMs < Q_RECOVER_MS + rttMs && gapMs < 500;
            // 积压超过阈值要持续 Q_DECREASE_HOLD_MS 才下调：quality 允许约 1s 在途，一次很快消退的尖峰
            // （关键帧突发、Wi-Fi 省电唤醒、电视端读线程短暂卡顿）不值得降画质
            if (delayMs > Q_DECREASE_MS + rttMs) {
                if (slowSinceUs < 0) slowSinceUs = nowUs;
            } else {
                slowSinceUs = -1;
            }
            boolean slow = (slowSinceUs >= 0 && nowUs - slowSinceUs >= Q_DECREASE_HOLD_MS * 1000) || gapMs > 800;
            // 例外：积压在持续上涨、对端稳定接收（链路容量真的降了），而且按上涨斜率预测很快会冲高时，
            // 不等持续期，立即按测得的容量下调，否则等待期里积压会冲过 1s，停发视频、丢音频（Fable 复检 C1）
            long rising = risingCapacityBps(RISE_REPORTS);
            boolean rapid = rising > 0 && predictedPeakMs(delayMs) > Q_RISE_PEAK_MS + rttMs;
            if ((slow || rapid) && decreaseAllowed(nowUs, 1_500_000, delayMs)) decrease(nowUs, 0.8, 0.9, rising);
        }

        if (!congested && bad) {
            congested = true;
            waitingForKey = true;
            congestionEvents++;
            actions.onEvent("进入拥塞：积压 " + delayMs + "ms，报告间隔 " + gapMs + "ms，码率 " + bitrate / 1000
                    + "kbps，对端接收 " + recvRateBps() / 1000 + "kbps");
        } else if (congested && good) {
            congested = false;
            requestKeyFrame(nowUs);
            actions.onEvent("拥塞解除：积压 " + delayMs + "ms，码率 " + bitrate / 1000 + "kbps");
        }

        // 恢复后还在等关键帧：每秒补一次请求，防止请求丢失或编码器没响应
        if (!congested && waitingForKey && nowUs - lastKeyRequestUs > 1_000_000) requestKeyFrame(nowUs);

        // 码率回升
        boolean calm = !congested && delayMs < (lowLatency ? LL_RECOVER_MS : 100) + rttMs && gapMs < 300;
        if (!calm) {
            calmSinceUs = -1;
            return;
        }
        if (calmSinceUs < 0) calmSinceUs = nowUs;
        long calmNeed = lowLatency ? 2_000_000 : 4_000_000;
        // quality 可信下调后、还没回到下调前码率的 80%：每秒 +15%（目标过期就作废）
        if (fastRecoverBps > 0 && nowUs >= fastRecoverUntilUs) fastRecoverBps = 0;
        boolean fastRecovering = !lowLatency && bitrate < fastRecoverBps;
        long step = lowLatency || fastRecovering ? 1_000_000 : 2_000_000;
        if (nowUs - calmSinceUs >= calmNeed && nowUs - lastIncreaseUs >= step && nowUs - lastDecreaseUs >= calmNeed) {
            long max = modeMaxBps();
            if (nowUs < ceilingUntilUs) max = Math.min(max, Math.max(MIN_BPS, ceilingBps));
            // 应用受限（画面静止、编码器用不满当前码率）时不上调：没有流量就证明不了链路扛得住更高码率，
            // 否则静止一阵后码率虚高，画面一动就会冲爆链路。
            // 例外：应用受限期间做的下调本来就没被流量证明过（见 decrease），平稳后直接恢复到下调前的码率
            boolean appLimited = appLimited(nowUs);
            if (provisionalRestoreBps > 0 && nowUs >= provisionalUntilUs) provisionalRestoreBps = 0;
            if (appLimited && provisionalRestoreBps > bitrate) {
                int restore = (int) Math.min(max, provisionalRestoreBps);
                if (restore > bitrate) {
                    actions.onEvent("链路平稳，恢复应用受限期间下调的码率 " + bitrate / 1000 + " → " + restore / 1000 + "kbps");
                    setBitrate(restore);
                }
                provisionalRestoreBps = 0;
            } else if (bitrate < max && !appLimited) {
                double frac = lowLatency ? 0.15 : 0.05;
                long next = bitrate + Math.max(250_000, (long) (bitrate * frac));
                if (fastRecovering) {
                    next = Math.max(next, Math.min(fastRecoverBps, (long) (bitrate * 1.15)));
                    fastStepSinceDecrease = true;
                }
                setBitrate((int) Math.min(max, next));
                if (bitrate >= fastRecoverBps) fastRecoverBps = 0;
            }
            lastIncreaseUs = nowUs;
        }
    }

    /** 冷却期过了可以再降；积压比上次下调时又涨了 150ms 以上（上次降得不够），400ms 后就可以再降。 */
    private boolean decreaseAllowed(long nowUs, long cooldownUs, long delayMs) {
        long since = nowUs - lastDecreaseUs;
        return since > cooldownUs || (since > 400_000 && delayMs > lastDecreaseDelayMs + 150);
    }

    /**
     * 实发速率明显低于目标（视频码率 + 音频）：画面静止，编码器用不满码率。数据不足时算不受限；
     * 拥塞中或发送速率窗口（约 1.5s）内本端丢过视频帧时也不算——那是本端停发造成的低速率。
     */
    private boolean appLimited(long nowUs) {
        if (congested || nowUs - lastVideoDropUs < 1_500_000) return false;
        long send = sendRateBps();
        return send > 0 && send < APP_LIMITED_FRACTION * (bitrate + (audioOn ? AUDIO_BPS : 0));
    }

    /**
     * @param risingBps 积压持续上涨期间测得的链路容量（见 {@link #risingCapacityBps}），>0 时直接用它，
     *                  不受应用受限判定和单次下调下限约束；{@link #NO_RISING_CAPACITY} 表示没有这种测量
     */
    private void decrease(long nowUs, double factor, double rateFactor, long risingBps) {
        long target = (long) (bitrate * factor);
        long recv = recvRateBps();
        long send = sendRateBps();
        boolean rising = risingBps > 0;
        boolean appLimited = !rising && appLimited(nowUs);
        // 只有"链路全程忙"的区间测出的接收速率才代表链路容量；普通接收速率只是当前画面的实际码率
        // （静止画面很低），拿它当上限会把码率误压到最低。
        // 应用受限时连"全程忙"区间也不可信：发得少，积压多半来自电视端读线程或 Wi-Fi 省电的短暂停顿，
        // 那段时间的接收速率（真机 12-17 19:12 估出 229kbps，链路实测约 44Mbps）远低于链路容量。
        // 例外是积压持续上涨且对端稳定接收：那就是链路容量本身降了，应用受限也要按它降
        long capacity = rising ? risingBps : appLimited ? -1 : capacityBps();
        if (capacity > 0) {
            long audio = audioOn ? AUDIO_BPS : 0;
            long capTarget = (long) (capacity * rateFactor) - audio;
            if (bitrate <= capTarget) {
                // 码率已经在链路容量以下：剩下的积压是旧数据在排空，再降只会降过头。
                // 这也是一次可信的容量判断：之前应用受限时记下的待恢复码率作废（Fable 复检 C2）
                provisionalRestoreBps = 0;
                lastDecreaseUs = nowUs;
                lastDecreaseDelayMs = netDelayUs / 1000;
                calmSinceUs = -1;
                return;
            }
            target = Math.min(target, capTarget);
            // 记下链路容量对应的视频码率天花板，到期前回升不超过它，之后再试探。"积压持续上涨"测得的容量
            // 只有几百毫秒的样本（多半是一次短时变慢），只压 5 秒；"快速回升又撞上就只慢速试探"挡住反复撞顶
            ceilingBps = Math.max(MIN_BPS, (long) (capacity * 0.9) - audio);
            ceilingUntilUs = nowUs + (rising && !isLowLatency() ? RISING_CEILING_US : CEILING_US);
        }
        // 单次下调有下限，不一步砍到底：容量估计偶尔偏低时也只损失一档，后续积压还在涨会继续降
        // 积压持续上涨时是直接测出来的容量，一步降到位（等下一级时积压已经冲过 1s）
        if (!rising) {
            double maxStep = isLowLatency() || capacity > 0 ? MAX_STEP_DOWN_FAST : MAX_STEP_DOWN;
            target = Math.max(target, (long) (bitrate * maxStep));
        }
        target = Math.max(MIN_BPS, target);
        if (target < bitrate) {
            actions.onEvent("下调码率 " + bitrate / 1000 + " → " + target / 1000 + "kbps（积压 " + netDelayUs / 1000
                    + "ms，接收 " + recv / 1000 + "kbps，发送 " + send / 1000 + "kbps，链路容量估计 "
                    + (rising ? capacity / 1000 + "kbps（积压持续上涨）"
                        : appLimited ? "不估（应用受限）" : capacity > 0 ? capacity / 1000 + "kbps" : "未知") + "）");
            if (appLimited) {
                provisionalRestoreBps = Math.max(provisionalRestoreBps, bitrate);
                provisionalUntilUs = nowUs + PROVISIONAL_VALID_US;
            } else {
                provisionalRestoreBps = 0;
                // 记下快速回升的目标；如果是快速回升又撞上拥塞，说明那个码率确实过高，之后只慢速试探
                fastRecoverBps = fastStepSinceDecrease ? 0
                        : Math.max(fastRecoverBps, (long) (bitrate * FAST_RECOVER_FRACTION));
                fastRecoverUntilUs = nowUs + FAST_RECOVER_VALID_US;
            }
            setBitrate((int) target);
        }
        lastDecreaseUs = nowUs;
        lastDecreaseDelayMs = netDelayUs / 1000;
        calmSinceUs = -1;
        fastStepSinceDecrease = false;
    }

    private void requestKeyFrame(long nowUs) {
        if (nowUs - lastKeyRequestUs < 300_000) return;
        lastKeyRequestUs = nowUs;
        actions.requestKeyFrame();
    }

    /** 最近约 1 秒对端实际读走的速率（bps），数据不足返回 -1。 */
    private long recvRateBps() {
        return rate(ackHistory);
    }

    /** 最近 2 秒"链路全程忙"区间的平均接收速率（bps），累计不足 200ms 返回 -1。 */
    private long capacityBps() {
        long bytes = 0;
        long dt = 0;
        for (long[] b : busySamples) {
            bytes += b[1];
            dt += b[2];
        }
        if (dt < 200_000) return -1;
        return bitsPerSecond(bytes, dt);
    }

    /**
     * 积压持续上涨期间（最近连续 minSamples 次以上报告积压都在涨、对端稳定接收）的接收速率（bps），
     * 不满足返回 {@link #NO_RISING_CAPACITY}。
     */
    private long risingCapacityBps(int minSamples) {
        if (riseSamples.size() < minSamples) return NO_RISING_CAPACITY;
        long bytes = 0;
        long dt = 0;
        for (long[] r : riseSamples) {
            bytes += r[0];
            dt += r[1];
        }
        return dt > 0 ? bitsPerSecond(bytes, dt) : NO_RISING_CAPACITY;
    }

    /**
     * 积压持续上涨时，如果等下一次报告（100ms）再按容量下调，积压大约会涨到多高（ms）。没有持续上涨返回 0。
     *
     * <p>quality 只在这个值超过 {@link #Q_RISE_PEAK_MS} 时立即下调：积压会很快冲向停发阈值才提前动手；
     * 短时、缓慢的上涨（例如静止画面时 Wi-Fi 变慢几百毫秒、对端读得只比实发略低）不触发，交给持续期判定。
     *
     * <p>估算：斜率 k = 积压每毫秒涨多少（= 1 − 链路容量/发送速率）。积压 d 时排着 d 毫秒发出的数据，
     * 按容量 C 送完要 d/(1−k)，下调后积压大约要涨到这么高才开始回落；再留一次报告（100ms）的反应时间。
     */
    private long predictedPeakMs(long delayMs) {
        if (riseSamples.size() < RISE_REPORTS) return 0;
        long inc = 0;
        long dt = 0;
        for (long[] r : riseSamples) {
            inc += r[2];
            dt += r[1];
        }
        double k = dt > 0 ? inc * 1000.0 / dt : 0;
        if (k >= 0.95) return Long.MAX_VALUE;
        return (long) ((delayMs + k * 100) / (1 - k));
    }

    /** 同一时间窗内本端写出的速率（bps）。 */
    private long sendRateBps() {
        return rate(sendHistory);
    }

    private static long rate(ArrayDeque<long[]> h) {
        if (h.size() < 2) return -1;
        long[] first = h.peekFirst();
        long[] last = h.peekLast();
        long dt = last[0] - first[0];
        if (dt < 300_000) return -1;
        return bitsPerSecond(last[1] - first[1], dt);
    }

    private static long bitsPerSecond(long bytes, long dtUs) {
        if (bytes <= Long.MAX_VALUE / 8_000_000) return bytes * 8_000_000 / dtUs;
        // 只有窗口内超过 1 TB 才走慢路径。先除会损失精度，转 double 也会舍入。
        return java.math.BigInteger.valueOf(bytes).multiply(java.math.BigInteger.valueOf(8_000_000))
                .divide(java.math.BigInteger.valueOf(dtUs)).min(java.math.BigInteger.valueOf(Long.MAX_VALUE))
                .longValue();
    }

    // ---------------- 统计 ----------------

    static final class Snapshot {
        String mode;
        int bitrate;
        long sentBytes;
        long inflightBytes;
        long netDelayMs;
        long rttMs;
        long recvBps;
        boolean congested;
        long droppedVideo;
        long droppedAudio;
        long congestionEvents;
    }

    synchronized Snapshot snapshot() {
        Snapshot s = new Snapshot();
        s.mode = mode;
        s.bitrate = bitrate;
        s.sentBytes = sentBytes;
        s.inflightBytes = Math.max(0, sentBytes - ackedBytes);
        s.netDelayMs = netDelayUs / 1000;
        s.rttMs = rttUs / 1000;
        s.recvBps = recvRateBps();
        s.congested = congested;
        s.droppedVideo = droppedVideo;
        s.droppedAudio = droppedAudio;
        s.congestionEvents = congestionEvents;
        return s;
    }

    synchronized boolean isCongested() {
        return congested;
    }

    synchronized long netDelayMs() {
        return netDelayUs / 1000;
    }
}
