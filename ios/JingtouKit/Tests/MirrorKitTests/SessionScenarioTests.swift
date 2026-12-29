import Darwin
import XCTest
@testable import MirrorKit

// 按剧本应答的假电视：每条连接怎么回由测试写，看会话引擎真的发了什么。和 SessionEngineTests 互不依赖，各自从头验一遍。

final class TvConn: @unchecked Sendable {
    let fd: Int32
    let reader: MessageReader
    let lock = NSLock()
    var bytes: Int64 = 0
    init(_ fd: Int32) { self.fd = fd; reader = MessageReader(FdSource(fd)) }

    func send(_ m: Message) {
        lock.lock(); defer { lock.unlock() }
        var d = Data(m.header); d.append(m.payload)
        d.withUnsafeBytes { _ = Darwin.write(fd, $0.baseAddress, $0.count) }
    }
    func send(_ type: UInt8, _ pairs: [(String, String)]) {
        var kv = KeyValues(); for (k, v) in pairs { kv.put(k, v) }
        send(Message(type: type, kv: kv))
    }
    func preamble() { Proto.preamble.withUnsafeBytes { _ = Darwin.write(fd, $0.baseAddress, $0.count) } }
    func read() -> Message? {
        let m = try? reader.read()
        lock.withLock { bytes = reader.bytesRead }
        return m
    }
    func close() { Darwin.shutdown(fd, SHUT_RDWR); Darwin.close(fd) }
}

/// 每条进来的连接按顺序交给 handler(序号, 连接, 首条消息)。
final class ScriptedTv: @unchecked Sendable {
    let port: Int
    private let lfd: Int32
    private let lock = NSLock()
    private var _firsts: [Message] = []
    var firsts: [Message] { lock.withLock { _firsts } }

    init(_ handler: @escaping @Sendable (Int, TvConn, Message) -> Void) {
        let lfd = socket(AF_INET, SOCK_STREAM, 0)
        self.lfd = lfd
        setOption(lfd, SOL_SOCKET, SO_REUSEADDR, 1)
        var a = sockaddr_in(); a.sin_len = 16; a.sin_family = sa_family_t(AF_INET); a.sin_addr.s_addr = UInt32(0x7F000001).bigEndian
        _ = withUnsafePointer(to: &a) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(lfd, $0, 16) } }
        listen(lfd, 16)
        var len = socklen_t(16)
        _ = withUnsafeMutablePointer(to: &a) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(lfd, $0, &len) } }
        port = Int(UInt16(bigEndian: a.sin_port))
        let l = lfd
        Thread.detachNewThread { [self] in
            var n = 0
            while true {
                let fd = accept(l, nil, nil)
                if fd < 0 { return }
                setOption(fd, SOL_SOCKET, SO_NOSIGPIPE, 1)
                let i = n; n += 1
                Thread.detachNewThread { [self] in
                    let c = TvConn(fd)
                    c.preamble()
                    guard (try? c.reader.readPreamble()) != nil, let first = c.read() else { c.close(); return }
                    lock.withLock { _firsts.append(first) }
                    handler(i, c, first)
                }
            }
        }
    }
    func stop() { Darwin.close(lfd) }

    static let caps: [(String, String)] = [("proto", "1"), ("name", "假电视"), ("maxBitrate", "40000000"), ("maxFps", "60"),
                                           ("maxSize", "1920x1080"), ("pipeline", "vo"), ("accepted", "1"), ("trustV", "1")]

    /// 接受后一直回报告、答 PING，读到 EOF 或 BYE 为止；返回收到的全部消息。
    @discardableResult
    static func serve(_ c: TvConn, until: (@Sendable (Message) -> Bool)? = nil) -> [Message] {
        var got: [Message] = []
        let alive = Locked(true)
        Thread.detachNewThread {
            while alive.with({ $0 }) {
                var kv = KeyValues(); kv.put("bytes", c.lock.withLock { c.bytes }); kv.put("latencyMs", 40)
                c.send(Message(type: MsgType.recvReport, ptsUs: Proto.nowUs(), payload: kv.encode()))
                usleep(100_000)
            }
        }
        while let m = c.read() {
            got.append(m)
            if m.type == MsgType.bye { break }
            if let u = until, u(m) { break }
        }
        alive.with { $0 = false }
        return got
    }
}

