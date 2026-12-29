import CryptoKit
import Foundation

/// 「电视记住的手机」用的信任字段（BEHAVIOR-SPEC 第 51 节）。密钥只在第一次信任时由电视传一次，之后每次只带
/// 递增计数和 HMAC-SHA256(密钥, 前缀 | tvId | 手机 id | 计数)；电视只认比上次大的计数。
///
/// 密钥、证明、扫码令牌、手机 id 和等待编号 都不能进日志，打 HELLO / HELLO_ACK 一律用 `redact`。
enum TrustProof {
    static let keyV = "trustV"
    static let keyCtr = "trustCtr"
    static let keyMac = "trustMac"
    static let keyKey = "trustKey"
    static let keyConfirmFor = "confirmFor"
    static let confirmFirst = "first"
    static let keyFirstWait = "firstWait"
    static let waitQueue = "queue"
    static let waitScan = "scan"
    private static let keyId = "id"
    static let version = 1
    private static let keyBytes = 16
    private static let macBytes = 32
    private static let context = "jingtou-trust-1"

    /// HELLO 里的证明（没校验）。version 0 = 老手机。
    struct Proof {
        let version: Int
        let ctr: Int64
        fileprivate let mac: [UInt8]?
    }

    static func isValidKey(_ key: String?) -> Bool { unhex(key, keyBytes) != nil }

    /// 总是写 trustV；有这台电视的密钥时再写计数和证明。
    static func putProof(_ hello: inout KeyValues, key: String?, tvId: String?, phoneId: String?, ctr: Int64) {
        hello.put(keyV, version)
        if let tvId = tvId, let phoneId = phoneId, let m = mac(key: key, tvId: tvId, phoneId: phoneId, ctr: ctr) {
            hello.put(keyCtr, ctr)
            hello.put(keyMac, m)
        }
    }

    /// 电视读 HELLO（单测用）。不合法的一律当作没带。
    static func read(_ hello: KeyValues?) -> Proof {
        guard let h = hello, case let v = h.getInt(keyV, 0), v > 0 else { return Proof(version: 0, ctr: 0, mac: nil) }
        return Proof(version: v, ctr: h.getLong(keyCtr, 0), mac: unhex(h.get(keyMac, ""), macBytes))
    }

    static func verify(_ p: Proof, key: String?, tvId: String, phoneId: String) -> Bool {
        guard let m = p.mac, p.ctr > 0, let k = unhex(key, keyBytes) else { return false }
        return HMAC<SHA256>.isValidAuthenticationCode(m, authenticating: text(tvId, phoneId, p.ctr), using: SymmetricKey(data: k))
    }

    static func mac(key: String?, tvId: String, phoneId: String, ctr: Int64) -> String? {
        guard let k = unhex(key, keyBytes) else { return nil }
        return hex(Array(HMAC<SHA256>.authenticationCode(for: text(tvId, phoneId, ctr), using: SymmetricKey(data: k))))
    }

    private static func text(_ tvId: String, _ phoneId: String, _ ctr: Int64) -> Data {
        // KV 的值里不会有换行，拼起来没有歧义
        Data("\(context)\n\(tvId)\n\(phoneId)\n\(ctr)".utf8)
    }

    /// 电视新发的密钥；没发或不合法返回 nil。
    static func key(_ ack: KeyValues?) -> String? {
        guard let k = ack?.get(keyKey), isValidKey(k) else { return nil }
        return k
    }

    static func supported(_ kv: KeyValues?) -> Bool { (kv?.getInt(keyV, 0) ?? 0) >= 1 }

    static func isFirstVisit(_ ack: KeyValues?) -> Bool { ack?.get(keyConfirmFor)?.javaTrimmed == confirmFirst }

    /// 电视说现在只能扫码。
    static func isScanOnly(_ ack: KeyValues?) -> Bool {
        isFirstVisit(ack) && ack?.get(keyFirstWait)?.javaTrimmed == waitScan
    }

    /// 写日志用：密钥、证明、扫码令牌、手机 id 和等待编号 只写「带了」。
    static func redact(_ kv: KeyValues) -> String {
        var out = KeyValues()
        for (k, v) in kv.pairs { out.put(k, [keyKey, keyMac, keyId, Proto.keyWaitId, DiscoveryQr.keyQrToken].contains(k) ? "***" : v) }
        return out.description
    }

    private static func hex(_ b: [UInt8]) -> String {
        let digits = Array("0123456789abcdef".utf8)
        return String(decoding: b.flatMap { [digits[Int($0 >> 4)], digits[Int($0 & 0xF)]] }, as: UTF8.self)
    }

    /// 正好 n 字节的小写十六进制，否则 nil。
    private static func unhex(_ s: String?, _ n: Int) -> [UInt8]? {
        guard let u = s.map({ Array($0.utf8) }), u.count == 2 * n else { return nil }
        func digit(_ c: UInt8) -> UInt8? {
            switch c {
            case 0x30...0x39: return c - 0x30
            case 0x61...0x66: return c - 0x61 + 10
            default: return nil
            }
        }
        var out = [UInt8]()
        for i in 0..<n {
            guard let hi = digit(u[2 * i]), let lo = digit(u[2 * i + 1]) else { return nil }
            out.append(hi << 4 | lo)
        }
        return out
    }
}
