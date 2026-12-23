import Darwin
import Foundation
@testable import MirrorKit

final class FdSource: ByteSource {
    let fd: Int32
    init(_ fd: Int32) { self.fd = fd }
    func read(into b: UnsafeMutableRawBufferPointer) throws -> Int { max(0, Darwin.read(fd, b.baseAddress, b.count)) }
}

/// 进程里的假电视：每条连接先读 HELLO，交给 `answer` 决定怎么回；收到的消息都记下来。
final class FakeTv: @unchecked Sendable {
    struct Got { var at: Int64; var message: Message }

    final class Link: @unchecked Sendable {
        fileprivate let fd: Int32
        let hello: KeyValues
        private let lock = NSLock()
        private var list: [Got] = []
        private var over = false
        fileprivate init(_ fd: Int32, _ hello: KeyValues) { self.fd = fd; self.hello = hello }

        var got: [Got] { lock.withLock { list } }
        var closed: Bool { lock.withLock { over } }
        fileprivate func add(_ m: Message) { lock.withLock { list.append(Got(at: Proto.nowMs(), message: m)) } }
        fileprivate func finish() { lock.withLock { over = true } }
        func types() -> [UInt8] { got.map(\.message.type) }
        func last(_ t: UInt8) -> KeyValues? { got.last { $0.message.type == t }?.message.kv }
        func count(_ t: UInt8) -> Int { got.filter { $0.message.type == t }.count }

        func send(_ type: UInt8, _ pairs: [String: String] = [:]) {
            var kv = KeyValues()
            for (k, v) in pairs { kv.put(k, v) }
            let m = Message(type: type, kv: kv)
            let d = Data(m.header) + m.payload
            _ = d.withUnsafeBytes { Darwin.write(fd, $0.baseAddress, $0.count) }
        }
        func drop() { shutdown(fd, SHUT_RDWR) }
    }

    let port: Int
    private let fd: Int32
    private let lock = NSLock()
    private var answer: (KeyValues, Int) -> [String: String]
    private var all: [Link] = []
    private var byes: [KeyValues] = []
    private var shut = false

    /// - Parameter answer: 参数是 HELLO 和第几次来（从 0 数），返回要写进 HELLO_ACK 的字段
    init(port: Int = 0, _ answer: @escaping (KeyValues, Int) -> [String: String] = { _, _ in [:] }) {
        self.answer = answer
        fd = socket(AF_INET, SOCK_STREAM, 0)
        setOption(fd, SOL_SOCKET, SO_REUSEADDR, 1)
        var a = sockaddr_in()
        a.sin_family = sa_family_t(AF_INET)
        a.sin_port = in_port_t(port).bigEndian
        a.sin_addr.s_addr = inet_addr("127.0.0.1")
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        let f = fd
        self.port = withUnsafeMutablePointer(to: &a) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { p in
                precondition(bind(f, p, len) == 0 && listen(f, 8) == 0)
                getsockname(f, p, &len)
            }
            return Int(in_port_t(bigEndian: $0.pointee.sin_port))
        }
        Thread { [self] in while case let c = accept(fd, nil, nil), c >= 0 { Thread { [self] in serve(c) }.start() } }.start()
    }

    func close() {
        let first: Bool = lock.withLock { defer { shut = true }; return !shut }
        if first { shutdown(fd, SHUT_RDWR); Darwin.close(fd) }
        links.forEach { $0.drop() }
    }

    var links: [Link] { lock.withLock { all } }
    /// 单独连过来只为撤回确认的 BYE。
    var withdrawals: [KeyValues] { lock.withLock { byes } }
    func record(_ name: String = "电视") -> TvRecord { TvRecord(id: "addr/127.0.0.1:\(port)", name: name, host: "127.0.0.1", port: port) }

    private func serve(_ c: Int32) {
        setOption(c, SOL_SOCKET, SO_NOSIGPIPE, 1)
        defer { Darwin.close(c) }
        let r = MessageReader(FdSource(c))
        guard (try? r.readPreamble()) != nil, let h = try? r.read() else { return }
        if h.type == MsgType.bye { lock.withLock { byes.append(h.kv) }; return }
        _ = Proto.preamble.withUnsafeBytes { Darwin.write(c, $0.baseAddress, $0.count) }
        let link = Link(c, h.kv)
        let n: Int = lock.withLock { all.append(link); return all.count - 1 }
        var ack = ["proto": "1", "name": "电视", "accepted": "1", "maxFps": "60", "maxSize": "1920x1080", "maxBitrate": "20000000"]
        ack.merge(lock.withLock { answer }(h.kv, n)) { $1 }
        link.send(MsgType.helloAck, ack)
        if ack["accepted"] == "0" { link.finish(); return }
        while let m = try? r.read() {
            link.add(m)
            if m.type == MsgType.bye { break }
        }
        link.finish()
    }
}

/// 假的采集编码：开始后每 10 毫秒一帧，记下会话都让它做了什么。
final class FakeMedia: MediaPipeline, @unchecked Sendable {
    private let lock = NSLock()
    private weak var sink: MediaSink?
    private var running = false, paused = false, wantKey = false
    private(set) var starts = 0, updates = 0, stops = 0, keys = 0
    private(set) var caps: TvCaps?
    private(set) var settings: CastSettings?
    private(set) var bitrate = 0
    private let q = DispatchQueue(label: "假编码")
    private var timer: DispatchSourceTimer?

    func attach(_ s: MediaSink) { sink = s }

    func start(caps: TvCaps, settings: CastSettings) {
        q.async { [self] in
            starts += 1
            running = true
            paused = false
            begin(caps, settings)
            sink?.audioFormat(rate: 48000, channels: 2)
            if timer != nil { return }
            let t = DispatchSource.makeTimerSource(queue: q)
            t.schedule(deadline: .now(), repeating: .milliseconds(10))
            t.setEventHandler { [self] in frame() }
            t.resume()
            timer = t
        }
    }

    private func begin(_ c: TvCaps, _ s: CastSettings) {
        caps = c
        settings = s
        sink?.videoFormat(codec: "avc", width: c.maxWidth, height: c.maxHeight, fps: c.maxFps, bitrate: bitrate, rotation: 0)
        sink?.videoConfig(Data([0, 0, 0, 1, 0x67, 0, 0, 0, 1, 0x68]))
        wantKey = true
    }

    /// 系统一块声音都不给。
    var noSound: Bool { get { quiet.with { $0 } } set { quiet.with { $0 = newValue } } }
    private let quiet = Locked(false)

    private func frame() {
        guard running, !paused else { return }
        sink?.videoFrame(Data([0, 0, 0, 1, wantKey ? 0x65 : 0x41]) + Data(count: 2000), key: wantKey, ptsUs: Proto.nowUs())
        wantKey = false
        if !noSound { sink?.audio(Data(repeating: 0x20, count: 1920), ptsUs: Proto.nowUs()) }
    }

    func update(caps: TvCaps, settings: CastSettings) { q.async { [self] in updates += 1; begin(caps, settings) } }
    func setBitrate(_ bps: Int) { q.async { [self] in bitrate = bps } }
    func setVideoPaused(_ p: Bool) { q.async { [self] in paused = p } }
    func requestKeyFrame() { q.async { [self] in keys += 1; wantKey = true } }
    func stop() { q.sync { stops += 1; running = false; timer?.cancel(); timer = nil } }
    func now<T>(_ f: (FakeMedia) -> T) -> T { q.sync { f(self) } }
}