final class ScriptedMedia: MediaPipeline, @unchecked Sendable {
    let lock = NSLock()
    var sink: MediaSink?
    var log: [String] = []
    func note(_ s: String) { lock.withLock { log.append(s) } }
    var calls: [String] { lock.withLock { log } }
    func attach(_ s: MediaSink) { sink = s }
    func start(caps: TvCaps, settings: CastSettings) {
        note("start \(caps.maxFps) \(caps.maxWidth)x\(caps.maxHeight)")
        sink?.videoFormat(codec: "avc", width: 1920, height: 1080, fps: caps.maxFps, bitrate: 8_000_000, rotation: 0)
        sink?.videoConfig(Data([0, 0, 0, 1, 0x67]))
        sink?.videoFrame(Data([0, 0, 0, 1, 0x65, 1, 2, 3]), key: true, ptsUs: Proto.nowUs())
        if settings.sendAudio { sink?.audioFormat(rate: 48000, channels: 2) }
    }
    func update(caps: TvCaps, settings: CastSettings) { note("update") }
    func setBitrate(_ bps: Int) { note("bitrate") }
    func setVideoPaused(_ p: Bool) { note("paused \(p)") }
    func requestKeyFrame() { note("key") }
    func stop() { note("stop") }
}

final class Snaps: @unchecked Sendable {
    let lock = NSLock()
    var all: [SessionSnapshot] = []
    func add(_ s: SessionSnapshot) { lock.withLock { all.append(s) } }
    var phases: [SessionPhase] {
        lock.withLock { all.map(\.phase).reduce(into: [SessionPhase]()) { if $0.last != $1 { $0.append($1) } } }
    }
    var last: SessionSnapshot? { lock.withLock { all.last } }
}

final class SessionScenarioTests: XCTestCase {
    var dir: URL!
    override func setUp() { dir = FileManager.default.temporaryDirectory.appendingPathComponent("rev-\(UUID().uuidString)") }
    override func tearDown() { try? FileManager.default.removeItem(at: dir) }

    func wait(_ what: String, _ sec: Double = 6, _ cond: () -> Bool) {
        let end = Date().addingTimeInterval(sec)
        while !cond(), Date() < end { usleep(20_000) }
        XCTAssertTrue(cond(), what)
    }

    func engine(_ tv: ScriptedTv, _ media: ScriptedMedia, _ snaps: Snaps, store: TvStore? = nil) -> SessionEngine {
        SessionEngine(media: media, store: store ?? TvStore(directory: dir, secrets: NoSecrets()),
                      tv: TvRecord(id: "t", name: "假电视", host: "127.0.0.1", port: tv.port), settings: CastSettings(),
                      onChange: { snaps.add($0) })
    }

    func testAckLengthCheckedBeforeReadingBody() {
        let closed = Locked(false)
        let tv = ScriptedTv { _, c, _ in
            defer { c.close() }
            let header = Message.encodeHeader(type: MsgType.helloAck, flags: 0, length: 4097, ptsUs: 0)
            _ = header.withUnsafeBytes { Darwin.write(c.fd, $0.baseAddress, $0.count) }
            // 不发正文。若先读正文，要等 5 秒超时。
            if c.read() == nil { closed.with { $0 = true } }
        }
        let media = ScriptedMedia(), e = engine(tv, media, Snaps())
        defer { e.stop(); e.waitUntilEnded(timeout: 3); tv.stop() }
        e.start()
        wait("超限立即关闭并重试", 1.5) { closed.with { $0 } && e.snapshot.hint == "handshake" }
        XCTAssertTrue(media.calls.isEmpty)
    }

