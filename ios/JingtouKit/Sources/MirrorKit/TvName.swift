import Foundation

/// 给人看的电视名，拆成名字和短号两截：放不下时只截名字，短号留着才分得清同名的电视。
/// 卡片、控制中心按钮、通知、镜投里都从这里取，写法一样。
public struct TvName: Hashable, Sendable {
    public let name: String
    /// 「-7F3A」；用户自己起过名的、只有地址的、没有编号的为空。
    public let code: String

    public init(name: String, code: String = "") {
        self.name = name
        self.code = code
    }

    public var full: String { name + code }

    /// 系统自己画字的地方（按钮、菜单）只会从末尾截，要先截好再给它。
    /// - Parameter width: 最多占几个汉字宽
    public func fitted(_ width: Int) -> String {
        if Self.width(full) <= width * 100 { return full }
        var left = width * 100 - Self.width(code) - Self.width("…")
        var kept = ""
        for c in name {
            left -= Self.width(String(c))
            if left < 0 { break }
            kept.append(c)
        }
        while kept.last?.isWhitespace == true { kept.removeLast() }
        return kept + "…" + code
    }

    /// 多宽，一个汉字是 100。只往大里取：宁可多截一个字，不能让系统把短号截掉。
    static func width(_ s: String) -> Int { s.reduce(0) { $0 + width($1) } }

    private static func width(_ c: Character) -> Int {
        if let a = c.asciiValue { return (0x20...0x7E).contains(a) ? ascii[Int(a) - 0x20] : 0 }
        if c == "…" { return 81 }
        if c.unicodeScalars.contains(where: { $0.properties.isEmojiPresentation || $0.value == 0xFE0F }) { return 150 }
        return c.unicodeScalars.allSatisfy(\.properties.isIdeographic) ? 100 : 105
    }

    /// 从空格到「~」，照系统字体 12～17 点里最宽的量（大写和数字比半个字宽不少）。直播扩展内存紧，不在那边现量；测试里和真字体对。
    private static let ascii = [
        29, 32, 49, 64, 64, 94, 72, 30, 39, 39, 48, 64, 30, 48, 30, 31, 64, 47, 61, 64, 65, 63, 65, 60, 65, 65, 30, 30, 64, 64, 64, 52,
        93, 68, 67, 73, 74, 60, 58, 76, 75, 27, 55, 67, 58, 89, 75, 78, 64, 78, 66, 65, 64, 75, 68, 98, 69, 66, 67, 34, 31, 34, 64, 56,
        51, 56, 62, 57, 62, 58, 37, 62, 60, 25, 25, 55, 26, 88, 59, 60, 62, 62, 40, 52, 37, 59, 55, 78, 53, 55, 55, 39, 27, 39, 64,
    ]
}

extension TvRecord {
    /// 电视自己的名字带短号；只有地址时就是地址，不拼短号。
    public var original: TvName {
        let n = name.trimmingCharacters(in: .whitespaces)
        if n.isEmpty || n == host || n == TvBook.addressText(host, port) { return TvName(name: n.isEmpty ? host : n) }
        let code = TvLabel.code(tvId)
        if code.isEmpty { return TvName(name: n) }
        let tail = "-" + code
        return TvName(name: n.hasSuffix(tail) ? String(n.dropLast(tail.count)) : n, code: tail)
    }

    /// 用户起过名的写起的名字，不加短号；没起过的写 `original`。
    public var shown: TvName { renamed ? TvName(name: customName ?? "") : original }

    public var renamed: Bool { !(customName ?? "").isEmpty }
    public var showName: String { shown.full }
    public var originalName: String { original.full }
}
