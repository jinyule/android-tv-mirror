import Foundation

/// 发现二维码（扫码添加电视），规则同 common/ 的 DiscoveryQr.java。
///
/// 紧凑格式（版本 2）：`https://jinyule.github.io/android-tv-mirror/tv/#2:H<IPv4>[+<IPv4>]:T<令牌>[:P<端口>]`；
/// 旧格式（版本 1）：`…/tv/#v=1&h=…&p=…&id=…&n=…&t=…`，以及同样参数的 `jingtou://tv?…`。
public enum DiscoveryQr {
    static let scheme = "jingtou"
    static let host = "tv"
    static let appPrefix = "jingtou://tv?"
    static let webHost = "jinyule.github.io"
    /// 区分大小写。
    static let webPath = "/android-tv-mirror/tv"
    static let prefix = "https://" + webHost + webPath + "/#"
    static let version = 2
    static let versionLegacy = 1
    static let buildMaxHosts = 2
    static let maxNameChars = 24
    static let maxParamBytes = 200 - appPrefix.utf8.count
    static let maxBytes = prefix.utf8.count + maxParamBytes
    static let maxHosts = 4
    static let minTokenLength = 4
    static let maxTokenLength = 32
    static let tokenLength = 8
    /// HELLO 可选字段：手机是扫这个令牌的码找到电视的。
    static let keyQrToken = "qrToken"
    /// 去掉易混的 0/O/1/I/L。
    private static let tokenAlphabet = Array("23456789ABCDEFGHJKMNPQRSTUVWXYZ")

    /// 扫到的内容是哪一类。
    public enum Kind: Sendable {
        /// 合法的发现码。
        case discovery
        /// 是镜投的码，但版本不认识或内容不合法（多半是镜投太旧）。
        case discoveryUnsupported
        /// 安卓系统「无线调试」的配对码。
        case adbPairing
        case other
    }

    /// 解析结果，字段都已校验过。
    public struct Info: Equatable, Sendable, CustomStringConvertible {
        /// 至少一个，已去重，按码里的顺序。
        public let hosts: [String]
        public let port: Int
        public let tvId: String?
        public let name: String?
        public let token: String?

        /// 不含令牌内容。
        public var description: String {
            "DiscoveryQr.Info{\(hosts):\(port), id=\(tvId ?? "无"), name=\(name ?? "无"), t=\(token == nil ? "无" : "***")}"
        }
    }

    // MARK: 生成（单测和假电视用；没有合法地址或端口不对时返回 nil）

    static func build(hosts: [String], port: Int, token: String?) -> String? {
        guard isValidPort(port), let hs = cleanHosts(hosts, max: buildMaxHosts) else { return nil }
        var s = prefix + "\(version):H" + hs.joined(separator: "+")
        if let t = token, isValidToken(t) { s += ":T" + t }
        if port != Proto.defaultPort { s += ":P\(port)" }
        return s
    }

    private static func cleanHosts(_ hosts: [String], max: Int) -> [String]? {
        var hs: [String] = []
        for h in hosts.map(\.javaTrimmed) where isValidIpv4(h) && !hs.contains(h) && hs.count < max { hs.append(h) }
        return hs.isEmpty ? nil : hs
    }

    static func buildLegacy(hosts: [String], port: Int, tvId: String?, name: String?, token: String?) -> String? {
        guard isValidPort(port), var hs = cleanHosts(hosts, max: maxHosts) else { return nil }
        let id = ProtocolFields.isValidTvId(tvId) ? tvId : nil
        let tk = isValidToken(token) ? token : nil
        var nm = name.map { truncate(cleanName($0), maxNameChars) } ?? ""
        func assemble() -> String {
            var s = prefix + "v=\(versionLegacy)&h=" + hs.joined(separator: ",") + "&p=\(port)"
            if let id = id { s += "&id=" + id }
            if !nm.isEmpty { s += "&n=" + percentEncode(nm) }
            if let tk = tk { s += "&t=" + tk }
            return s
        }
        while assemble().utf8.count > maxBytes, !nm.isEmpty { nm = truncate(nm, nm.unicodeScalars.count - 1) }
        while assemble().utf8.count > maxBytes, hs.count > 1 { hs.removeLast() }
        return assemble()
    }

    /// 换成 `jingtou://tv?…` 形式，参数原样；不是合法发现码返回 nil。
    static func toAppLink(_ text: String?) -> String? {
        guard let q = params(of: text), parse(text) != nil else { return nil }
        return appPrefix + q
    }

    static func newToken() -> String {
        String((0..<tokenLength).map { _ in tokenAlphabet.randomElement()! })
    }

    // MARK: 解析

    /// 不是发现码、版本不认识、地址或端口不合法时返回 nil。
    public static func parse(_ text: String?) -> Info? {
        guard let q = params(of: text) else { return nil }
        // 旧格式是 key=value；紧凑格式里没有 '='
        return q.utf8.contains(0x3D) ? parseLegacy(q) : parseCompact(q)
    }

