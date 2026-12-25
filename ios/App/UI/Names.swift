import Foundation
import MirrorKit

/// 真的控制器才有的几样，演示用的不必写。
@MainActor
protocol TvListKeeping {
    /// 这台有没有记录。`TvRecord` 自己看不出来：扫过码、没投过、正在线的那台，和只是搜到的一模一样。
    func isRecorded(_ id: String) -> Bool
    /// 手填的、不在局域网里的：搜索找不到它，但能投。
    func isOffLan(_ id: String) -> Bool
    /// 首页开在前台、没在投时为 true：电视后来开了、关了、改了名，自己跟着变。
    func watchTvs(_ on: Bool)
    /// 扫的码问清楚了，不是先给的那台，是另一台。
    var onScannedAnother: ((_ first: TvRecord, _ real: TvRecord) -> Void)? { get nonmutating set }
}

extension AppModel {
    /// 有记录的（投过、扫过、手动加的）才有名字可起、有东西可删；只是搜到的没有。
    func recorded(_ tv: TvRecord) -> Bool {
        tv.lastUsed != nil || tv.renamed || tv.online != true || (cast as? TvListKeeping)?.isRecorded(tv.id) == true
    }
}

/// 名字外面加「」。
func q(_ tv: TvRecord) -> String { "「\(tv.showName)」" }

/// 起名的规则和安卓一致：连续空白并成一个，最多 12 个字。
enum TvNaming {
    static let limit = 12
    static let presets = ["客厅", "主卧", "次卧", "书房", "餐厅", "爸妈家"]

    static func clean(_ s: String) -> String {
        let joined = s.split(whereSeparator: { $0.isWhitespace || $0 == "\u{200B}" || $0 == "\u{FEFF}" }).joined(separator: " ")
        return String(joined.prefix(limit)).trimmingCharacters(in: .whitespaces)
    }
}

/// 计时：0:14、12:23、1:02:03。
func clock(_ seconds: Int) -> String {
    let s = max(0, seconds)
    return s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String(format: "%d:%02d", s / 60, s % 60)
}

func clock(since: Date, now: Date = Date()) -> String { clock(Int(now.timeIntervalSince(since))) }
