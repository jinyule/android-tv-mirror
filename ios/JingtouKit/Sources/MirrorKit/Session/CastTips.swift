import Foundation

/// 网络慢不慢（BEHAVIOR-SPEC 第 53 节）。两种都算慢：一直吃力，或者一停一停。每秒喂一次，只读、不影响拥塞控制。
struct SlowNetJudge {
    /// 最近这么多秒里，有 `badSeconds` 秒以上吃力。门槛用真机日志回放定的（SlowNetReplayTests）。
    static let window = 12
    static let badSeconds: Int64 = 9
    static let rateFraction = 0.5
    /// 吃力得厉害的可以早说：真慢时码率会掉到上限的四分之一以下，短抖动不会。
    static let heavyWindow = 8
    static let heavySeconds: Int64 = 6
    static let heavyFraction = 0.25
    /// 最近这么多秒里，停了 `stallsNeeded` 次以上。
    static let stallWindow = 15
    static let stallsNeeded: Int64 = 3
    /// 刚连上、换电视、换清晰度、电视能力变了以后，这么久不算。
    static let warmupMs: Int64 = 8_000
    /// 换模式以后这么久不算。
    static let modeWarmupMs: Int64 = 15_000

    struct Sample {
        var mode: CastMode
        var bitrate: Int
        var maxBitrate: Int
        /// 实际发出的速率（含声音）。
        var sendBps: Int64
        var audio: Bool
        var delayMs: Int64
        var rttMs: Int64
        var congested: Bool
        var congestionEvents: Int64
        /// 这条连接上一共停过几次，见 `StallCounter`。
        var stalls: Int64 = 0
    }

    /// 最近几秒的合计。
    private struct Recent {
        private var ring: [Int64]
        private var next = 0
        private(set) var sum: Int64 = 0

        init(_ seconds: Int) { ring = [Int64](repeating: 0, count: seconds) }

        mutating func add(_ v: Int64) {
            sum += v - ring[next]
            ring[next] = v
            next = (next + 1) % ring.count
        }
    }

    private var bad = Recent(window)
    private var heavy = Recent(heavyWindow)
    private var stalled = Recent(stallWindow)
    private var quietUntilMs: Int64 = 0
    private var lastEvents: Int64 = -1
    private var lastStalls: Int64 = -1

    var slow: Bool { bad.sum >= Self.badSeconds || heavy.sum >= Self.heavySeconds || stalled.sum >= Self.stallsNeeded }

    /// 重新开始算。接连几样一起变时，不算的时间取最晚结束的那个。
    mutating func reset(_ nowMs: Int64, quietMs: Int64 = warmupMs) {
        let until = max(quietUntilMs, nowMs + quietMs)
        self = SlowNetJudge()
        quietUntilMs = until
    }

    mutating func tick(_ nowMs: Int64, _ s: Sample) {
        let newEvent = lastEvents >= 0 && s.congestionEvents > lastEvents
        // 换了连接会从 0 数起
        let newStalls = lastStalls >= 0 ? max(0, s.stalls - lastStalls) : 0
        lastEvents = s.congestionEvents
        lastStalls = s.stalls
        if nowMs < quietUntilMs { return }
        bad.add(newEvent || Self.struggling(s, Self.rateFraction) ? 1 : 0)
        heavy.add(newEvent || Self.struggling(s, Self.heavyFraction) ? 1 : 0)
        stalled.add(newStalls)
    }

    static func struggling(_ s: Sample, _ rateFraction: Double) -> Bool {
        let limit = s.mode == .quality ? CongestionController.qDecreaseMs : CongestionController.llCongestMs
        if s.congested || s.delayMs > limit + s.rttMs { return true }
        let want = Int64(s.bitrate) + (s.audio ? CongestionController.audioBps : 0)
        let full = Double(s.sendBps) >= CongestionController.appLimitedFraction * Double(want)
        return full && Double(s.bitrate) <= rateFraction * Double(s.maxBitrate)
    }
}

