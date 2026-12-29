import Foundation

/// 帧节拍（安卓 FramePacer 的时间规则，纯逻辑，时间一律用纳秒）。
/// - 新画面一到、离上一帧够久就出；片源比目标帧率快时用额度限速。
/// - 画面不动时系统不给新帧：离上一个真实帧满 max(2I, 66.7ms) 起重复上一帧，之后每 I 一次，电视不断流。
struct FrameClock {
    private(set) var intervalNs: Int64 = 1_000_000_000 / 30
    private(set) var toleranceNs: Int64 = 2_000_000
    private var lastDrawNs = Int64.min / 4
    private var lastRealDrawNs = Int64.min / 4
    private var lastPtsNs: Int64 = 0
    private var creditNs: Int64 = 0
    private var creditAtNs: Int64 = 0
    private var arrivals: [Int64] = []
    private(set) var haveFrame = false
    private(set) var newFrame = false

    mutating func configure(fps: Int, nowNs: Int64) {
        intervalNs = 1_000_000_000 / Int64(max(1, fps))
        toleranceNs = min(2_000_000, intervalNs / 12)
        creditNs = intervalNs
        creditAtNs = nowNs
    }

    /// 编码器重建后马上用手上的画面出一帧，不用等下一张新画面。
    mutating func drawSoon() { if haveFrame { newFrame = true } }

    mutating func arrived(_ nowNs: Int64) {
        arrivals.append(nowNs)
        if arrivals.count > 256 { arrivals.removeFirst(64) }
        haveFrame = true
        newFrame = true
    }

    private mutating func tooFast(_ nowNs: Int64) -> Bool {
        while let f = arrivals.first, nowNs - f > 1_000_000_000 { arrivals.removeFirst() }
        return Int64(arrivals.count) * intervalNs > 1_100_000_000
    }

    private var repeatAfterNs: Int64 { lastRealDrawNs + max(2 * intervalNs, 66_700_000) - toleranceNs }

    /// 现在该不该出一帧。
    mutating func shouldDraw(_ nowNs: Int64) -> Bool {
        guard haveFrame else { return false }
        creditNs = min(intervalNs + intervalNs / 2, creditNs + (nowNs - creditAtNs))
        creditAtNs = nowNs
        guard nowNs >= lastDrawNs + intervalNs - toleranceNs else { return false }
        if newFrame { return creditNs >= intervalNs || !tooFast(nowNs) }
        return creditNs >= intervalNs && nowNs >= repeatAfterNs
    }

    /// 下一次该看的时刻；还没有画面时为 nil。
    mutating func nextCheck(_ nowNs: Int64) -> Int64? {
        guard haveFrame else { return nil }
        let gap = lastDrawNs + intervalNs - toleranceNs
        let credit = creditAtNs + max(0, intervalNs - creditNs)
        if newFrame { return tooFast(nowNs) ? max(gap, credit) : gap }
        return max(gap, credit, repeatAfterNs)
    }

    /// 采集时刻比现在早这么多就不算新画面：等电视按确认、断线重连时手上那张可能是几十秒前的，
    /// 照用旧时刻，电视会以为积压了几十秒。留 200 ms 是给编码器偶尔忙一下的余量。
    static let staleNs: Int64 = 200_000_000

    /// 记一帧，返回它的时间戳：刚采到的帧用采集时刻，重复的、放久了的用当前时刻，间隔不小于 I − 容差。
    mutating func drawn(_ nowNs: Int64, sourcePtsNs: Int64) -> Int64 {
        // 采集时钟偶尔也会超前。过远的未来值一旦采用，后续正常帧会被最小间隔一直推着走。
        let (age, overflow) = nowNs.subtractingReportingOverflow(sourcePtsNs)
        var pts = newFrame && sourcePtsNs > 0 && !overflow && (-Self.staleNs...Self.staleNs).contains(age) ? sourcePtsNs : nowNs
        if lastPtsNs > 0 {
            let (next, overflow) = lastPtsNs.addingReportingOverflow(intervalNs - toleranceNs)
            pts = max(pts, overflow ? .max : next)
        }
        lastPtsNs = pts
        lastDrawNs = nowNs
        creditNs = max(0, creditNs - intervalNs)
        if newFrame { lastRealDrawNs = nowNs }
        newFrame = false
        return pts
    }
}

/// 自动降档：编码跟不上或内存快到上限时往下退一档。只降不回，免得来回跳；下一次投屏重新从最高档开始。
struct LoadGovernor {
    enum Step: Int, Sendable { case full = 0, half, small }
    private(set) var step = Step.full
    /// 漏桶：跟不上的一秒加 2，好的一秒减 1，攒到 16 就降。一直跟不上是 8 秒；
    /// 一阵一阵的（比如游戏）也攒得起来，偶尔几秒会自己漏光。
    private var level = 0
    private static let full = 16
    private var quietUntilNs: Int64 = 0

    /// 重建编码器后的头几秒不算：多半是刚开始投，或者刚切到别的 App、系统把编码器收走了一次，这几秒本来就乱。
    mutating func rebuilt(_ nowNs: Int64) { quietUntilNs = nowNs + 5_000_000_000; level = 0 }

    /// 每秒一次。skipped = 编码器还没腾出手、只好跳过的帧；short = 该出的新画面少出了几帧；
    /// busy = 每帧缩放加送编码平均用掉一个帧间隔的几成；freeMemory = 进程离上限还有多少字节（拿不到传 nil）。返回这次有没有降档。
    mutating func tick(nowNs: Int64, encoded: Int, skipped: Int, short: Int, busy: Double, freeMemory: Int?, hot: Bool) -> Bool {
        guard step != .small else { return false }
        if let m = freeMemory, m > 0, m < 6 << 20 {
            step = .small
            level = 0
            return true
        }
        guard nowNs >= quietUntilNs else { return false }
        // 没少出画面就不降：画面不动时芯片会降频，单帧处理自然变慢，那不是跟不上。
        // 处理太慢时，来不及取的画面直接被新的盖掉，不算在 skipped 里，所以单帧慢的时候再看少出了几帧
        let lost = max(skipped, busy > 0.9 ? short : 0), total = encoded + lost
        // 减到 30 帧是拿流畅换稳，所以要真的跑不到 40 帧、并且老是这样才划算；偶尔跳几帧不管
        let behind = total >= 10 && Double(lost) > Double(total) / 3
        level = behind || hot ? level + 2 : max(0, level - 1)
        guard level >= Self.full else { return false }
        level = 0
        step = step == .full ? .half : .small
        return true
    }

    /// 第一档先减到 30 帧（清晰度不变），再不行降到 720p。
    func apply(_ l: EncodeLimits) -> EncodeLimits {
        var l = l
        if step.rawValue >= Step.half.rawValue { l.fps = min(l.fps, 30) }
        if step == .small { l.boxLong = min(l.boxLong, 1280); l.boxShort = min(l.boxShort, 720) }
        return l
    }
}