    /// 按单个 ASCII 字节切，保留空段（和 Java 的 split(x, -1) 一样）。
    private static func split(_ s: String, _ sep: UInt8) -> [String] {
        s.utf8.split(separator: sep, omittingEmptySubsequences: false).map { String(decoding: $0, as: UTF8.self) }
    }

    private static func parseCompact(_ q: String) -> Info? {
        let fields = split(q, 0x3A)
        guard fields[0] == String(version) else { return nil }
        var h: String?, p: String?, t: String?
        for f in fields.dropFirst() {
            guard let k = f.utf8.first else { continue }
            let val = { String(decoding: f.utf8.dropFirst(), as: UTF8.self) }
            switch k {
            case 0x48, 0x68: h = h ?? val()
            case 0x50, 0x70: p = p ?? val()
            case 0x54, 0x74: t = t ?? val()
            default: break
            }
        }
        guard let hosts = parseHosts(h, 0x2B) else { return nil }
        var port = Proto.defaultPort
        if let p = p {
            guard let n = parsePort(p) else { return nil }
            port = n
        }
        return Info(hosts: hosts, port: port, tvId: nil, name: nil, token: isValidToken(t) ? t : nil)
    }

    /// 非空、全部合法、去重后不超过 maxHosts 个；否则 nil。
    private static func parseHosts(_ h: String?, _ sep: UInt8) -> [String]? {
        guard let h = h, !h.isEmpty else { return nil }
        var hosts: [String] = []
        for one in split(h, sep) {
            guard isValidIpv4(one) else { return nil }
            if !hosts.contains(one) { hosts.append(one) }
        }
        return hosts.count > maxHosts ? nil : hosts
    }

    private static func parseLegacy(_ q: String) -> Info? {
        var kv: [String: String] = [:]
        for part in split(q, 0x26) where !part.isEmpty {
            let u = part.utf8
            let eq = u.firstIndex(of: 0x3D)
            let k = String(decoding: u[..<(eq ?? u.endIndex)], as: UTF8.self)
            let v = eq.map { String(decoding: u[u.index(after: $0)...], as: UTF8.self) } ?? ""
            // 同一个 key 出现多次时取第一个
            if kv[k] == nil { kv[k] = v }
        }
        guard kv["v"] == String(versionLegacy), let hosts = parseHosts(kv["h"], 0x2C),
              let p = kv["p"], let port = parsePort(p) else { return nil }
        let id = kv["id"]
        let name = kv["n"].flatMap(percentDecode).map { truncate(cleanName($0), maxNameChars) }
        let token = kv["t"]
        return Info(hosts: hosts, port: port, tvId: ProtocolFields.isValidTvId(id) ? id : nil,
                    name: name?.isEmpty == false ? name : nil, token: isValidToken(token) ? token : nil)
    }

    public static func kind(of text: String?) -> Kind {
        guard let text = text else { return .other }
        if parse(text) != nil { return .discovery }
        if params(of: text) != nil || hasDiscoveryPrefix(text) { return .discoveryUnsupported }
        return isAdbPairing(text) ? .adbPairing : .other
    }

    static func isAdbPairing(_ text: String) -> Bool {
        let s = text.javaTrimmed.uppercased()
        return s.hasPrefix("WIFI:T:ADB;") || (s.hasPrefix("WIFI:") && s.contains(";T:ADB;"))
    }

    /// 取参数串：`jingtou://tv?` 后面（到 # 为止），或网址的 # 后面。都按字节处理。
    private static func params(of text: String?) -> String? {
        guard let text = text else { return nil }
        let s = Array(text.javaTrimmed.utf8)
        if s.count > 4 * maxBytes { return nil } // 不是我们生成的
        func untilHash(_ r: ArraySlice<UInt8>) -> String { String(decoding: r.prefix { $0 != 0x23 }, as: UTF8.self) }
        let head = Array("\(scheme)://\(host)".utf8)
        if lower(s).starts(with: head) {
            var rest = s[head.count...]
            if rest.first == 0x2F { rest = rest.dropFirst() }
            guard rest.first == 0x3F else { return nil }
            return untilHash(rest.dropFirst())
        }
        guard let at = webPathEnd(s) else { return nil }
        var rest = s[at...]
        let index = Array("/index.html".utf8)
        if rest.starts(with: index) { rest = rest.dropFirst(index.count) } else if rest.first == 0x2F { rest = rest.dropFirst() }
        if rest.first == 0x3F { rest = rest.drop { $0 != 0x23 } }
        guard rest.first == 0x23 else { return nil }
        return untilHash(rest.dropFirst())
    }

    private static func lower(_ s: [UInt8]) -> [UInt8] { s.map { $0 >= 0x41 && $0 <= 0x5A ? $0 + 0x20 : $0 } }