/// 「电视上是黑的？」要不要说、什么时候撤（第 53 节）。每秒喂一次，按「一段黑」算一次：黑过以后要连续亮 30 秒才算这段结束。
/// 电视上的字（第 60 节）另外判断，见 `onTv`。
struct BlackTipJudge {
    static let blackMs: Int64 = 5_000
    static let soundTicksNeeded = 3
    static let clearMs: Int64 = 8_000
    static let newSegmentMs: Int64 = 30_000
    static let popupGraceMs: Int64 = 12_000
    static let maxPerSession = 3
    static let tvDelayMs: Int64 = 2_000
    private static let sameStartMs: Int64 = 300

    private var floorMs = Int64.min / 2
    private var startMs: Int64 = -1
    private var soundTicks = 0
    private var clearSinceMs: Int64 = -1
    private var graceUntilMs: Int64 = 0
    private var spoken = false
    /// 说过了、画面还没恢复。
    private(set) var on = false
    private var count = 0
    private var tvDue = false
    private var tvWasDue = false
    private var tvNotBeforeMs = Int64.min / 2
    private var tvClosed = false
    private var tvClearSinceMs: Int64 = -1

    /// 此刻正黑着。
    var black: Bool { startMs >= 0 }

    /// - Returns: 该说了
    mutating func tick(_ nowMs: Int64, counting: Bool, blackForMs: Int64, sound: Bool, selfFront: Bool) -> Bool {
        let due = judge(nowMs, counting, blackForMs, sound, selfFront)
        if !counting || blackForMs > 0 || selfFront {
            tvClearSinceMs = -1
        } else {
            if tvClearSinceMs < 0 { tvClearSinceMs = nowMs }
            if nowMs - tvClearSinceMs >= Self.clearMs { tvClosed = false }
        }
        tvWasDue = tvDue
        tvDue = onTv(nowMs)
        return due
    }

    private mutating func judge(_ nowMs: Int64, _ counting: Bool, _ blackForMs: Int64, _ sound: Bool, _ selfFront: Bool) -> Bool {
        if !counting {
            floorMs = nowMs
            startMs = -1
            soundTicks = 0
            clearSinceMs = -1
            return false
        }
        if blackForMs <= 0 {
            startMs = -1
            soundTicks = 0
            if selfFront || nowMs < graceUntilMs {
                clearSinceMs = -1
                return false
            }
            if clearSinceMs < 0 { clearSinceMs = nowMs }
            if nowMs - clearSinceMs >= Self.clearMs { on = false }
            if nowMs - clearSinceMs >= Self.newSegmentMs { spoken = false }
            return false
        }
        clearSinceMs = -1
        let start = max(nowMs - blackForMs, floorMs)
        if startMs < 0 || start > startMs + Self.sameStartMs {
            startMs = start
            soundTicks = 0
        }
        if sound { soundTicks += 1 }
        return !spoken && count < Self.maxPerSession && blackWithSound(nowMs)
    }

    private func blackWithSound(_ nowMs: Int64) -> Bool {
        startMs >= 0 && nowMs - startMs >= Self.blackMs && soundTicks >= Self.soundTicksNeeded
    }

    /// 真的说出去了。
    mutating func said(_ nowMs: Int64) {
        spoken = true
        on = true
        count += 1
        if !tvWasDue { tvNotBeforeMs = nowMs + Self.tvDelayMs }
        graceUntilMs = nowMs + Self.popupGraceMs
    }

    mutating func dismiss() {
        on = false
        tvClosed = true
    }

    /// 电视上此刻该写着。
    func onTv(_ nowMs: Int64) -> Bool { !tvClosed && nowMs >= tvNotBeforeMs && blackWithSound(nowMs) }
}

/// 投屏中的两种提示：「电视上是黑的？」和「网络有点慢」。决定此刻该显示哪一条，不同时出现。
struct CastTips {
    enum Kind: Equatable { case none, black, slow(SlowTip) }
    /// 两次提示至少隔这么久。
    static let popupGapMs: Int64 = 15_000

    struct Input {
        /// 已连上、没在切换电视。
        var steady = false
        var wholeScreen = true
        var screenUsable = true
        var blackForMs: Int64 = 0
        var sound = false
        var selfFront = false
        var lowLatency = true
        /// 现在编码用的框比 720p 大。
        var above720 = false
        var net: SlowNetJudge.Sample?