    func testAckAtLimitIsAccepted() {
        let tv = ScriptedTv { _, c, _ in
            defer { c.close() }
            c.send(Message(type: MsgType.helloAck, payload: Data("accepted=1\n".utf8) + Data(repeating: 32, count: 4096 - 11)))
            ScriptedTv.serve(c)
        }
        let e = engine(tv, ScriptedMedia(), Snaps())
        defer { e.stop(); e.waitUntilEnded(timeout: 3); tv.stop() }
        e.start()
        wait("4 KiB 合法") { e.snapshot.phase == .streaming }
    }

    /// 接受 → 投屏 → 停止：HELLO 字段、BYE、结束原因。
    func testHappyPathAndStop() {
        let got = Locked([Message]())
        let tv = ScriptedTv { _, c, first in
            guard first.type == MsgType.hello else { return c.close() }
            c.send(MsgType.helloAck, ScriptedTv.caps)
            let m = ScriptedTv.serve(c)
            got.with { $0 = m }
            c.close()
        }
        let media = ScriptedMedia(), snaps = Snaps()
        let e = engine(tv, media, snaps)
        e.start()
        wait("投上") { e.snapshot.phase == .streaming }
        let hello = tv.firsts[0].kv
        XCTAssertEqual(hello.get("proto"), "1")
        XCTAssertTrue(ProtocolFields.isValidTvId(hello.get("id")))
        XCTAssertNotNil(hello.get("waitMs")); XCTAssertNotNil(hello.get("waitLeftMs"))
        XCTAssertEqual(hello.get("trustV"), "1")
        usleep(300_000)
        e.stop()
        XCTAssertTrue(e.waitUntilEnded(timeout: 3))
        wait("电视收到 BYE") { got.with { $0.last?.type == MsgType.bye } }
        let all = got.with { $0 }
        XCTAssertEqual(all.last?.kv.get("reason"), "user")
        XCTAssertEqual(snaps.last?.phase, .ended)
        XCTAssertEqual(snaps.last?.endCode, "stopped")
    }

    /// 首次确认：need_confirm 两次后接受，拿到密钥；下一次凭证明直接接上。
    func testConfirmThenAcceptThenTrusted() {
        let tv = ScriptedTv { i, c, first in
            if first.type == MsgType.hello, i < 2 {
                c.send(MsgType.helloAck, [("proto", "1"), ("accepted", "0"), ("reason", "need_confirm"), ("confirmFor", "first"), ("tvId", "tv-1")])
                return c.close()
            }
            guard first.type == MsgType.hello else { return c.close() }
            c.send(MsgType.helloAck, ScriptedTv.caps + [("tvId", "tv-1"), ("trustKey", "00112233445566778899aabbccddeeff")])
            ScriptedTv.serve(c); c.close()
        }
        let media = ScriptedMedia(), snaps = Snaps()
        let e = engine(tv, media, snaps)
        e.start()
        wait("等确认") { e.snapshot.phase == .waitingConfirm }
        XCTAssertEqual(e.snapshot.hint, "first_visit")
        wait("投上") { e.snapshot.phase == .streaming }
        let waits = tv.firsts.prefix(3).map { $0.kv.getLong("waitMs", -1) }
        XCTAssertTrue(waits[2] > waits[0])
        e.stop(); XCTAssertTrue(e.waitUntilEnded(timeout: 3))

        // 第二次：这回带证明，不用再等确认
        let before = tv.firsts.count
        let again = engine(tv, ScriptedMedia(), Snaps())
        again.start()
        wait("又投上") { again.snapshot.phase == .streaming }
        let hello = tv.firsts[before].kv
        XCTAssertTrue(TrustProof.verify(TrustProof.read(hello), key: "00112233445566778899aabbccddeeff", tvId: "tv-1", phoneId: hello.get("id", "")))
        again.stop(); XCTAssertTrue(again.waitUntilEnded(timeout: 3))
        tv.stop()
    }

