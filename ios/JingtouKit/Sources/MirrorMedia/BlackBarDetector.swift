import Foundation

/// 一帧的亮度剖面：每列、每行取样点里最亮和最暗的值（0～255，已经换算成全范围）。
struct LumaProfile: Sendable {
    var colMax: [Int], colMin: [Int], rowMax: [Int], rowMin: [Int]
    /// 取样时跳过两端各这么多：状态栏、导航条横跨黑边，不跳过的话黑边裁不干净。
    static let edgeSkip = 0.07
    static let samples = 128
}

/// 自动裁黑边的判断，和安卓 BlackBarDetector 同一套规则和门槛。
struct BlackBarDetector {
    static let blackMax = 20
    static let blackSpread = 12
    static let darkFrameMax = 48
    static let tolerance = 0.006
    static let stableNs: Int64 = 1_000_000_000
    static let minCooldownNs: Int64 = 3_000_000_000
    static let maxCooldownNs: Int64 = 60_000_000_000
    private static let longAgo = Int64.min / 2

    private(set) var current = UnitRect.full
    private var candidate: UnitRect?
    private var candidateSinceNs: Int64 = 0
    private var lastChangeNs = longAgo
    private var cooldownNs = minCooldownNs

    mutating func reset() { self = BlackBarDetector() }

    /// 喂一次检测结果（nil = 看不出来），返回裁剪区域变没变。放大立即生效，收紧要稳定 1 秒并过了冷却。
    mutating func update(_ detected: UnitRect?, nowNs: Int64) -> Bool {
        guard let d = detected else { candidate = nil; return false }
        let t = Self.tolerance
        if d.x0 < current.x0 - t || d.y0 < current.y0 - t || d.x1 > current.x1 + t || d.y1 > current.y1 + t {
            cooldownNs = nowNs - lastChangeNs < 30_000_000_000
                ? min(Self.maxCooldownNs, cooldownNs * 2) : Self.minCooldownNs
            current = UnitRect(x0: min(current.x0, d.x0), y0: min(current.y0, d.y0),
                               x1: max(current.x1, d.x1), y1: max(current.y1, d.y1))
            candidate = nil
            lastChangeNs = nowNs
            return true
        }
        if d.close(to: current) { candidate = nil; return false }
        guard let c = candidate, d.close(to: c) else {
            candidate = d
            candidateSinceNs = nowNs
            return false
        }
        if nowNs - candidateSinceNs >= Self.stableNs, nowNs - lastChangeNs >= cooldownNs {
            current = d
            candidate = nil
            if nowNs - lastChangeNs >= Self.maxCooldownNs { cooldownNs = Self.minCooldownNs }
            lastChangeNs = nowNs
            return true
        }
        return false
    }

    // MARK: 单帧

    /// 内容区域；全黑或整幅太暗时返回 nil。
    static func analyze(_ p: LumaProfile) -> UnitRect? {
        let w = p.colMax.count, h = p.rowMax.count
        guard w > 0, h > 0 else { return nil }
        let cols = (0..<w).map { isBlack(p.colMax[$0], p.colMin[$0]) }
        let rows = (0..<h).map { isBlack(p.rowMax[$0], p.rowMin[$0]) }
        if !cols.contains(false) { return nil }
        let x = axis(cols), y = axis(rows)
        guard (p.colMax[x.0..<(w - x.1)].max() ?? 0) >= darkFrameMax else { return nil }
        return UnitRect(x0: Double(x.0) / Double(w), y0: Double(y.0) / Double(h),
                        x1: Double(w - x.1) / Double(w), y1: Double(h - y.1) / Double(h))
    }

    static func isBlack(_ max: Int, _ min: Int) -> Bool { max <= blackMax && max - min <= blackSpread }

