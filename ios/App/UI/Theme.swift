import SwiftUI
import UIKit

/// 颜色全用系统语义色，只有这一个琥珀色是镜投自己的。
enum Brand {
    /// 大面积的底：主按钮、开关、进度。上面的字用 `ink`，不用白字，白字看不清。
    static let amber = dynamic(day: 0xFFE9A93A, night: 0xFFF3B54A)
    /// 文字、图标用的深一档，日间在白底和灰底上对比度都够。和资源里的 AccentColor 是同一个色。
    static let accent = dynamic(day: 0xFF8A5A00, night: 0xFFF3B54A)
    static let ink = Color(argb: 0xFF1A1408)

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

enum Device {
    static var isPad: Bool { UIDevice.current.userInterfaceIdiom == .pad }
    static var systemName: String { isPad ? "iPadOS" : "iOS" }
    /// 系统直播那个框的标题和按钮，iOS 27 起改了叫法（iPadOS 27 真机上看到的）。
    static var broadcastBox: (title: String, go: String) {
        if #available(iOS 27, *) { return ("屏幕共享", "开始共享") }
        return ("屏幕直播", "开始直播")
    }
    static var icon: String { isPad ? "ipad" : "iphone" }
}

/// 给自动点按用的固定标识，界面改字、改样子都不变。
enum ID {
    static let start = "cast.start", stop = "cast.stop", cancel = "cast.cancel", guideStart = "guide.start"
    static let settings = "nav.settings", help = "nav.help"
    static let search = "tv.search", edit = "tv.edit", scan = "tv.scan", manual = "tv.manual", find = "tv.find", delete = "tv.delete"
    static let mode = "cast.mode", picture = "cast.picture", switchTv = "cast.switch", details = "cast.details"
    static let address = "manual.address", add = "manual.add", notices = "settings.notices", undo = "snack.undo", next = "welcome.next"
    /// 列表里第几台，从 0 数起。
    static func tv(_ i: Int) -> String { "tv.row.\(i)" }
    static func info(_ i: Int) -> String { "tv.info.\(i)" }
}

/// 文案里都写「手机」，按设备换成「iPhone」或「iPad」，和汉字挨着时补上空格。
func t(_ text: String) -> String { deviceWording(text, Device.isPad ? "iPad" : "iPhone") }

func deviceWording(_ text: String, _ device: String) -> String {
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
        out += device
        rest = rest[r.upperBound...]
        if isHan(rest.first) { out += " " }
    }
    return (out + rest).replacingOccurrences(of: mark, with: quoted)
}
