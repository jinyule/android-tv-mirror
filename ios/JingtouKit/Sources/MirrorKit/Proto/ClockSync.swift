import Foundation

/// NTP 式时钟同步，由发 PING 的一方使用。取最近 window 个样本中 RTT 最小的那个，过滤掉排队造成的偏差。调用方自行同步。
struct ClockSync {
    static let window = 16
    /// RTT 超过 max(3×窗口最小, 窗口最小 + 10ms) 的样本视为排队污染，丢弃。
    static let outlierMarginUs: Int64 = 10_000
    /// 连续丢弃这么多个后强制收下下一个：路径 RTT 真的变大时窗口最终会被新样本替换。
    static let maxConsecutiveRejects = 8

    private var samples: [(offset: Int64, rtt: Int64)] = []
    private var next = 0
    private var rejects = 0

    private var best: (offset: Int64, rtt: Int64)? { samples.min { $0.rtt < $1.rtt } }

    var hasEstimate: Bool { !samples.isEmpty }
    /// 对方时钟 - 本方时钟（微秒），没有样本时为 0。
    var offsetUs: Int64 { best?.offset ?? 0 }
    /// 最优样本的 RTT（微秒），没有样本时为 -1。
    var bestRttUs: Int64 { best?.rtt ?? -1 }

    /// 返回该样本的 RTT；样本无效或被判为排队污染时返回 -1。时刻来自对端，用回绕运算，不会因为乱填而崩。
    mutating func addSample(_ t1: Int64, _ t2: Int64, _ t3: Int64, _ t4: Int64) -> Int64 {
        let rtt = (t4 &- t1) &- (t3 &- t2)
        if rtt < 0 { return -1 }
        if let b = best?.rtt, rtt > max(b.multipliedReportingOverflow(by: 3).partialValue, b &+ Self.outlierMarginUs),
           rejects < Self.maxConsecutiveRejects {
            rejects += 1
            return -1
        }
        rejects = 0
        let s = (offset: ((t2 &- t1) &+ (t3 &- t4)) / 2, rtt: rtt)
        if samples.count < Self.window { samples.append(s) } else { samples[next] = s }
        next = (next + 1) % Self.window
        return rtt
    }

    func remoteToLocal(_ us: Int64) -> Int64 { us &- offsetUs }
    func localToRemote(_ us: Int64) -> Int64 { us &+ offsetUs }

    /// 构造 PONG：ptsUs 回填 t1，负载为 t2、t3（大端 i64）。
    static func makePong(t1: Int64, t2: Int64, t3: Int64) -> Message {
        var p = Data(capacity: 16)
        for v in [t2, t3] { withUnsafeBytes(of: v.bigEndian) { p.append(contentsOf: $0) } }
        return Message(type: MsgType.pong, ptsUs: t1, payload: p)
    }

    static func parsePong(_ m: Message) throws -> (t2: Int64, t3: Int64) {
        guard m.type == MsgType.pong, m.payload.count >= 16 else { throw WireError.malformed("PONG 格式错误") }
        func long(_ from: Int) -> Int64 {
            Int64(bitPattern: m.payload.dropFirst(from).prefix(8).reduce(UInt64(0)) { $0 << 8 | UInt64($1) })
        }
        return (long(0), long(8))
    }
}
