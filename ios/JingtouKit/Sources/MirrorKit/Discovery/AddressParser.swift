import Foundation

/// 手填电视地址的解析与校验：全角转半角、去首尾空白、`host:port`、IPv4 段数和范围、去前导零。
public enum AddressParser {
    public enum Failure: Error, Equatable, Sendable {
        case empty, space, ipv6, port, hostEmpty, chars
        /// 只有数字和点时必须正好 4 段；带实际段数。
        case parts(Int)
        /// 第几段是空的 / 超出 0–255（从 1 数）。
        case partEmpty(Int), partRange(Int)
    }

    public struct Address: Equatable, Sendable {
        public let host: String
        public let port: Int
        /// 规范化后的文本。
        public let normalized: String
    }

    static func toHalfWidth(_ s: String) -> String {
        var out = String.UnicodeScalarView()
        for u in s.unicodeScalars {
            switch u.value {
            case 0xFF01...0xFF5E: out.append(UnicodeScalar(u.value - 0xFEE0)!)
            case 0x3000: out.append(" ")
            case 0x3002, 0xFF61: out.append(".")
            default: out.append(u)
            }
        }
        return String(out)
    }

    public static func parse(_ input: String) -> Result<Address, Failure> {
        var text = toHalfWidth(input).javaTrimmed
        if text.isEmpty { return .failure(.empty) }
        if text.unicodeScalars.contains(where: { $0.properties.isWhitespace }) { return .failure(.space) }
        var host = text
        var port = Proto.defaultPort
        let parts = text.split(separator: ":", omittingEmptySubsequences: false).map(String.init)
        if parts.count > 2 { return .failure(.ipv6) }
        if parts.count == 2 {
            host = parts[0]
            let p = parts[1]
            guard (1...5).contains(p.utf8.count), p.utf8.allSatisfy(isDigit), let n = Int(p), DiscoveryQr.isValidPort(n) else {
                return .failure(.port)
            }
            port = n
        }
        if host.isEmpty { return .failure(.hostEmpty) }
        guard host.utf8.allSatisfy({ ProtocolFields.isAsciiAlnum($0) || $0 == 0x2E || $0 == 0x2D || $0 == 0x5F }) else {
            return .failure(.chars)
        }
        if isNumericHost(host) {
            if let e = checkIpv4(host) { return .failure(e) }
            // 带前导零的写法系统不认为是数字地址，会拿去查域名
            let canon = canonicalIpv4(host)
            if canon != host {
                host = canon
                text = parts.count == 2 ? "\(host):\(port)" : host
            }
        }
        return .success(Address(host: host, port: port, normalized: text))
    }

    static func isIpv4Literal(_ h: String) -> Bool {
        !h.isEmpty && isNumericHost(h) && checkIpv4(h) == nil && canonicalIpv4(h) == h
    }

    private static func isDigit(_ c: UInt8) -> Bool { (0x30...0x39).contains(c) }
    private static func isNumericHost(_ h: String) -> Bool { h.utf8.allSatisfy { isDigit($0) || $0 == 0x2E } }
    private static func octets(_ h: String) -> [String] { h.split(separator: ".", omittingEmptySubsequences: false).map(String.init) }
    private static func canonicalIpv4(_ h: String) -> String { octets(h).map { String(Int($0) ?? 0) }.joined(separator: ".") }

    private static func checkIpv4(_ h: String) -> Failure? {
        let p = octets(h)
        if p.count != 4 { return .parts(p.count) }
        for (i, s) in p.enumerated() {
            if s.isEmpty { return .partEmpty(i + 1) }
            if s.utf8.count > 3 || Int(s)! > 255 { return .partRange(i + 1) }
        }
        return nil
    }
}

/// IPv4 地址的小工具，数值都是主机字节序。
enum IPv4 {
    static func text(_ ip: UInt32) -> String { "\(ip >> 24).\(ip >> 16 & 255).\(ip >> 8 & 255).\(ip & 255)" }

    static func value(_ s: String) -> UInt32? {
        guard AddressParser.isIpv4Literal(s) else { return nil }
        return s.split(separator: ".").reduce(0) { $0 << 8 | UInt32($1)! }
    }
}
