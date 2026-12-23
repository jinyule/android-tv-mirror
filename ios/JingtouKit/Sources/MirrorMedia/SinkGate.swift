import Foundation

/// 编码输出到会话的闸门（安卓 SinkGate）：记着最近的格式和参数集，接上新去向时补发；
/// 补发以后从下一个关键帧开始给，前面的帧对方解不了。
final class SinkGate: @unchecked Sendable {
    struct Format: Equatable { var width: Int, height: Int, fps: Int, bitrate: Int }
    private let lock = NSLock()
    private weak var sink: MediaSink?
    private var format: Format?
    private var config: Data?
    private var waitKey = true

    func attach(_ s: MediaSink) { lock.withLock { sink = s; waitKey = true } }

    /// 重新从格式讲起；还没有格式时什么也不发，等编码器建好。
    func replay(bitrate: Int) {
        lock.withLock {
            waitKey = true
            guard var f = format else { return }
            f.bitrate = bitrate
            format = f
            send(f)
            if let config { sink?.videoConfig(config) }
        }
    }

    /// 编码器要按新参数重建：旧格式作废，旧编码器剩下的帧不再给。
    func invalidate() { lock.withLock { format = nil; config = nil; waitKey = true } }

    func begin(_ f: Format) { lock.withLock { format = f; config = nil; waitKey = true; send(f) } }

    private func send(_ f: Format) {
        sink?.videoFormat(codec: "avc", width: f.width, height: f.height, fps: f.fps, bitrate: f.bitrate, rotation: 0)
    }

    func frame(_ data: Data, parameterSets: Data?, key: Bool, ptsUs: Int64) {
        lock.withLock {
            guard format != nil else { return }
            if let p = parameterSets, p != config {
                config = p
                sink?.videoConfig(p)
            }
            if waitKey, !key { return }
            waitKey = false
            sink?.videoFrame(data, key: key, ptsUs: ptsUs)
        }
    }

    /// 声音、黑屏这些不受上面的约束，原样转过去。
    func forward(_ body: (MediaSink) -> Void) { if let s = lock.withLock({ sink }) { body(s) } }
}