        /// 网络慢时该建议什么；nil 是没什么可换的了。
        var advice: SlowTip? { lowLatency ? .quality : above720 ? .res720 : nil }
    }

    private var black = BlackTipJudge()
    private var net = SlowNetJudge()
    /// 这次投屏问过的，每条只问一次。
    private var asked: Set<SlowTip> = []
    /// 答过「不用」，这次投屏都不再问。
    private var declined = false
    /// 在等回答的那条。
    private var waiting: SlowTip?
    private var owed = false
    private var repeated = false
    private var lastPopupMs = Int64.min / 2
    private(set) var show = Kind.none
    /// 「网络有点慢」该弹过几次通知。
    private(set) var slowPopups = 0
    /// 此刻网络慢（连接详情用，不管提醒过没有）。
    private(set) var netSlow = false

    /// - Returns: 要显示的变了
    @discardableResult
    mutating func tick(_ now: Int64, _ i: Input) -> Bool {
        let blackDue = black.tick(now, counting: i.steady && i.wholeScreen && i.screenUsable, blackForMs: i.blackForMs,
                                  sound: i.sound, selfFront: i.selfFront)
        if i.steady, let s = i.net { net.tick(now, s) }
        netSlow = net.slow
        let advice = i.advice
        // 用户或电视遥控器自己换了，这条建议就没用了
        if waiting != advice { waiting = nil }
        let gap = now - lastPopupMs >= Self.popupGapMs
        var popped = false
        if blackDue && gap {
            black.said(now)
            popped = true
            owed = waiting != nil && !repeated
        } else if let advice, i.steady, gap, netSlow, !black.on, !black.black, !declined,
                  !asked.contains(advice) || waiting != nil && owed {
            if asked.contains(advice) { repeated = true }
            owed = false
            asked.insert(advice)
            waiting = advice
            slowPopups += 1
            popped = true
        }
        if popped { lastPopupMs = now }
        return update(i.steady, popped)
    }

    private mutating func update(_ steady: Bool, _ popped: Bool = false) -> Bool {
        let k: Kind = !steady ? .none : black.on ? .black : waiting.map { .slow($0) } ?? .none
        if !popped && k == show { return false }
        show = k
        return true
    }

    /// 新连接、换了模式 / 清晰度 / 电视能力：网络重新算。
    mutating func netChanged(_ now: Int64, mode: Bool = false) {
        net.reset(now, quietMs: mode ? SlowNetJudge.modeWarmupMs : SlowNetJudge.warmupMs)
        netSlow = false
    }

    /// 用户答了「网络有点慢」。返回真有这条在等回答：通知上的按钮可能点晚了。
    mutating func answerSlow(_ tip: SlowTip, accept: Bool) -> Bool {
        if waiting != tip { return false }
        waiting = nil
        if !accept { declined = true }
        _ = update(show != .none)
        return true
    }

    mutating func dismissBlack() -> Bool {
        if !black.on { return false }
        black.dismiss()
        _ = update(show != .none)
        return true
    }

    func blackOnTv(_ now: Int64) -> Bool { black.onTv(now) }
}

/// 「电视上是黑的」什么时候告诉电视（第 60 节）：要写着的时候每 2 秒重说一遍；换了连接从头来。
struct TvTipSender {
    private var link: ObjectIdentifier?
    /// 电视上正写着（最后一次发的是写）。
    private(set) var on = false
    private var sentAtMs: Int64 = 0

    /// 要发的代号，不用发时为 nil。
    mutating func next(_ nowMs: Int64, link: AnyObject?, supported: Bool, want: Bool) -> String? {
        let id = link.map(ObjectIdentifier.init)
        if id != self.link {
            self.link = id
            on = false
        }
        if link == nil || !supported { return nil }
        if !want {
            if !on { return nil }
            on = false
            return TvTip.none
        }
        if on && nowMs - sentAtMs < TvTip.repeatMs { return nil }
        on = true
        sentAtMs = nowMs
        return TvTip.black
    }
}