    static func axis(_ black: [Bool]) -> (Int, Int) {
        let n = Double(black.count)
        var a = edgeBar(black), b = edgeBar(black.reversed())
        if Double(a) < n * 0.03 { a = 0 }
        if Double(b) < n * 0.03 { b = 0 }
        if (a == 0) != (b == 0), Double(max(a, b)) < n * 0.10 { return (0, 0) }
        if n - Double(a + b) < n * 0.20 { return (0, 0) }
        return (a, b)
    }

    /// 从起点数黑边：允许贴边一条细的非黑条，但它后面要紧跟一大段黑。
    static func edgeBar(_ black: [Bool]) -> Int {
        let n = Double(black.count)
        let strip = black.firstIndex(of: true) ?? black.count
        if strip == black.count || Double(strip) > n * 0.06 { return 0 }
        let end = black[strip...].firstIndex(of: false) ?? black.count
        let run = end - strip
        if strip > 0, Double(run) < max(n * 0.04, Double(strip) * 2) { return 0 }
        return end
    }

    /// 去掉四边各 7% 以后，中间是不是整块纯黑（系统不让录的画面投出来就是这样）。
    static func pureBlack(_ p: LumaProfile) -> Bool {
        func check(_ v: [Int]) -> Bool {
            let skip = Int((Double(v.count) * LumaProfile.edgeSkip).rounded(.up))
            guard v.count > skip * 2 else { return false }
            return !v[skip..<(v.count - skip)].contains { $0 > 4 }
        }
        return check(p.colMax) && check(p.rowMax)
    }
}

/// 整屏判黑的取样节奏（安卓 BlackSampler）：不逐帧读，画面停住后只为最后一张没看过的补读一次。
struct BlackSampler {
    private static let intervalNs: Int64 = 1_000_000_000
    private static let staleNs: Int64 = 2_000_000_000
    private var unseenSinceNs: Int64?
    private var lastNs: Int64?
    private var blackSinceNs: Int64?

    mutating func onNewFrame(_ nowNs: Int64) { if unseenSinceNs == nil { unseenSinceNs = nowNs } }

    private func stale(_ nowNs: Int64) -> Bool { unseenSinceNs.map { nowNs - $0 > Self.staleNs } ?? false }

    func due(_ nowNs: Int64) -> Bool {
        unseenSinceNs != nil && (lastNs.map { nowNs - $0 >= Self.intervalNs } ?? true)
    }

    mutating func onSample(black: Bool, nowNs: Int64) {
        if !black { blackSinceNs = nil } else if blackSinceNs == nil || stale(nowNs) { blackSinceNs = nowNs }
        unseenSinceNs = nil
        lastNs = nowNs
    }

    /// 到此刻连续黑了多久，0 = 不黑或说不准。
    func blackForMs(_ nowNs: Int64) -> Int64 {
        guard let s = blackSinceNs, !stale(nowNs) else { return 0 }
        return max(1, (nowNs - s) / 1_000_000)
    }
}

/// 「电视上此刻该写着黑屏说明」（BEHAVIOR-SPEC 第 53、60 节）：连续黑满 5 秒，其中至少 3 秒听得到声音；一亮就撤。
/// 手机上的卡片说几次、亮多久才收，由会话和界面按同一节的规则处理。
struct BlackScreenJudge {
    static let blackMs: Int64 = 5_000
    static let soundTicks = 3
    private(set) var on = false
    private var sounds = 0
    private var startMs: Int64?
    private var floorMs = Int64.min / 2

    /// 每秒喂一次；返回状态变没变。
    mutating func tick(nowMs: Int64, counting: Bool, blackForMs: Int64, sound: Bool) -> Bool {
        let before = on
        if !counting { floorMs = nowMs }
        if !counting || blackForMs <= 0 {
            startMs = nil
            sounds = 0
            on = false
            return before
        }
        let start = max(nowMs - blackForMs, floorMs)
        if startMs.map({ start > $0 + 300 }) ?? true { startMs = start; sounds = 0 }
        if sound { sounds += 1 }
        on = nowMs - (startMs ?? nowMs) >= Self.blackMs && sounds >= Self.soundTicks
        return on != before
    }
}
