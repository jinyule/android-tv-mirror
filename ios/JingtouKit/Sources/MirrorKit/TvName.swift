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

    /// 系统自己画字的地方（按钮、通知、菜单）只会从末尾截，要先截好再给它。
    /// - Parameter width: 最多占几个汉字宽，英文和数字算半个
    public func fitted(_ width: Int) -> String {
        if Self.halves(full) <= width * 2 { return full }
        var left = width * 2 - Self.halves(code) - 2 // 省略号按一个字算
        var kept = ""
        for c in name {
            left -= Self.halves(String(c))
            if left < 0 { break }
            kept.append(c)
        }
        while kept.last?.isWhitespace == true { kept.removeLast() }
        return kept + "…" + code
    }

    /// 占几个半宽；一个表情不管由几个码拼成都算一个字。
    private static func halves(_ s: String) -> Int {
        s.reduce(0) { $0 + ($1.unicodeScalars.allSatisfy { $0.value < 0x1100 } ? 1 : 2) }
    }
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
