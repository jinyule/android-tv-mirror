import Foundation

/// 网络慢不慢（BEHAVIOR-SPEC 第 53 节）：最近 20 秒里有 12 秒以上「吃力」就算慢。每秒喂一次，只读、不影响拥塞控制。
struct SlowNetJudge {
    static let window = 20
    static let badSeconds = 12
    /// 刚连上、刚换模式 / 清晰度 / 能力之后，这么久不算。
    static let warmupMs: Int64 = 15_000
    static let rateFraction = 0.5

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
    }

    private var ring = [Bool](repeating: false, count: window)
    private var next = 0
    private var quietUntilMs: Int64 = 0
    private var lastEvents: Int64 = -1

    var slow: Bool { ring.filter { $0 }.count >= Self.badSeconds }

    mutating func reset(_ nowMs: Int64) {
        ring = [Bool](repeating: false, count: Self.window)
        lastEvents = -1
        quietUntilMs = nowMs + Self.warmupMs
    }

    mutating func tick(_ nowMs: Int64, _ s: Sample) {
        let newEvent = lastEvents >= 0 && s.congestionEvents > lastEvents
        lastEvents = s.congestionEvents
        if nowMs < quietUntilMs { return }
        ring[next] = newEvent || Self.struggling(s)
        next = (next + 1) % Self.window
    }

    static func struggling(_ s: Sample) -> Bool {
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
    enum Kind { case none, black, slow }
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
        /// 现在编码用的框比 720p 大。
        var above720 = false
        var net: SlowNetJudge.Sample?
    }

    private var black = BlackTipJudge()
    private var net = SlowNetJudge()
    private var slowUsed = false
    private var slowOn = false
    private var slowOwed = false
    private var slowRepeated = false
    private var lastPopupMs = Int64.min / 2
    private(set) var show = Kind.none
    /// 此刻网络慢（连接详情用，不管提醒过没有）。
    private(set) var netSlow = false

    /// - Returns: 要显示的变了
    @discardableResult
    mutating func tick(_ now: Int64, _ i: Input) -> Bool {
        let blackDue = black.tick(now, counting: i.steady && i.wholeScreen && i.screenUsable, blackForMs: i.blackForMs,
                                  sound: i.sound, selfFront: i.selfFront)
        if i.steady, let s = i.net { net.tick(now, s) }
        netSlow = net.slow
        if !i.above720 { slowOn = false }
        let gap = now - lastPopupMs >= Self.popupGapMs
        var popped = Kind.none
        if blackDue && gap {
            black.said(now)
            popped = .black
            slowOwed = slowOn && !slowRepeated
        } else if i.steady && gap && i.above720 && netSlow && !black.on && !black.black
                    && (!slowUsed || slowOn && slowOwed) {
            slowRepeated = slowUsed
            slowOwed = false
            slowUsed = true
            slowOn = true
            popped = .slow
        }
        if popped != .none { lastPopupMs = now }
        return update(i.steady, popped)
    }

    private mutating func update(_ steady: Bool, _ popped: Kind) -> Bool {
        let k: Kind = !steady ? .none : black.on ? .black : slowOn ? .slow : .none
        if popped == .none && k == show { return false }
        show = k
        return true
    }

    /// 新连接、换了模式 / 清晰度 / 电视能力：网络重新算。
    mutating func netChanged(_ now: Int64) {
        net.reset(now)
        netSlow = false
    }

    /// 用户答了「网络有点慢」。返回真有这条在等回答。
    mutating func answerSlow() -> Bool {
        if !slowOn { return false }
        slowOn = false
        _ = update(show != .none, .none)
        return true
    }

    mutating func dismissBlack() -> Bool {
        if !black.on { return false }
        black.dismiss()
        _ = update(show != .none, .none)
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