    /// iOS 锁屏结束旧会话。模拟用户解锁后重开，旧 P8 在电视批准新一轮后才被处理。
    func testLateScreenOffWithdrawalAfterNewApproval() throws {
        let received = DispatchSemaphore(value: 0), release = DispatchSemaphore(value: 0), processed = DispatchSemaphore(value: 0)
        let approved = Locked<KeyValues?>(nil)
        let tv = ScriptedTv { n, c, first in
            defer { c.close() }
            if first.type == MsgType.bye {
                received.signal()
                _ = release.wait(timeout: .now() + 5)
                approved.with { current in
                    if current?.get("id") == first.kv.get("id"), current?.get("waitId") == first.kv.get("waitId") { current = nil }
                }
                processed.signal()
                return
            }
            if n == 2 {
                approved.with { $0 = first.kv }
                release.signal()
                XCTAssertEqual(processed.wait(timeout: .now() + 2), .success)
            }
            if n >= 3, approved.with({ $0?.get("waitId") == first.kv.get("waitId") && $0 != nil }) {
                c.send(MsgType.helloAck, ScriptedTv.caps) // 无 waitId 回显
                ScriptedTv.serve(c)
            } else {
                c.send(MsgType.helloAck, [("accepted", "0"), ("reason", "need_confirm")])
            }
        }
        defer { release.signal(); tv.stop() }
        let old = engine(tv, ScriptedMedia(), Snaps())
        old.start()
        wait("首轮待确认") { old.snapshot.phase == .waitingConfirm }
        old.captureStopped(reason: "screen_off")
        XCTAssertTrue(old.waitUntilEnded(timeout: 2))
        XCTAssertEqual(old.snapshot.endCode, "screen_off")
        XCTAssertEqual(received.wait(timeout: .now() + 2), .success)
        let fresh = engine(tv, ScriptedMedia(), Snaps())
        fresh.start()
        defer { fresh.stop(); XCTAssertTrue(fresh.waitUntilEnded(timeout: 2)) }
        wait("再次批准后接通", 2.5) { fresh.snapshot.phase == .streaming }
        let packets = tv.firsts
        XCTAssertEqual(packets.map(\.type), [MsgType.hello, MsgType.bye, MsgType.hello, MsgType.hello])
        guard packets.count == 4 else { return }
        XCTAssertTrue(packets.allSatisfy { $0.kv.get("id") == packets[0].kv.get("id") })
        let rounds = try packets.map { try XCTUnwrap($0.kv.get("waitId")) }
        XCTAssertEqual(rounds[0], rounds[1])
        XCTAssertNotEqual(rounds[1], rounds[2])
        XCTAssertEqual(rounds[2], rounds[3])
        XCTAssertNotNil(approved.with { $0 })
    }

    func testWithdrawWhileWaiting() {
        let tv = ScriptedTv { _, c, first in
            if first.type == MsgType.hello {
                c.send(MsgType.helloAck, [("proto", "1"), ("accepted", "0"), ("reason", "need_confirm")])
            }
            c.close()
        }
        let snaps = Snaps()
        let e = engine(tv, ScriptedMedia(), snaps)
        e.start()
        wait("等确认") { e.snapshot.phase == .waitingConfirm }
        e.stop("cancelled")
        XCTAssertTrue(e.waitUntilEnded(timeout: 3))
        wait("撤回") { tv.firsts.contains { $0.type == MsgType.bye } }
        let bye = tv.firsts.first { $0.type == MsgType.bye }!.kv
        XCTAssertEqual(bye.get("reason"), "user")
        XCTAssertEqual(bye.get("id"), tv.firsts[0].kv.get("id"))
        XCTAssertEqual(snaps.last?.endCode, "cancelled")
    }

    func testDenied() {
        let tv = ScriptedTv { _, c, _ in
            c.send(MsgType.helloAck, [("proto", "1"), ("accepted", "0"), ("reason", "denied"), ("retryAfterMs", "30000"), ("denyScope", "busy")])
            c.close()
        }
        let snaps = Snaps(), media = ScriptedMedia()
        let e = engine(tv, media, snaps)
        e.start()
        wait("拒绝") { snaps.last?.phase == .denied }
        XCTAssertEqual(snaps.last?.endCode, "denied_busy")
        XCTAssertEqual(snaps.last?.retryAfterMs, 30000)
        XCTAssertTrue(e.waitUntilEnded(timeout: 2))
        usleep(1_300_000)
        XCTAssertEqual(tv.firsts.count, 1, "拒绝后不该再连")
    }