    /// 网址形式：返回路径 "/android-tv-mirror/tv" 后面的下标。主机不区分大小写，路径区分。
    private static func webPathEnd(_ s: [UInt8]) -> Int? {
        let l = lower(s)
        guard let sch = ["https://", "http://"].first(where: { l.starts(with: Array($0.utf8)) }) else { return nil }
        let at = sch.utf8.count
        guard l[at...].starts(with: Array(webHost.utf8)) else { return nil }
        let pathAt = at + webHost.utf8.count
        guard s[pathAt...].starts(with: Array(webPath.utf8)) else { return nil }
        return pathAt + webPath.utf8.count
    }

    private static func hasDiscoveryPrefix(_ text: String) -> Bool {
        let s = Array(text.javaTrimmed.utf8)
        if lower(s).starts(with: Array("\(scheme)://\(host)".utf8)) { return true }
        guard let at = webPathEnd(s) else { return false }
        // 说明页本身算发现码；"/tvx" 之类不算
        return at == s.count || [0x2F, 0x3F, 0x23].contains(s[at])
    }

    // MARK: HELLO 里的 qrToken

    static func putQrToken(_ hello: inout KeyValues, _ token: String?) {
        if let t = token, isValidToken(t) { hello.put(keyQrToken, t) }
    }

    static func qrToken(_ hello: KeyValues?) -> String? {
        guard let v = hello?.get(keyQrToken)?.javaTrimmed, isValidToken(v) else { return nil }
        return v
    }

    // MARK: 校验

    static func isValidToken(_ t: String?) -> Bool {
        guard let u = t?.utf8, (minTokenLength...maxTokenLength).contains(u.count) else { return false }
        return u.allSatisfy(ProtocolFields.isAsciiAlnum)
    }

    /// 可以用来连的单播 IPv4：排除 0.x、127.x、224 及以上，不带多余的前导 0。
    public static func isValidIpv4(_ s: String?) -> Bool {
        guard let s = s, s.utf8.count <= 15 else { return false }
        let parts = split(s, 0x2E)
        guard parts.count == 4 else { return false }
        var b: [Int] = []
        for p in parts {
            guard (1...3).contains(p.utf8.count), p.utf8.allSatisfy({ (0x30...0x39).contains($0) }),
                  p.utf8.count == 1 || p.utf8.first != 0x30, let n = Int(p), n <= 255 else { return false }
            b.append(n)
        }
        return b[0] != 0 && b[0] != 127 && b[0] < 224
    }

    public static func isValidPort(_ port: Int) -> Bool { (1...65535).contains(port) }

    private static func parsePort(_ p: String) -> Int? {
        guard (1...5).contains(p.utf8.count), p.utf8.allSatisfy({ (0x30...0x39).contains($0) }),
              let n = Int(p), isValidPort(n) else { return nil }
        return n
    }

    // MARK: 名字

    /// 去掉控制字符和首尾空白（U+200D 留着，表情靠它拼）。
    static func cleanName(_ name: String) -> String {
        var out = String.UnicodeScalarView()
        for u in name.unicodeScalars {
            switch u.properties.generalCategory {
            case .control, .surrogate, .lineSeparator, .paragraphSeparator: continue
            case .format where u.value != 0x200D: continue
            default: out.append(u)
            }
        }
        return String(out).javaTrimmed
    }

    /// 按码点截到 max 个。
    static func truncate(_ s: String, _ max: Int) -> String {
        if max <= 0 { return "" }
        if s.unicodeScalars.count <= max { return s }
        return String(s.unicodeScalars.prefix(max)).javaTrimmed
    }

    static func percentEncode(_ s: String) -> String {
        s.utf8.map { c in
            ProtocolFields.isAsciiAlnum(c) || [0x2D, 0x2E, 0x5F, 0x7E].contains(c)
                ? String(UnicodeScalar(c)) : String(format: "%%%02X", c)
        }.joined()
    }

    /// '+' 当空格；%XX 不合法或不是合法 UTF-8 时返回 nil。
    static func percentDecode(_ s: String) -> String? {
        let u = Array(s.utf8)
        var out: [UInt8] = []
        var i = 0
        while i < u.count {
            if u[i] == 0x25 {
                guard i + 2 < u.count, let hi = hexDigit(u[i + 1]), let lo = hexDigit(u[i + 2]) else { return nil }
                out.append(hi << 4 | lo)
                i += 3
            } else {
                out.append(u[i] == 0x2B ? 0x20 : u[i])
                i += 1
            }
        }
        return String(bytes: out, encoding: .utf8)
    }

    private static func hexDigit(_ c: UInt8) -> UInt8? {
        switch c {
        case 0x30...0x39: return c - 0x30
        case 0x41...0x46: return c - 0x41 + 10
        case 0x61...0x66: return c - 0x61 + 10
        default: return nil
        }
    }
}
