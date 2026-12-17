package com.local.mirror.sender;

import com.local.mirror.proto.Protocol;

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
 *   <li>quality：netDelay 超过 400ms+RTT 先下调码率；超过 1s+RTT（或断档 2s）才停发视频；
 *       平稳 4s 后每 2s 小幅上调。</li>
 *   <li>音频不丢，除非积压超过 1s。</li>
 * </ul>
 */
final class CongestionController {
    interface Actions {
        void setVideoBitrate(int bps);

        void requestKeyFrame();
    }

    static final int LOW_LATENCY_DEFAULT_BPS = 8_000_000;
    static final int QUALITY_DEFAULT_BPS = 12_000_000;
    static final int MIN_BPS = 1_000_000;
    /** 48k 立体声 s16 = 1.536Mbps，加上每 10ms 一个 16 字节头。 */
    static final int AUDIO_BPS = 1_536_000 + 100 * 16 * 8;

    // 阈值（毫秒）
    static final long LL_CONGEST_MS = 150;
    static final long LL_RECOVER_MS = 50;
    static final long LL_REPORT_GAP_MS = 500;
    static final long Q_DECREASE_MS = 400;
    static final long Q_CONGEST_MS = 1000;
    static final long Q_RECOVER_MS = 300;
    static final long Q_REPORT_GAP_MS = 2000;
    static final long AUDIO_DROP_MS = 1000;
    /** 本地发送队列里排队超过这个时长的视频帧直接丢（low_latency / quality）。 */
    static final long LL_STALE_MS = 150;
    static final long Q_STALE_MS = 1000;

    private final Actions actions;
    private String mode;
    private final long capBps;
    private final boolean audioOn;
    private int bitrate;

    private long sentBytes;
    /** 已写出但未被确认的消息：{结束偏移, 开始写的时刻 us}。 */
    private final ArrayDeque<long[]> sendLog = new ArrayDeque<>();
    private long ackedBytes;
    private final ArrayDeque<long[]> ackHistory = new ArrayDeque<>();
    private final long startUs;
    private long lastReportUs = -1;
    private long netDelayUs;
    private long rttUs = 20_000;

    private boolean congested;
    private boolean waitingForKey = true;
    private long lastDecreaseUs;
    private long lastIncreaseUs;
    private long lastKeyRequestUs;
    private long calmSinceUs = -1;

    private long droppedVideo;
    private long droppedAudio;
    private long congestionEvents;

    /**
     * @param initialSentBytes 握手阶段已经写出的字节数（前导 + HELLO），保证和对端的 bytes 计数口径一致
     * @param maxBitrate       HELLO_ACK.maxBitrate（总码率上限），<=0 表示未给出
     */
    CongestionController(Actions actions, String mode, long maxBitrate, boolean audioOn, long initialSentBytes,
                         long nowUs) {
        this.actions = actions;
        this.audioOn = audioOn;
        long cap = maxBitrate > 0 ? maxBitrate - (audioOn ? AUDIO_BPS : 0) : Long.MAX_VALUE;
        this.capBps = Math.max(MIN_BPS, cap);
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
    }

    synchronized String mode() {
        return mode;
    }

    synchronized int bitrate() {
        return bitrate;
    }

    /** 当前模式下的视频码率上限。 */
    synchronized int modeMaxBps() {
        int def = isLowLatency() ? LOW_LATENCY_DEFAULT_BPS : QUALITY_DEFAULT_BPS;
        return (int) Math.max(MIN_BPS, Math.min(def, capBps));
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
        if (rtt > 0) rttUs = rtt;
    }

    /** 收到 RECV_REPORT。 */
    synchronized void onReport(long bytes, long nowUs) {
        if (bytes > ackedBytes) ackedBytes = bytes;
        while (!sendLog.isEmpty() && sendLog.peekFirst()[0] <= ackedBytes) sendLog.pollFirst();
        netDelayUs = sendLog.isEmpty() ? 0 : Math.max(0, nowUs - sendLog.peekFirst()[1]);
        lastReportUs = nowUs;
        ackHistory.addLast(new long[] {nowUs, ackedBytes});
        while (ackHistory.size() > 2 && nowUs - ackHistory.peekFirst()[0] > 1_500_000) ackHistory.pollFirst();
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
            dropVideo();
            return false;
        }
        long staleMs = isLowLatency() ? LL_STALE_MS : Q_STALE_MS;
        if ((nowUs - enqueueUs) / 1000 > staleMs) {
            // 本地队列积压（socket 写阻塞）：旧帧没有意义，丢掉并请求新关键帧
            dropVideo();
            requestKeyFrame(nowUs);
            return false;
        }
        if (waitingForKey) {
            if (!keyFrame) {
                dropVideo();
                return false;
            }
            waitingForKey = false;
        }
        return true;
    }

    /** 本地队列满、视频帧在入队时就被丢弃时调用。 */
    synchronized void onLocalVideoDrop() {
        dropVideo();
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

    private void dropVideo() {
        droppedVideo++;
        waitingForKey = true;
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
            if (bad && nowUs - lastDecreaseUs > 1_000_000) decrease(nowUs, 0.7, 0.8);
        } else {
            bad = delayMs > Q_CONGEST_MS + rttMs || gapMs > Q_REPORT_GAP_MS;
            good = delayMs < Q_RECOVER_MS + rttMs && gapMs < 500;
            boolean slow = delayMs > Q_DECREASE_MS + rttMs || gapMs > 800;
            if (slow && nowUs - lastDecreaseUs > 1_500_000) decrease(nowUs, 0.8, 0.9);
        }

        if (!congested && bad) {
            congested = true;
            waitingForKey = true;
            congestionEvents++;
        } else if (congested && good) {
            congested = false;
            requestKeyFrame(nowUs);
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
        long step = lowLatency ? 1_000_000 : 2_000_000;
        if (nowUs - calmSinceUs >= calmNeed && nowUs - lastIncreaseUs >= step && nowUs - lastDecreaseUs >= calmNeed) {
            int max = modeMaxBps();
            if (bitrate < max) {
                double frac = lowLatency ? 0.10 : 0.05;
                int inc = (int) Math.max(250_000, bitrate * frac);
                setBitrate(Math.min(max, bitrate + inc));
            }
            lastIncreaseUs = nowUs;
        }
    }

    private void decrease(long nowUs, double factor, double rateFactor) {
        long target = (long) (bitrate * factor);
        long recv = recvRateBps();
        if (recv > 0) {
            target = Math.min(target, (long) (recv * rateFactor) - (audioOn ? AUDIO_BPS : 0));
        }
        target = Math.max(MIN_BPS, target);
        if (target < bitrate) setBitrate((int) target);
        lastDecreaseUs = nowUs;
        calmSinceUs = -1;
    }

    private void requestKeyFrame(long nowUs) {
        if (nowUs - lastKeyRequestUs < 300_000) return;
        lastKeyRequestUs = nowUs;
        actions.requestKeyFrame();
    }

    /** 最近约 1 秒对端实际读走的速率（bps），数据不足返回 -1。 */
    private long recvRateBps() {
        if (ackHistory.size() < 2) return -1;
        long[] first = ackHistory.peekFirst();
        long[] last = ackHistory.peekLast();
        long dt = last[0] - first[0];
        if (dt < 300_000) return -1;
        return (last[1] - first[1]) * 8L * 1_000_000L / dt;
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
