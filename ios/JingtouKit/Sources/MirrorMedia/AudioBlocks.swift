import Foundation

/// 把长短不一的 48k 立体声 s16le 切成 10 ms 一块，时间戳连续；中间断了用静音补，电视那边不会断粮。
struct AudioBlocker {
    static let rate = 48_000
    static let blockFrames = 480
    static let bytesPerFrame = 4
    static let blockBytes = blockFrames * bytesPerFrame
    /// 来的声音和预计位置差这么多以内当作抖动，慢慢跟过去。
    static let jitterUs: Int64 = 30_000
    /// 缺口超过这么长就不补了，直接从新位置接着来。
    static let maxFillUs: Int64 = 500_000
    /// 这么久没有声音送来，就开始补静音；补到「现在」往前这么多为止，给晚到的声音留地方。
    static let stallUs: Int64 = 300_000
    static let fillLagUs: Int64 = 150_000

    typealias Block = (pcm: Data, ptsUs: Int64)
    private var rest = Data()
    /// rest 末尾对应的时刻。
    private var endUs: Double?
    /// 正在补静音：每次叫都补，直到真的声音回来。
    private var filling = false

    private static func us(_ frames: Int) -> Double { Double(frames) * 1_000_000 / Double(rate) }

    mutating func reset() { rest = Data(); endUs = nil; filling = false }

    mutating func feed(_ pcm: Data, ptsUs: Int64) -> [Block] {
        var pcm = pcm
        filling = false
        if let end = endUs {
            let diff = Double(ptsUs) - end
            if diff > Double(Self.maxFillUs) || diff < -Double(Self.maxFillUs) {
                rest = Data()
                endUs = Double(ptsUs)
            } else if diff > Double(Self.jitterUs) {
                append(silence: Int(diff * Double(Self.rate) / 1_000_000))
            } else if diff < -Double(Self.jitterUs) {
                let drop = min(pcm.count, Int(-diff * Double(Self.rate) / 1_000_000) * Self.bytesPerFrame)
                pcm = Data(pcm.dropFirst(drop))
            } else {
                endUs = end + diff / 16
            }
        } else {
            endUs = Double(ptsUs)
        }
        rest.append(pcm)
        endUs! += Self.us(pcm.count / Self.bytesPerFrame)
        return cut()
    }

    /// 定时叫一次：声音停送太久就补静音。
    mutating func fill(nowUs: Int64) -> [Block] {
        guard let end = endUs, filling || Double(nowUs) - end > Double(Self.stallUs) else { return [] }
        filling = true
        let gap = Double(nowUs - Self.fillLagUs) - end
        if gap > Double(Self.maxFillUs) {
            rest = Data()
            endUs = Double(nowUs - Self.fillLagUs) - 20_000
        }
        append(silence: Int((Double(nowUs - Self.fillLagUs) - endUs!) * Double(Self.rate) / 1_000_000))
        return cut()
    }

    private mutating func append(silence frames: Int) {
        guard frames > 0 else { return }
        rest.append(Data(count: frames * Self.bytesPerFrame))
        endUs! += Self.us(frames)
    }

    private mutating func cut() -> [Block] {
        var out: [Block] = []
        let total = rest.count / Self.bytesPerFrame
        let start = endUs! - Self.us(total)
        var off = 0
        while rest.count - off >= Self.blockBytes {
            let i = rest.startIndex + off
            out.append((Data(rest[i..<(i + Self.blockBytes)]), Int64(start + Self.us(off / Self.bytesPerFrame))))
            off += Self.blockBytes
        }
        if off > 0 { rest = Data(rest.dropFirst(off)) }
        return out
    }

    /// 听得到（约 −54 dBFS 以上）。
    static func audible(_ pcm: Data) -> Bool {
        pcm.withUnsafeBytes { $0.bindMemory(to: Int16.self).contains { $0 > 64 || $0 < -64 } }
    }
}
