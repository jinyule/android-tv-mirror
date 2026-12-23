import CoreGraphics
import Foundation
import MirrorKit

/// 画面在电视上要摆正，需要把系统给的画面转多少（顺时针）。
enum Turn: Int, Sendable {
    case none = 0, cw90 = 90, half = 180, cw270 = 270

    var swapsSides: Bool { self == .cw90 || self == .cw270 }

    /// 系统给录屏画面标的方向，数值借用 CGImagePropertyOrientation，但意思和图片文件里的相反：
    /// iPad 真机上抓下来看，6 时画面的上边在缓冲的右侧（逆时针转才正），8 时在左侧（顺时针转才正），3 是倒着。
    init(orientation: UInt32?) {
        switch orientation {
        case 3, 4: self = .half
        case 6, 7: self = .cw270
        case 5, 8: self = .cw90
        default: self = .none
        }
    }
}

/// 画面里的一块，0～1，左上角为原点。
struct UnitRect: Equatable, Sendable {
    var x0: Double, y0: Double, x1: Double, y1: Double
    static let full = UnitRect(x0: 0, y0: 0, x1: 1, y1: 1)

    var width: Double { x1 - x0 }
    var height: Double { y1 - y0 }

    func close(to o: UnitRect, tolerance: Double = BlackBarDetector.tolerance) -> Bool {
        abs(x0 - o.x0) <= tolerance && abs(y0 - o.y0) <= tolerance
            && abs(x1 - o.x1) <= tolerance && abs(y1 - o.y1) <= tolerance
    }

    /// self 是摆正后画面里的一块，换算成没转之前的画面里的位置。
    func beforeTurn(_ t: Turn) -> UnitRect {
        switch t {
        case .none: return self
        case .half: return UnitRect(x0: 1 - x1, y0: 1 - y1, x1: 1 - x0, y1: 1 - y0)
        case .cw90: return UnitRect(x0: y0, y0: 1 - x1, x1: y1, y1: 1 - x0)
        case .cw270: return UnitRect(x0: 1 - y1, y0: x0, x1: 1 - y0, y1: x1)
        }
    }
}

/// 一次编码的几何布局（安卓 VideoPipeline.layout，DESIGN 第 6 节）。
struct EncodeLayout: Equatable, Sendable {
    /// 摆正后的源尺寸。
    let srcWidth: Int, srcHeight: Int
    /// 裁黑边的结果。
    let barCrop: UnitRect
    /// 真正送去编码的一块（裁黑边，放大铺满时再裁一次）。
    let crop: UnitRect
    let width: Int, height: Int

    func sameOutput(_ o: EncodeLayout?) -> Bool {
        guard let o else { return false }
        return width == o.width && height == o.height && crop.close(to: o.crop)
    }

    /// 先裁黑边，再按填充方式处理横屏内容；竖屏始终完整显示。
    static func make(srcWidth sw: Int, srcHeight sh: Int, barCrop: UnitRect, fit: FitMode,
                     boxLong: Int, boxShort: Int) -> EncodeLayout {
        let cw = Double(sw) * barCrop.width, ch = Double(sh) * barCrop.height
        var crop = barCrop
        var ow = cw, oh = ch
        let target = 16.0 / 9.0
        if cw > ch, abs(cw / ch / target - 1) <= 0.01 {
            ow = ch * target // 已经接近 16:9：按精确 16:9 输出，正好铺满电视
        } else if cw > ch {
            switch fit {
            case .contain: break
            case .cover:
                if cw / ch > target {
                    let keep = ch * target / Double(sw), mid = (crop.x0 + crop.x1) / 2
                    crop.x0 = mid - keep / 2; crop.x1 = mid + keep / 2
                    ow = ch * target
                } else {
                    let keep = cw / target / Double(sh), mid = (crop.y0 + crop.y1) / 2
                    crop.y0 = mid - keep / 2; crop.y1 = mid + keep / 2
                    oh = cw / target
                }
            case .stretch:
                if cw / ch > target { oh = cw / target } else { ow = ch * target }
            }
        }
        let (w, h) = fitToBox(Int(ow.rounded()), Int(oh.rounded()), boxLong: boxLong, boxShort: boxShort)
        return EncodeLayout(srcWidth: sw, srcHeight: sh, barCrop: barCrop, crop: crop, width: w, height: h)
    }

    /// 等比放进框里（横竖屏同一个框），宽高向下取 16 的倍数，不放大；16:9 正好填满时用框的尺寸。
    static func fitToBox(_ w: Int, _ h: Int, boxLong: Int, boxShort: Int) -> (Int, Int) {
        let w = max(1, w), h = max(1, h)
        let scale = min(1, min(Double(boxLong) / Double(w), Double(boxShort) / Double(h)))
        let sw = Double(w) * scale, sh = Double(h) * scale
        if abs(sw - Double(boxLong)) < 1, abs(sh - Double(boxShort)) < 1 { return (boxLong, boxShort) }
        return (max(16, Int(sw + 1e-6) / 16 * 16), max(16, Int(sh + 1e-6) / 16 * 16))
    }
}

/// 电视能力和用户选的清晰度合起来的编码上限（安卓 Caps）。
struct EncodeLimits: Equatable, Sendable {
    var boxLong: Int, boxShort: Int, fps: Int

    static func make(caps: TvCaps, settings: CastSettings) -> EncodeLimits {
        let user = settings.maxHeight == 720 ? (1280, 720) : (1920, 1080)
        let w = caps.maxWidth >= 16 ? caps.maxWidth : 1920, h = caps.maxHeight >= 16 ? caps.maxHeight : 1080
        return EncodeLimits(boxLong: min(max(w, h), user.0), boxShort: min(min(w, h), user.1),
                            fps: caps.maxFps > 0 ? min(60, caps.maxFps) : 30)
    }

    /// 默认码率：1080p30 为 8 / 12 Mbps，按像素率的 0.6 次方缩放，取 0.5 Mbps 的整数倍，再受电视给的总上限约束。
    static func defaultBitrate(mode: CastMode, limits l: EncodeLimits, tvMaxBitrate: Int, audio: Bool) -> Int {
        let ratio = Double(l.boxLong * l.boxShort) / (1920.0 * 1080.0) * Double(max(1, l.fps)) / 30
        let base = mode == .lowLatency ? 8_000_000.0 : 12_000_000.0
        let bps = Int((base * pow(ratio, 0.6) / 500_000).rounded()) * 500_000
        let cap = tvMaxBitrate > 0 ? tvMaxBitrate - (audio ? 1_536_000 + 100 * 16 * 8 : 0) : Int.max
        return max(1_000_000, min(60_000_000, min(bps, cap)))
    }

    static func keyFrameIntervalNs(_ mode: CastMode) -> Int64 { mode == .lowLatency ? 1_000_000_000 : 2_000_000_000 }
}