    func testByeReplacedEnds() {
        let tv = ScriptedTv { _, c, _ in
            c.send(MsgType.helloAck, ScriptedTv.caps)
            usleep(400_000)
            c.send(MsgType.bye, [("reason", "replaced")])
            usleep(200_000); c.close()
        }
        let snaps = Snaps()
        let e = engine(tv, ScriptedMedia(), snaps)
        e.start()
        wait("结束") { snaps.last?.phase == .ended }
        XCTAssertEqual(snaps.last?.endCode, "replaced")
        usleep(1_500_000)
        XCTAssertEqual(tv.firsts.count, 1, "被接管后不该重连")
        XCTAssertTrue(e.waitUntilEnded(timeout: 1))
    }

    /// 断线 → 重连：新连接上要重新收到格式、参数集、关键帧、声音格式。
    func testLostThenReconnect() {
        let second = Locked([Message]())
        let tv = ScriptedTv { i, c, _ in
            c.send(MsgType.helloAck, ScriptedTv.caps)
            if i == 0 { usleep(500_000); return c.close() }
            let m = ScriptedTv.serve(c); second.with { $0 = m }; c.close()
        }
        let snaps = Snaps(), media = ScriptedMedia()
        let e = engine(tv, media, snaps)
        e.start()
        wait("重连中") { snaps.phases.contains(.reconnecting) }
        wait("重连上") { snaps.phases.last == .streaming && tv.firsts.count == 2 }
        usleep(300_000)
        e.stop(); XCTAssertTrue(e.waitUntilEnded(timeout: 3))
        wait("收尾") { second.with { !$0.isEmpty } }
        let types = second.with { $0.map { MsgType.name($0.type) + ($0.type == MsgType.videoData ? "/\($0.flags)" : "") } }
        XCTAssertTrue(types.contains("VIDEO_FORMAT")); XCTAssertTrue(types.contains("VIDEO_DATA/2")); XCTAssertTrue(types.contains("AUDIO_FORMAT"))
        let left = tv.firsts[1].kv.getLong("waitLeftMs", -1)
        XCTAssertTrue((1...30_000).contains(left), "重连按 30 秒算，现在 \(left)")
    }

    /// 信任：拿到密钥后，同一目录的两个 TvStore（当成两个进程）签出来的计数不能重、证明要对。
    func testTrustProofAcrossStores() {
        let a = TvStore(directory: dir, secrets: NoSecrets()), b = TvStore(directory: dir, secrets: NoSecrets())
        var ack = KeyValues()
        for (k, v) in ScriptedTv.caps + [("tvId", "tv-1"), ("trustKey", "00112233445566778899aabbccddeeff")] { ack.put(k, v) }
        a.accepted(host: "10.0.0.2", port: 27183, ack: ack, since: 0)
        var ctrs: [Int64] = []
        let lock = NSLock()
        DispatchQueue.concurrentPerform(iterations: 200) { i in
            var kv = KeyValues(); kv.put("id", a.phoneId)
            _ = (i % 2 == 0 ? a : b).sign(&kv, host: "10.0.0.2", port: 27183)
            let p = TrustProof.read(kv)
            XCTAssertTrue(TrustProof.verify(p, key: "00112233445566778899aabbccddeeff", tvId: "tv-1", phoneId: a.phoneId))
            lock.withLock { ctrs.append(p.ctr) }
        }
        XCTAssertEqual(Set(ctrs).count, 200, "计数撞号")
    }

