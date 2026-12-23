import Foundation

/// 手动输入的电视地址，规则照安卓端 AddressParser：全角转半角，纯数字必须是合法的四段地址。
enum AddressParser {
    static let defaultPort = 27183

    enum Outcome: Equatable {
        case ok(host: String, port: Int)
        case bad(String)
    }

    static func parse(_ input: String) -> Outcome {
        let text = halfWidth(input).trimmingCharacters(in: .whitespacesAndNewlines)
        if text.isEmpty { return .bad("请输入电视的地址") }
        if text.contains(where: { $0.isWhitespace }) { return .bad("地址中间不能有空格") }

        let pieces = text.split(separator: ":", omittingEmptySubsequences: false).map(String.init)
        if pieces.count > 2 { return .bad("这种地址暂时用不了，照着电视上写的那串数字填") }
        var host = pieces[0]
        var port = defaultPort
        if pieces.count == 2 {
            guard pieces[1].count <= 5, pieces[1].allSatisfy(isDigit), let p = Int(pieces[1]), (1...65535).contains(p)
            else { return .bad("冒号后面的数字不对，照着电视上写的填") }
            port = p
        }
        if host.isEmpty { return .bad("冒号前面要填电视的地址") }
        guard host.allSatisfy({ isDigit($0) || ("a"..."z").contains($0) || ("A"..."Z").contains($0) || ".-_".contains($0) })
        else { return .bad("地址里有不认识的字符，照着电视上写的那串数字填") }

        if host.allSatisfy({ isDigit($0) || $0 == "." }) {
            let parts = host.split(separator: ".", omittingEmptySubsequences: false).map(String.init)
            if parts.count != 4 { return .bad("地址要有 4 段数字，现在是 \(parts.count) 段") }
            var numbers: [String] = []
            for (i, part) in parts.enumerated() {
                if part.isEmpty { return .bad("第 \(i + 1) 段是空的") }
                guard part.count <= 3, let n = Int(part), n <= 255 else { return .bad("第 \(i + 1) 段超过 255") }
                numbers.append(String(n))
            }
            host = numbers.joined(separator: ".")
        }
        return .ok(host: host, port: port)
    }

    private static func isDigit(_ c: Character) -> Bool { ("0"..."9").contains(c) }

    private static func halfWidth(_ s: String) -> String {
        var out = String.UnicodeScalarView()
        for u in s.unicodeScalars {
            switch u.value {
            case 0xFF01...0xFF5E: out.append(Unicode.Scalar(u.value - 0xFEE0)!)
            case 0x3000: out.append(" ")
            case 0x3002, 0xFF61: out.append(".")
            default: out.append(u)
            }
        }
        return String(out)
    }
}
