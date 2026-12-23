import SwiftUI
import UIKit

/// 颜色和安卓手机端同一套（docs/spec/IMPL-SPEC.md 第 2.1.1 节），跟随系统的浅色 / 深色。
enum Palette {
    static let bg = dynamic(day: 0xFFF4F0E9, night: 0xFF0B0B0D)
    static let surface1 = dynamic(day: 0xFFFFFDF9, night: 0xFF151517)
    static let surface2 = dynamic(day: 0xFFEAE5DC, night: 0xFF1E1D21)
    static let surface3 = dynamic(day: 0xFFE0DAD0, night: 0xFF26252A)
    static let line = dynamic(day: 0x171B1915, night: 0x14EFEAE2)
    static let line2 = dynamic(day: 0x2E1B1915, night: 0x29EFEAE2)
    static let text1 = dynamic(day: 0xFF1B1915, night: 0xFFEFEAE2)
    static let text2 = dynamic(day: 0xFF5F584F, night: 0xFFA8A29A)
    static let text3 = dynamic(day: 0xFF6B645B, night: 0xFF8C877E)
    static let amber = dynamic(day: 0xFFE9A93A, night: 0xFFF3B54A)
    static let amberText = dynamic(day: 0xFF8A5A00, night: 0xFFF3B54A)
    static let amberSoft = dynamic(day: 0x29E9A93A, night: 0x1FF3B54A)
    static let amberLine = dynamic(day: 0x8CB07414, night: 0x73F3B54A)
    static let ink = Color(argb: 0xFF1A1408)
    static let red = dynamic(day: 0xFFA33A2A, night: 0xFFF06A55)
    static let redSoft = dynamic(day: 0x17A33A2A, night: 0x1FF06A55)
    static let screenBg = dynamic(day: 0xFFFFFDF9, night: 0xFF0E0E10)
    static let screenBorder = dynamic(day: 0x1A1B1915, night: 0x1AEFEAE2)
    static let screenChip = dynamic(day: 0xFF3D3830, night: 0xFFD9D3CA)
    static let screenLine = dynamic(day: 0x291B1915, night: 0x29EFEAE2)
    static let progTrack = dynamic(day: 0x141B1915, night: 0x0FEFEAE2)
    static let glow = dynamic(day: 0xFFE9A93A, night: 0xFFF3B54A)
    static let snackBg = dynamic(day: 0xFF1B1915, night: 0xFF2B2A2F)
    static let snackText = dynamic(day: 0xFFF4F0E9, night: 0xFFEFEAE2)
    static let snackIcon = dynamic(day: 0xFFE9A93A, night: 0xFFF3B54A)

    private static func dynamic(day: UInt32, night: UInt32) -> Color {
        Color(UIColor { $0.userInterfaceStyle == .dark ? UIColor(argb: night) : UIColor(argb: day) })
    }
}

extension UIColor {
    convenience init(argb: UInt32) {
        self.init(red: CGFloat((argb >> 16) & 0xFF) / 255, green: CGFloat((argb >> 8) & 0xFF) / 255,
                  blue: CGFloat(argb & 0xFF) / 255, alpha: CGFloat(argb >> 24) / 255)
    }
}

extension Color {
    init(argb: UInt32) { self.init(UIColor(argb: argb)) }
}

enum Metrics {
    /// iOS 26 起系统列表的圆角变大，自绘的卡片跟着走，放在一起才像一套。
    static var card: CGFloat {
        if #available(iOS 26, *) { return 26 }
        return 10
    }
    static let ctaHeight: CGFloat = 56
    static let touch: CGFloat = 44
    /// 单栏时内容最宽多少（iPad 竖屏、分屏）。
    static let columnMax: CGFloat = 620
}

/// 跟随系统「文字大小」的字号。
private struct ScaledFont: ViewModifier {
    @Environment(\.sizeCategory) private var category
    let size: CGFloat
    let weight: Font.Weight
    let digits: Bool
    /// 固定版位里的字（主按钮、标签）放大有上限，再大就把版面撑坏了。
    let limit: CGFloat

    func body(content: Content) -> some View {
        let traits = UITraitCollection(preferredContentSizeCategory: UIContentSizeCategory(category))
        let scaled = min(UIFontMetrics.default.scaledValue(for: size, compatibleWith: traits), size * limit)
        let font = Font.system(size: scaled, weight: weight)
        return content.font(digits ? font.monospacedDigit() : font)
    }
}

extension View {
    func jt(_ size: CGFloat, _ weight: Font.Weight = .regular, digits: Bool = false, limit: CGFloat = 2.4) -> some View {
        modifier(ScaledFont(size: size, weight: weight, digits: digits, limit: limit))
    }

    /// iPad 上窗口没占满屏幕时，系统在左上角放关闭、缩小、放大三个钮；顶栏左边让开它们。
    @ViewBuilder func clearOfWindowControls() -> some View {
        if #available(iOS 26, *) { containerCornerOffset(.leading, sizeToFit: true) } else { self }
    }

    /// 卡片底：底色、圆角、一像素描边。
    func card(_ fill: Color = Palette.surface1, line: Color = Palette.line) -> some View {
        background(RoundedRectangle(cornerRadius: Metrics.card, style: .continuous).fill(fill))
            .overlay(RoundedRectangle(cornerRadius: Metrics.card, style: .continuous).strokeBorder(line, lineWidth: 1))
    }
}

enum Device {
    static var isPad: Bool { UIDevice.current.userInterfaceIdiom == .pad }
    static var systemName: String { isPad ? "iPadOS" : "iOS" }
}

/// 文案里都写「手机」，在 iPad 上换成「iPad」，和汉字挨着时补上空格。
func t(_ text: String) -> String { Device.isPad ? padWording(text) : text }

func padWording(_ text: String) -> String {
    var out = ""
    // 引用电视屏幕上的原话，电视上写的就是「手机」，不能换
    let quoted = "「在手机上输入电视地址」", mark = "\u{E000}"
    var rest = Substring(text.replacingOccurrences(of: quoted, with: mark).replacingOccurrences(of: "这部手机", with: "这台手机"))
    func isHan(_ c: Character?) -> Bool {
        guard let u = c?.unicodeScalars.first?.value else { return false }
        return (0x4E00...0x9FFF).contains(u)
    }
    while let r = rest.range(of: "手机") {
        out += rest[..<r.lowerBound]
        if isHan(out.last) { out += " " }
        out += "iPad"
        rest = rest[r.upperBound...]
        if isHan(rest.first) { out += " " }
    }
    return (out + rest).replacingOccurrences(of: mark, with: quoted)
}