    /// 投屏中换电视：新的接受后旧的收到 BYE switched。
    func testSwitchTv() {
        let xGot = Locked([Message]())
        let x = ScriptedTv { _, c, _ in
            c.send(MsgType.helloAck, ScriptedTv.caps + [("tvId", "tv-x")])
            let m = ScriptedTv.serve(c); xGot.with { $0 = m }; c.close()
        }
        let yGot = Locked([Message]())
        let y = ScriptedTv { _, c, _ in
            c.send(MsgType.helloAck, ScriptedTv.caps + [("tvId", "tv-y")])
            let m = ScriptedTv.serve(c); yGot.with { $0 = m }; c.close()
        }
        let snaps = Snaps(), media = ScriptedMedia()
        let e = engine(x, media, snaps)
        e.start()
        wait("投上 X") { e.snapshot.phase == .streaming }
        e.switchTv(to: TvRecord(id: "y", name: "Y", host: "localhost", port: y.port))
        wait("换到 Y") { e.snapshot.tv?.tvId == "tv-y" && e.snapshot.switchingTo == nil }
        wait("X 收到 BYE") { xGot.with { $0.last?.type == MsgType.bye } }
        XCTAssertEqual(xGot.with { $0.last?.kv.get("reason") }, "switched")
        usleep(300_000)
        e.stop(); XCTAssertTrue(e.waitUntilEnded(timeout: 3))
        wait("Y 收尾") { yGot.with { $0.last?.type == MsgType.bye } }
        let types = yGot.with { $0.map { MsgType.name($0.type) + ($0.type == MsgType.videoData ? "/\($0.flags)" : "") } }
        XCTAssertEqual(Array(types.filter { $0.hasPrefix("VIDEO") }.prefix(3)), ["VIDEO_FORMAT", "VIDEO_DATA/2", "VIDEO_DATA/1"], "格式、参数集、关键帧")
        XCTAssertEqual(snaps.phases.filter { $0 == .reconnecting }.count, 0)
    }

    /// 握手还没回来就停：要马上收尾，电视晚到的接受不能变成一场没人管的投屏。
    func testStopDuringHandshake() {
        let got = Locked([Message]())
        let tv = ScriptedTv { _, c, _ in
            usleep(600_000)
            c.send(MsgType.helloAck, ScriptedTv.caps)
            let m = ScriptedTv.serve(c); got.with { $0 = m }; c.close()
        }
        let snaps = Snaps(), media = ScriptedMedia()
        let e = engine(tv, media, snaps)
        e.start()
        wait("HELLO 到了") { tv.firsts.count == 1 }
        let t = Date()
        e.stop()
        XCTAssertTrue(e.waitUntilEnded(timeout: 2))
        XCTAssertLessThan(Date().timeIntervalSince(t), 0.4, "不能等到电视回话才停")
        XCTAssertEqual(snaps.last?.phase, .ended)
        usleep(1_200_000)
        XCTAssertFalse(media.calls.contains { $0.hasPrefix("start") })
    }

    /// 电视发 MODE / VIEW / CAPS / KEYFRAME_REQUEST。
    func testTvRequests() {
        let got = Locked([Message]())
        let tv = ScriptedTv { _, c, _ in
            c.send(MsgType.helloAck, ScriptedTv.caps)
            Thread.detachNewThread {
                usleep(300_000); c.send(MsgType.mode, [("mode", "quality")])
                usleep(200_000); c.send(MsgType.view, [("fit", "cover")])
                usleep(200_000); c.send(Message(type: MsgType.keyframeRequest))
                usleep(200_000); c.send(MsgType.caps, [("maxFps", "30"), ("maxSize", "1920x1080"), ("pipeline", "codec")])
            }
            let m = ScriptedTv.serve(c); got.with { $0 = m }; c.close()
        }
        let snaps = Snaps(), media = ScriptedMedia()
        let store = TvStore(directory: dir, secrets: NoSecrets())
        let e = engine(tv, media, snaps, store: store)
        e.start()
        wait("投上") { e.snapshot.phase == .streaming }
        wait("兼容播放") { e.snapshot.pipeline == "codec" }
        let snap = e.snapshot
        e.stop(); XCTAssertTrue(e.waitUntilEnded(timeout: 3))
        wait("收尾") { got.with { $0.last?.type == MsgType.bye } }
        let ctl = got.with { $0.filter { $0.type == MsgType.mode || $0.type == MsgType.view }.map { MsgType.name($0.type) + " " + $0.kv.description } }
        XCTAssertEqual(snap.settings.mode, .quality); XCTAssertEqual(snap.settings.fit, .cover)
        XCTAssertEqual(store.settings.mode, .quality)
        XCTAssertTrue(media.calls.contains("key"))
        XCTAssertTrue(ctl.contains { $0.contains("mode=quality") }); XCTAssertTrue(ctl.contains { $0.contains("fit=cover") })
    }

