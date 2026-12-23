import Foundation

/// 可选协议字段的写入、解析和钳范围（BEHAVIOR-SPEC §5）。对端给的数不可信：超范围钳住，缺字段或解析失败当没带（nil）。
public enum ProtocolFields {
    static func clamp(_ v: Int64, _ lo: Int64, _ hi: Int64) -> Int64 { min(max(v, lo), hi) }

    static func readMs(_ kv: KeyValues?, _ key: String, max: Int64) -> Int64? {
        guard let v = kv?.get(key), let n = Int64(v.javaTrimmed) else { return nil }
        return clamp(n, 0, max)
    }

    // P1：HELLO 的 waitMs / waitLeftMs
    static func putWait(_ hello: inout KeyValues, waitMs: Int64, waitLeftMs: Int64) {
        hello.put(Proto.keyWaitMs, clamp(waitMs, 0, Proto.maxWaitMs))
        hello.put(Proto.keyWaitLeftMs, clamp(waitLeftMs, 0, Proto.maxWaitLeftMs))
    }

    static func waitMs(_ hello: KeyValues?) -> Int64? { readMs(hello, Proto.keyWaitMs, max: Proto.maxWaitMs) }
    static func waitLeftMs(_ hello: KeyValues?) -> Int64? { readMs(hello, Proto.keyWaitLeftMs, max: Proto.maxWaitLeftMs) }

    static func isWaitAlmostOver(_ waitLeftMs: Int64?) -> Bool {
        waitLeftMs.map { $0 <= Proto.waitAlmostOverMs } ?? false
    }

    /// P3：vo / codec；没带（老电视）或未知取值返回 nil。
    static func pipeline(_ kv: KeyValues?) -> String? {
        let v = kv?.get(Proto.keyPipeline)?.javaTrimmed
        return v == Proto.pipelineVo || v == Proto.pipelineCodec ? v : nil
    }

    /// P4：电视的拒绝信息。
    struct Denial: Equatable {
        let idle: Bool
        /// 已钳到 [0, 60000]。
        let retryAfterMs: Int64
        /// 两个字段都没带（老电视）。
        let legacy: Bool

        /// 倒数秒数，向上取整；idle 不倒数。
        var retryAfterSeconds: Int { idle ? 0 : Int((retryAfterMs + 999) / 1000) }
    }

    static func denial(_ ack: KeyValues?) -> Denial {
        let hasScope = ack?.has(Proto.keyDenyScope) ?? false
        let hasRetry = ack?.has(Proto.keyRetryAfterMs) ?? false
        let idle = ack?.get(Proto.keyDenyScope)?.javaTrimmed == Proto.denyScopeIdle
        let retry = readMs(ack, Proto.keyRetryAfterMs, max: Proto.maxRetryAfterMs)
        return Denial(idle: idle, retryAfterMs: retry ?? (idle ? 0 : Proto.legacyDenyRetryAfterMs),
                      legacy: !hasScope && !hasRetry)
    }

    /// P6：1–64 个字符，只含 ASCII 字母、数字、'-'、'_'、'.'。
    public static func isValidTvId(_ id: String?) -> Bool {
        guard let u = id?.utf8, !u.isEmpty, u.count <= Proto.maxTvIdLength else { return false }
        return u.allSatisfy { isAsciiAlnum($0) || $0 == 0x2D || $0 == 0x5F || $0 == 0x2E }
    }

    static func isAsciiAlnum(_ c: UInt8) -> Bool {
        (0x30...0x39).contains(c) || (0x41...0x5A).contains(c) || (0x61...0x7A).contains(c)
    }

    /// 没带（老电视）或非法返回 nil。
    static func tvId(_ kv: KeyValues?) -> String? {
        guard let v = kv?.get(Proto.keyTvId)?.javaTrimmed, isValidTvId(v) else { return nil }
        return v
    }

    /// P10：没带、不是整数、≤ 0 → 0。
    static func pairQrVersion(_ kv: KeyValues?) -> Int {
        guard let v = kv?.get(Proto.keyPairQr), let n = Int64(v.javaTrimmed), n > 0 else { return 0 }
        return Int(min(n, Int64(Int32.max)))
    }

    /// P12：电视不接是因为它的播放功能卡住了。
    static func isMediaStuck(_ ack: KeyValues?) -> Bool {
        ack?.get(Proto.keyRejectCode)?.javaTrimmed == Proto.rejectMediaStuck
    }
}
