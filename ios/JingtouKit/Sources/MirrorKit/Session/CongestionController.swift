import Foundation

/// 拥塞控制（DESIGN.md 第 6 节），规则和常数照搬安卓端 CongestionController.java，改一边要同时改另一边。
///
/// 核心量是「网络积压时延」：收到 RECV_REPORT 时，第一条还没被对端读到的消息是多久以前发的。
/// - low_latency：积压超过 150ms+RTT 或报告断档 500ms → 停发视频、降码率；降到 50ms+RTT 以下从新关键帧恢复。
/// - quality：积压超过 250ms+RTT 并持续 500ms 才降码率，超过 1s+RTT 才停发视频。
/// - 应用受限（画面静止、发不满）时不用接收速率估链路容量；积压持续上涨且对端稳定接收时按测得的容量降。
///
/// 所有方法加锁，可在任意线程调用；动作回调在锁外发出。
package final class CongestionController: @unchecked Sendable {
    /// 对编码器的动作，任意线程。
    protocol Actions: AnyObject {
        func setVideoBitrate(_ bps: Int)
        func requestKeyFrame()
        func onEvent(_ msg: String)
    }

    static let lowLatencyDefaultBps = 8_000_000
    static let qualityDefaultBps = 12_000_000
    static let minBps: Int64 = 1_000_000
    /// 48k 立体声 s16，加上每 10ms 一个 16 字节头。
    static let audioBps: Int64 = 1_536_000 + 100 * 16 * 8

    // 阈值（毫秒）
    static let llCongestMs: Int64 = 150
    static let llRecoverMs: Int64 = 50
    static let llReportGapMs: Int64 = 500
    static let qDecreaseMs: Int64 = 250
    static let qDecreaseHoldMs: Int64 = 500
    /// 单次下调后码率不低于当前的这个倍数；low_latency 或容量估计可信时放宽到 0.5。
    static let maxStepDown = 0.7
    static let maxStepDownFast = 0.5
    /// 实发速率低于目标的这个比例算应用受限。
    static let appLimitedFraction = 0.7
    /// 积压「持续上涨」：连续这么多次报告每次都涨了至少 riseMinStepMs，且对端一直稳定接收。
    static let riseReports = 3
    static let llRiseReports = 2
    static let riseMinStepMs: Int64 = 10
    static let steadyMinRecvBps: Int64 = 1_000_000
    static let qRisePeakMs: Int64 = 400
    static let ceilingUs: Int64 = 15_000_000
    static let risingCeilingUs: Int64 = 5_000_000
    static let fastRecoverValidUs: Int64 = 60_000_000
    static let fastRecoverFraction = 0.8
    static let provisionalValidUs: Int64 = 10_000_000
    static let qCongestMs: Int64 = 1000
    static let qRecoverMs: Int64 = 300
    static let qReportGapMs: Int64 = 2000
    static let audioDropMs: Int64 = 1000
    /// 本地发送队列里排队超过这个时长的视频帧直接丢。
    static let llStaleMs: Int64 = 150
    static let qStaleMs: Int64 = 1000

    private let lock = NSLock()
    private let actions: Actions?
    private enum Action { case bitrate(Int), keyFrame, event(String) }
    private var pending: [Action] = []

    private var modeValue: CastMode
    private var capBps: Int64
    private var llDefault: Int
    private var qDefault: Int
    private var audio: Bool
    private var maxBitrate: Int64
    private var bitrateValue: Int

    private var sentBytes: Int64
    /// 已写出但未被确认的消息：结束偏移、开始写的时刻。
    private var sendLog = Fifo<(end: Int64, at: Int64)>()
    private var ackedBytes: Int64 = 0
    private var ackHistory = Fifo<(at: Int64, bytes: Int64)>()
    private var sendHistory = Fifo<(at: Int64, bytes: Int64)>()
    /// 「链路全程忙」的报告区间。
    private var busySamples = Fifo<(at: Int64, bytes: Int64, dt: Int64)>()
    /// 最近连续「积压上涨 + 稳定接收」的报告区间，最多 5 个。
    private var riseSamples = Fifo<(bytes: Int64, dt: Int64, riseMs: Int64)>()
    private var prevReportDelayMs: Int64 = -1
    private let startUs: Int64
    private var lastReportUs: Int64 = -1
    private var netDelayUs: Int64 = 0
    /// 基准 RTT：本连接里观测到的最小 RTT（上限 100ms）。
    private var rttUs: Int64 = 20_000
    private var minRttUs = Int64.max
    private var ceilingBps = Int64.max
    private var ceilingUntilUs: Int64 = 0

    private var congested = false
    private var waitingForKey = true
    private var lastDecreaseUs: Int64 = 0
    private var lastDecreaseDelayMs: Int64 = 0
    private var lastIncreaseUs: Int64 = 0
    private var fastRecoverBps: Int64 = 0
    private var fastRecoverUntilUs: Int64 = 0
    private var fastStepSinceDecrease = false
    private var lastKeyRequestUs: Int64 = 0
    private var calmSinceUs: Int64 = -1
    private var slowSinceUs: Int64 = -1
    /// 应用受限期间做的下调没被流量证明过：平稳后允许直接恢复到这个码率。0 = 没有。
    private var provisionalRestoreBps: Int64 = 0
    private var provisionalUntilUs: Int64 = 0
    private var lastVideoDropUs = Int64.min / 2

    private var droppedVideo: Int64 = 0
    private var droppedAudio: Int64 = 0
    private var congestionEvents: Int64 = 0

    /// - Parameters:
    ///   - initialSentBytes: 握手阶段已经写出的字节数，保证和对端的 bytes 计数口径一致
    ///   - maxBitrate: 电视给的总码率上限，≤0 表示未给出
    init(actions: Actions?, mode: CastMode, maxBitrate: Int64, lowLatencyDefaultBps: Int = lowLatencyDefaultBps,
         qualityDefaultBps: Int = qualityDefaultBps, audioOn: Bool, initialSentBytes: Int64, nowUs: Int64) {
        self.actions = actions
        modeValue = mode
        llDefault = lowLatencyDefaultBps
        qDefault = qualityDefaultBps
        audio = audioOn
        self.maxBitrate = maxBitrate
        capBps = Self.videoCap(maxBitrate, audioOn)
        sentBytes = max(0, initialSentBytes)
        startUs = nowUs
        bitrateValue = 0
        bitrateValue = maxBpsLocked
    }

    /// 锁内改状态，锁外发动作：编码器回调里可能又来调用本类。
    private func locked<T>(_ body: () -> T) -> T {
        lock.lock()
        let r = body()
        let todo = pending
        pending.removeAll(keepingCapacity: true)
        lock.unlock()
        for a in todo {
            switch a {
            case .bitrate(let bps): actions?.setVideoBitrate(bps)
            case .keyFrame: actions?.requestKeyFrame()
            case .event(let msg): actions?.onEvent(msg)
            }
        }
        return r
    }

    // MARK: 模式与码率

    func setMode(_ mode: CastMode, nowUs: Int64) {
        locked {
            if mode == modeValue { return }
            modeValue = mode
            var target = maxBpsLocked
            if congested || netDelayUs / 1000 > recoverMs { target = min(target, bitrateValue) }
            setBitrate(target)
            calmSinceUs = -1
            lastIncreaseUs = nowUs
            provisionalRestoreBps = 0
            fastRecoverBps = 0
        }
    }

    private static func videoCap(_ maxBitrate: Int64, _ audioOn: Bool) -> Int64 {
        max(minBps, maxBitrate > 0 ? maxBitrate - (audioOn ? audioBps : 0) : .max)
    }

    /// 电视能力变化、用户换清晰度。上限变低只降不升；上限不变或变高时，只有顶着旧上限的才直接到新上限，
    /// 被网络压下来的不动。拥塞中或积压未消退时都不往上调。
    func setCaps(maxBitrate: Int64, lowLatencyDefaultBps: Int, qualityDefaultBps: Int, nowUs: Int64) {
        locked {
            let oldMax = maxBpsLocked
            self.maxBitrate = maxBitrate
            capBps = Self.videoCap(maxBitrate, audio)
            llDefault = lowLatencyDefaultBps
            qDefault = qualityDefaultBps
            let target = maxBpsLocked
            let backlog = congested || netDelayUs / 1000 > recoverMs
            var now = Int64(bitrateValue)
            if !backlog && nowUs < provisionalUntilUs && provisionalRestoreBps > now {
                now = max(now, nowUs < ceilingUntilUs ? min(provisionalRestoreBps, ceilingBps) : provisionalRestoreBps)
            }
            if target < oldMax {
                if now > Int64(bitrateValue) { provisionalRestoreBps = 0 }
                setBitrate(Int(min(Int64(target), now)))
            } else if !backlog && now >= Int64(oldMax) {
                setBitrate(target)
                provisionalRestoreBps = 0
                fastRecoverBps = 0
            }
            calmSinceUs = -1
            lastIncreaseUs = nowUs
        }
    }

    /// 给音频预留 / 释放码率。打开时超过新上限立即降；关闭时不主动上调。
    func setAudioOn(_ on: Bool) {
        locked {
            if on == audio { return }
            audio = on
            capBps = Self.videoCap(maxBitrate, on)
            if bitrateValue > maxBpsLocked { setBitrate(maxBpsLocked) }
        }
    }

    var audioOn: Bool { locked { audio } }
    var mode: CastMode { locked { modeValue } }
    var bitrate: Int { locked { bitrateValue } }
    /// 当前模式下的视频码率上限。
    var modeMaxBps: Int { locked { maxBpsLocked } }
    var isCongested: Bool { locked { congested } }
    var netDelayMs: Int64 { locked { netDelayUs / 1000 } }

    private var maxBpsLocked: Int {
        Int(max(Self.minBps, min(Int64(isLowLatency ? llDefault : qDefault), capBps)))
    }

    /// 以 1920×1080@30 为基准，按「像素率的 0.6 次方」缩放，取 0.5Mbps 的整数倍。
    package static func defaultVideoBps(lowLatency: Bool, fps: Int, boxLong: Int, boxShort: Int,
                                        maxBitrate: Int64 = 0, audioOn: Bool = false) -> Int {
        let ratio = Double(boxLong) * Double(boxShort) / (1920.0 * 1080.0) * Double(max(1, fps)) / 30.0
        let base = Double(lowLatency ? lowLatencyDefaultBps : qualityDefaultBps)
        let bps = (base * pow(ratio, 0.6) / 500_000.0 + 0.5).rounded(.down) * 500_000
        return min(Int(videoCap(maxBitrate, audioOn)), Int(max(Double(minBps), min(60_000_000, bps))))
    }

    private var isLowLatency: Bool { modeValue != .quality }

    private func setBitrate(_ bps: Int) {
        if bps == bitrateValue { return }
        bitrateValue = bps
        pending.append(.bitrate(bps))
    }

    // MARK: 发送侧记账

    /// 每写出一条消息（含控制消息）后调用。
    func onSent(_ wireBytes: Int, startUs: Int64) {
        locked {
            guard wireBytes > 0 else { return }
            sentBytes = sentBytes.addingClamped(Int64(wireBytes))
            sendLog.append((sentBytes, startUs))
        }
    }

    func onRttSample(_ rtt: Int64) {
        locked {
            if rtt <= 0 { return }
            minRttUs = min(minRttUs, rtt)
            rttUs = min(minRttUs, 100_000)
        }
    }

    /// 收到 RECV_REPORT。
    func onReport(bytes: Int64, nowUs: Int64) {
        locked {
            // 对端给的数不可信：不能比发出去的还多
            ackedBytes = max(ackedBytes, min(bytes, sentBytes))
            while let f = sendLog.first, f.end <= ackedBytes { sendLog.removeFirst() }
            netDelayUs = sendLog.first.map { max(0, nowUs.subtractingClamped($0.at)) } ?? 0
            lastReportUs = nowUs
            if let prevAck = ackHistory.last, let prevSent = sendHistory.last {
                let dt = nowUs.subtractingClamped(prevAck.at)
                let delivered = ackedBytes - prevAck.bytes
                let backlogAtStart = prevSent.bytes - prevAck.bytes
                let busy = dt >= 50_000 && dt <= 500_000 && backlogAtStart - delivered > 1500
                if busy { busySamples.append((nowUs, delivered, dt)) }
                let delayMs = netDelayUs / 1000
                let steady = busy && Self.bitsPerSecond(delivered, dt) >= Self.steadyMinRecvBps
                if steady && prevReportDelayMs >= 0 && delayMs >= prevReportDelayMs + Self.riseMinStepMs {
                    riseSamples.append((delivered, dt, delayMs - prevReportDelayMs))
                    if riseSamples.count > 5 { riseSamples.removeFirst() }
                } else {
                    riseSamples.removeAll()
                }
            }
            prevReportDelayMs = netDelayUs / 1000
            while let f = busySamples.first, nowUs.subtractingClamped(f.at) > 2_000_000 { busySamples.removeFirst() }
            ackHistory.append((nowUs, ackedBytes))
            while ackHistory.count > 2, let f = ackHistory.first, nowUs.subtractingClamped(f.at) > 1_500_000 { ackHistory.removeFirst() }
            sendHistory.append((nowUs, sentBytes))
            while sendHistory.count > 2, let f = sendHistory.first, nowUs.subtractingClamped(f.at) > 1_500_000 { sendHistory.removeFirst() }
            evaluate(nowUs)
        }
    }

    /// 发送线程空闲或每发一条消息时调用，用于检测报告断档、补发关键帧请求。
    func tick(_ nowUs: Int64) {
        locked { evaluate(nowUs) }
    }

    // MARK: 丢弃决策

    /// 视频帧即将写出前调用。返回 false 表示丢弃；丢过帧后必须等到关键帧才能恢复。
    func shouldSendVideo(key: Bool, config: Bool, enqueueUs: Int64, nowUs: Int64) -> Bool {
        locked {
            if config { return true }
            if congested {
                dropVideo(nowUs)
                return false
            }
            if (nowUs.subtractingClamped(enqueueUs)) / 1000 > (isLowLatency ? Self.llStaleMs : Self.qStaleMs) {
                // 本地队列积压：旧帧没有意义，丢掉并请求新关键帧
                dropVideo(nowUs)
                requestKeyFrame(nowUs)
                return false
            }
            if waitingForKey {
                if !key {
                    dropVideo(nowUs)
                    return false
                }
                waitingForKey = false
            }
            return true
        }
    }

    /// 本地队列满、视频帧在入队时就被丢弃时调用。
    func onLocalVideoDrop() {
        locked { dropVideo(lastReportUs >= 0 ? lastReportUs : startUs) }
    }

    func shouldSendAudio(enqueueUs: Int64, nowUs: Int64) -> Bool {
        locked {
            if netDelayUs / 1000 > Self.audioDropMs || (nowUs.subtractingClamped(enqueueUs)) / 1000 > Self.audioDropMs {
                droppedAudio += 1
                return false
            }
            return true
        }
    }

    func onLocalAudioDrop() {
        locked { droppedAudio += 1 }
    }

    /// 新连接开始或编码器重建时：在关键帧到来之前不发非关键帧。
    func expectKeyFrame() {
        locked { waitingForKey = true }
    }

    private func dropVideo(_ nowUs: Int64) {
        droppedVideo += 1
        waitingForKey = true
        lastVideoDropUs = max(lastVideoDropUs, nowUs)
    }

    // MARK: 核心判定（以下都在锁内）

    private var recoverMs: Int64 { (isLowLatency ? Self.llRecoverMs : Self.qRecoverMs) + rttUs / 1000 }

    private func evaluate(_ nowUs: Int64) {
        let rttMs = rttUs / 1000
        let delayMs = netDelayUs / 1000
        let gapMs = (nowUs.subtractingClamped((lastReportUs < 0 ? startUs : lastReportUs))) / 1000
        let lowLatency = isLowLatency

        let bad: Bool
        let good: Bool
        if lowLatency {
            bad = delayMs > Self.llCongestMs + rttMs || gapMs > Self.llReportGapMs
            good = delayMs < Self.llRecoverMs + rttMs && gapMs < 300
            if bad && decreaseAllowed(nowUs, cooldownUs: 1_000_000, delayMs) {
                decrease(nowUs, factor: 0.7, rateFactor: 0.8, rising: risingCapacityBps(Self.llRiseReports))
            }
        } else {
            bad = delayMs > Self.qCongestMs + rttMs || gapMs > Self.qReportGapMs
            good = delayMs < Self.qRecoverMs + rttMs && gapMs < 500
            if delayMs > Self.qDecreaseMs + rttMs {
                if slowSinceUs < 0 { slowSinceUs = nowUs }
            } else {
                slowSinceUs = -1
            }
            let slow = (slowSinceUs >= 0 && nowUs.subtractingClamped(slowSinceUs) >= Self.qDecreaseHoldMs * 1000) || gapMs > 800
            // 例外：链路容量真的降了、按上涨斜率很快会冲高时不等持续期
            let rising = risingCapacityBps(Self.riseReports)
            let rapid = rising != nil && predictedPeakMs(delayMs) > Self.qRisePeakMs + rttMs
            if (slow || rapid) && decreaseAllowed(nowUs, cooldownUs: 1_500_000, delayMs) {
                decrease(nowUs, factor: 0.8, rateFactor: 0.9, rising: rising)
            }
        }

        if !congested && bad {
            congested = true
            waitingForKey = true
            congestionEvents += 1
            pending.append(.event("进入拥塞：积压 \(delayMs)ms，报告间隔 \(gapMs)ms，码率 \(bitrateValue / 1000)kbps，对端接收 \(recvRateBps / 1000)kbps"))
        } else if congested && good {
            congested = false
            requestKeyFrame(nowUs)
            pending.append(.event("拥塞解除：积压 \(delayMs)ms，码率 \(bitrateValue / 1000)kbps"))
        }

        // 恢复后还在等关键帧：每秒补一次请求
        if !congested && waitingForKey && nowUs.subtractingClamped(lastKeyRequestUs) > 1_000_000 { requestKeyFrame(nowUs) }

        // 码率回升
        let calm = !congested && delayMs < (lowLatency ? Self.llRecoverMs : 100) + rttMs && gapMs < 300
        if !calm {
            calmSinceUs = -1
            return
        }
        if calmSinceUs < 0 { calmSinceUs = nowUs }
        let calmNeed: Int64 = lowLatency ? 2_000_000 : 4_000_000
        if fastRecoverBps > 0 && nowUs >= fastRecoverUntilUs { fastRecoverBps = 0 }
        let current = Int64(bitrateValue)
        let fastRecovering = !lowLatency && current < fastRecoverBps
        let step: Int64 = lowLatency || fastRecovering ? 1_000_000 : 2_000_000
        guard nowUs.subtractingClamped(calmSinceUs) >= calmNeed, nowUs.subtractingClamped(lastIncreaseUs) >= step, nowUs.subtractingClamped(lastDecreaseUs) >= calmNeed else { return }
        var top = Int64(maxBpsLocked)
        if nowUs < ceilingUntilUs { top = min(top, max(Self.minBps, ceilingBps)) }
        // 应用受限时不上调：没有流量就证明不了链路扛得住更高码率。例外：应用受限期间做的下调直接恢复
        let limited = appLimited(nowUs)
        if provisionalRestoreBps > 0 && nowUs >= provisionalUntilUs { provisionalRestoreBps = 0 }
        if limited && provisionalRestoreBps > current {
            let restore = min(top, provisionalRestoreBps)
            if restore > current {
                pending.append(.event("链路平稳，恢复应用受限期间下调的码率 \(current / 1000) → \(restore / 1000)kbps"))
                setBitrate(Int(restore))
            }
            provisionalRestoreBps = 0
        } else if current < top && !limited {
            var next = current.addingClamped(max(250_000, Int64(Double(current) * (lowLatency ? 0.15 : 0.05))))
            if fastRecovering {
                let fast = Double(current) * 1.15
                next = max(next, fast >= Double(fastRecoverBps) ? fastRecoverBps : Int64(fast))
                fastStepSinceDecrease = true
            }
            setBitrate(Int(min(top, next)))
            if Int64(bitrateValue) >= fastRecoverBps { fastRecoverBps = 0 }
        }
        lastIncreaseUs = nowUs
    }

    /// 冷却期过了可以再降；积压比上次下调时又涨了 150ms 以上，400ms 后就可以再降。
    private func decreaseAllowed(_ nowUs: Int64, cooldownUs: Int64, _ delayMs: Int64) -> Bool {
        let since = nowUs.subtractingClamped(lastDecreaseUs)
        return since > cooldownUs || (since > 400_000 && delayMs > lastDecreaseDelayMs + 150)
    }

    /// 实发速率明显低于目标：画面静止。本端刚丢过帧时不算。
    private func appLimited(_ nowUs: Int64) -> Bool {
        if congested || nowUs.subtractingClamped(lastVideoDropUs) < 1_500_000 { return false }
        let send = sendRateBps
        return send > 0 && Double(send) < Self.appLimitedFraction * Double(Int64(bitrateValue).addingClamped(audio ? Self.audioBps : 0))
    }

    /// - Parameter rising: 积压持续上涨期间测得的链路容量，有就直接用，不受应用受限和单次下限约束
    private func decrease(_ nowUs: Int64, factor: Double, rateFactor: Double, rising: Int64?) {
        let current = Int64(bitrateValue)
        var target = Int64(Double(current) * factor)
        let limited = rising == nil && appLimited(nowUs)
        // 只有「链路全程忙」的区间测出的接收速率才代表链路容量；应用受限时连它也不可信
        let capacity = rising ?? (limited ? nil : capacityBps)
        if let capacity = capacity, capacity > 0 {
            let reserve = audio ? Self.audioBps : 0
            let capTarget = Int64(Double(capacity) * rateFactor) - reserve
            if current <= capTarget {
                // 码率已在链路容量以下：剩下的积压是旧数据在排空，再降只会降过头
                provisionalRestoreBps = 0
                lastDecreaseUs = nowUs
                lastDecreaseDelayMs = netDelayUs / 1000
                calmSinceUs = -1
                return
            }
            target = min(target, capTarget)
            ceilingBps = max(Self.minBps, Int64(Double(capacity) * 0.9) - reserve)
            ceilingUntilUs = nowUs.addingClamped((rising != nil && !isLowLatency ? Self.risingCeilingUs : Self.ceilingUs))
        }
        if rising == nil {
            let maxStep = isLowLatency || (capacity ?? 0) > 0 ? Self.maxStepDownFast : Self.maxStepDown
            target = max(target, Int64(Double(current) * maxStep))
        }
        target = max(Self.minBps, target)
        if target < current {
            let estimate = limited ? "不估（应用受限）" : capacity.map { "\($0 / 1000)kbps" } ?? "未知"
            pending.append(.event("下调码率 \(current / 1000) → \(target / 1000)kbps（积压 \(netDelayUs / 1000)ms，接收 \(recvRateBps / 1000)kbps，"
                + "发送 \(sendRateBps / 1000)kbps，链路容量估计 \(estimate)\(rising != nil ? "（积压持续上涨）" : "")）"))
            if limited {
                provisionalRestoreBps = max(provisionalRestoreBps, current)
                provisionalUntilUs = nowUs.addingClamped(Self.provisionalValidUs)
            } else {
                provisionalRestoreBps = 0
                // 快速回升又撞上拥塞，说明那个码率确实过高，之后只慢速试探
                fastRecoverBps = fastStepSinceDecrease ? 0
                    : max(fastRecoverBps, Int64(Double(current) * Self.fastRecoverFraction))
                fastRecoverUntilUs = nowUs.addingClamped(Self.fastRecoverValidUs)
            }
            setBitrate(Int(target))
        }
        lastDecreaseUs = nowUs
        lastDecreaseDelayMs = netDelayUs / 1000
        calmSinceUs = -1
        fastStepSinceDecrease = false
    }

    private func requestKeyFrame(_ nowUs: Int64) {
        if nowUs.subtractingClamped(lastKeyRequestUs) < 300_000 { return }
        lastKeyRequestUs = nowUs
        pending.append(.keyFrame)
    }

    /// 最近约 1 秒对端实际读走的速率，数据不足为 -1。
    private var recvRateBps: Int64 { Self.rate(ackHistory) }
    private var sendRateBps: Int64 { Self.rate(sendHistory) }

    /// 最近 2 秒「链路全程忙」区间的平均接收速率，累计不足 200ms 为 nil。
    private var capacityBps: Int64? {
        var bytes: Int64 = 0, dt: Int64 = 0
        busySamples.forEach { bytes += $0.bytes; dt += $0.dt }
        return dt < 200_000 ? nil : Self.bitsPerSecond(bytes, dt)
    }

    /// 积压持续上涨期间的接收速率，不满足条件为 nil。
    private func risingCapacityBps(_ minSamples: Int) -> Int64? {
        if riseSamples.count < minSamples { return nil }
        var bytes: Int64 = 0, dt: Int64 = 0
        riseSamples.forEach { bytes += $0.bytes; dt += $0.dt }
        return dt > 0 ? Self.bitsPerSecond(bytes, dt) : nil
    }

    /// 如果等下一次报告再下调，积压大约会涨到多高（ms）。没有持续上涨时为 0。
    private func predictedPeakMs(_ delayMs: Int64) -> Int64 {
        if riseSamples.count < Self.riseReports { return 0 }
        var inc: Int64 = 0, dt: Int64 = 0
        riseSamples.forEach { inc += $0.riseMs; dt += $0.dt }
        let k = dt > 0 ? Double(inc) * 1000 / Double(dt) : 0
        if k >= 0.95 { return .max }
        return Int64((Double(delayMs) + k * 100) / (1 - k))
    }

    private static func rate(_ h: Fifo<(at: Int64, bytes: Int64)>) -> Int64 {
        guard h.count >= 2, let a = h.first, let b = h.last else { return -1 }
        let dt = b.at.subtractingClamped(a.at)
        return dt >= 300_000 ? bitsPerSecond(b.bytes - a.bytes, dt) : -1
    }

    /// 普通流量仍按整数乘除。超过约 1.15 TB 才用双宽乘积，商本身超界时饱和。
    static func bitsPerSecond(_ bytes: Int64, _ dtUs: Int64) -> Int64 {
        guard bytes > 0, dtUs > 0 else { return 0 }
        let (bits, overflow) = bytes.multipliedReportingOverflow(by: 8_000_000)
        if !overflow { return bits / dtUs }
        let product = UInt64(bytes).multipliedFullWidth(by: 8_000_000)
        let divisor = UInt64(dtUs)
        guard product.high < divisor else { return .max }
        return Int64(clamping: divisor.dividingFullWidth(product).quotient)
    }

    // MARK: 统计

    struct Snapshot {
        var mode: CastMode
        var bitrate: Int
        var sentBytes: Int64
        var inflightBytes: Int64
        var netDelayMs: Int64
        var rttMs: Int64
        var congested: Bool
        var droppedVideo: Int64
        var droppedAudio: Int64
        var congestionEvents: Int64
    }

    func snapshot() -> Snapshot {
        locked {
            Snapshot(mode: modeValue, bitrate: bitrateValue, sentBytes: sentBytes,
                     inflightBytes: max(0, sentBytes - ackedBytes), netDelayMs: netDelayUs / 1000, rttMs: rttUs / 1000,
                     congested: congested, droppedVideo: droppedVideo, droppedAudio: droppedAudio,
                     congestionEvents: congestionEvents)
        }
    }
}

/// 先进先出队列：出队是 O(1)，空了或攒多了才整理。
struct Fifo<T> {
    private var items: [T?] = []
    private var head = 0

    var count: Int { items.count - head }
    var isEmpty: Bool { count == 0 }
    var first: T? { isEmpty ? nil : items[head] }
    var last: T? { isEmpty ? nil : items[items.count - 1] }

    mutating func append(_ x: T) { items.append(x) }

    @discardableResult
    mutating func removeFirst() -> T? {
        if isEmpty { return nil }
        let x = items[head]
        items[head] = nil // 马上放掉引用，视频帧不多占内存
        head += 1
        if head == items.count {
            items.removeAll(keepingCapacity: items.count < 1024)
            head = 0
        } else if head > 256 && head * 2 > items.count {
            items.removeFirst(head)
            head = 0
        }
        return x
    }

    mutating func removeAll() {
        items.removeAll()
        head = 0
    }

    func forEach(_ body: (T) -> Void) {
        for i in head..<items.count { if let x = items[i] { body(x) } }
    }
}