    /// 电视接受后一声不吭：5 秒读超时，转重连。
    func testSilentTvTimesOut() {
        let tv = ScriptedTv { i, c, _ in
            c.send(MsgType.helloAck, ScriptedTv.caps)
            if i == 0 { sleep(9); return c.close() }
            ScriptedTv.serve(c); c.close()
        }
        let snaps = Snaps()
        let e = engine(tv, ScriptedMedia(), snaps)
        e.start()
        wait("投上") { e.snapshot.phase == .streaming }
        let t = Date()
        wait("发现断了", 8) { snaps.phases.contains(.reconnecting) }
        XCTAssertGreaterThan(Date().timeIntervalSince(t), 4, "5 秒没动静才算断")
        wait("重连上", 4) { snaps.phases.last == .streaming && tv.firsts.count == 2 }
        e.stop(); XCTAssertTrue(e.waitUntilEnded(timeout: 3))
    }

    /// 换电视被拒：留在旧电视，旧电视不断。
    func testSwitchDeniedStaysOnOld() {
        let xGot = Locked(0)
        let x = ScriptedTv { _, c, _ in
            c.send(MsgType.helloAck, ScriptedTv.caps + [("tvId", "tv-x")])
            ScriptedTv.serve(c, until: { _ in xGot.with { $0 += 1 }; return false }); c.close()
        }
        let y = ScriptedTv { _, c, _ in
            c.send(MsgType.helloAck, [("proto", "1"), ("accepted", "0"), ("reason", "denied"), ("tvId", "tv-y")]); c.close()
        }
        let snaps = Snaps(), media = ScriptedMedia()
        let e = engine(x, media, snaps)
        e.start()
        wait("投上 X") { e.snapshot.phase == .streaming }
        e.switchTv(to: TvRecord(id: "y", name: "Y", host: "localhost", port: y.port))
        wait("没换成") { e.snapshot.endCode == "switch_denied" }
        XCTAssertEqual(e.snapshot.phase, .streaming)
        XCTAssertNil(e.snapshot.switchingTo)
        XCTAssertEqual(x.firsts.count, 1)
        e.stop(); XCTAssertTrue(e.waitUntilEnded(timeout: 3))
    }

    /// 换电视途中旧电视断了，新的随后接受。
    func testOldLostDuringSwitch() {
        let x = ScriptedTv { i, c, _ in
            if i > 0 { return c.close() }
            c.send(MsgType.helloAck, ScriptedTv.caps + [("tvId", "tv-x")])
            usleep(800_000); c.close()
        }
        let y = ScriptedTv { i, c, _ in
            if i < 2 { c.send(MsgType.helloAck, [("proto", "1"), ("accepted", "0"), ("reason", "need_confirm"), ("tvId", "tv-y")]); return c.close() }
            c.send(MsgType.helloAck, ScriptedTv.caps + [("tvId", "tv-y")])
            ScriptedTv.serve(c); c.close()
        }
        let snaps = Snaps(), media = ScriptedMedia()
        let e = engine(x, media, snaps)
        e.start()
        wait("投上 X") { e.snapshot.phase == .streaming }
        e.switchTv(to: TvRecord(id: "y", name: "Y", host: "localhost", port: y.port))
        wait("换到 Y", 8) { e.snapshot.tv?.tvId == "tv-y" && e.snapshot.phase == .streaming && e.snapshot.switchingTo == nil }
        usleep(1_500_000)
        XCTAssertEqual(e.snapshot.phase, .streaming)
        e.stop(); XCTAssertTrue(e.waitUntilEnded(timeout: 3))
    }
}
