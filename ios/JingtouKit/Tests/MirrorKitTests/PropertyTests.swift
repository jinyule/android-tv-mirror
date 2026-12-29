import PropertySupport
import XCTest
@testable import MirrorKit

final class PropertyTests: XCTestCase {
    func testReplayAndShrink() {
        var a = Draw(7), b = Draw(7)
        let noise = (0..<40).map { _ in a.int(0...9) }
        XCTAssertEqual(noise, (0..<40).map { _ in b.int(0...9) })
        let trace = noise + [10] + noise + [11] + noise
        XCTAssertEqual(shrink(trace) { $0.contains(10) && $0.contains(11) }, [10, 11])
    }

    // 7840eb95、75a3dc06：同轮搬家、换位和新电视占址，边搜边报和最后一次给全都要认准原来的记录。
    func testDiscoveryRounds() throws {
        try forAll(1...5, draw: { rng in
            (Array(1...4).shuffled(using: &rng), Array(0...3).shuffled(using: &rng), rng.int(0...4))
        }) { rounds in
            let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            defer { try? FileManager.default.removeItem(at: dir) }
            let store = TvStore(directory: dir, secrets: NoSecrets(), signal: dir.lastPathComponent)
            func host(_ n: Int) -> String { "192.0.2.\(n)" }
            for n in 1...3 {
                let tv = TvRecord(id: "row\(n)", tvId: "tv\(n)", name: "电视\(n)", host: host(n), port: 27183)
                store.remember(tv, pin: n == 1)
                store.rename(tv, to: "名字\(n)")
            }
            let before = store.records()
            for (locations, order, count) in rounds {
                let replies = order.map { FoundTv(name: "电视\($0 + 1)", host: host(locations[$0]), port: 27183, tvId: "tv\($0 + 1)") }
                for r in replies.prefix(count) { store.applyFound([r], settled: false) }
                store.applyFound(replies)
                let now = store.records()
                guard now.count == 3 else { return "历史条数变化" }
                for (old, tv) in zip(before, now) {
                    guard tv.id == old.id, tv.tvId == old.tvId, tv.customName == old.customName,
                          tv.lastUsed == old.lastUsed else { return "记录串台或排序变化" }
                    guard replies.contains(where: { $0.tvId == tv.tvId && $0.host == tv.host }) else { return "没跟随新地址" }
                }
            }
            return nil
        }
    }

    // 69a5719d、7840eb95：新密钥必须能由另一个进程重新读到；删除之后的旧握手不能复活它。
    func testAcceptedAcrossStores() throws {
        enum Step: CaseIterable { case accept, wrongTv, deleteBeforeAck, deleteThenUndo }
        try forAll(1...5, draw: { $0.pick(Step.allCases) }) { steps in
            let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            defer { try? FileManager.default.removeItem(at: dir) }
            func open() -> TvStore { TvStore(directory: dir, secrets: NoSecrets(), signal: dir.lastPathComponent) }
            let store = open(), host = "192.0.2.17", id = "tv-a"
            for (n, event) in steps.enumerated() {
                let port = 27183 + n
                var ack = KeyValues(), hello = KeyValues()
                ack.put("tvId", id); ack.put("trustV", "1")
                let key = String(repeating: String(n), count: 32)
                ack.put("trustKey", key)
                let since = store.sign(&hello, host: host, port: port, tvId: id)
                let addrs = store.book().trust.first?.addrs ?? []
                if event == .deleteBeforeAck || event == .deleteThenUndo {
                    let undo = store.delete([.init(host: host, port: port, tvId: id)])
                    if event == .deleteThenUndo { store.restore(undo) }
                }
                let failure = store.accepted(host: host, port: port, ack: ack, since: since, another: event == .wrongTv)
                let entry = open().book().trust.first
                if event == .deleteBeforeAck {
                    if failure != .deleted || entry != nil { return "已删除的旧握手仍被确认" }
                } else {
                    guard failure == nil, entry?.tvId == id, entry?.key == key else { return "重开后没有新凭据" }
                    if event == .wrongTv && entry?.addrs != addrs { return "误连改了目标地址" }
                }
            }
            return nil
        }
    }

    func testSharedTokenDeleteAndUndo() throws {
        try forAll(2...8, draw: { $0.next() }) { values in
            guard values.count >= 2 else { return nil }
            let host = "192.0.2.10", port = 27183
            var b = TvBook()
            let ids = values.indices.sorted { values[$0] < values[$1] }.map { "tv\($0)" }
            for id in ids { b.remember(name: id, host: host, port: port, tvId: id) }
            b.scanned(hosts: [host], port: port, tvId: nil, token: "ABCD2345", wallMs: 1)
            let original = b
            var undo: [TvBook.Undo] = []
            for id in ids {
                undo.append(b.delete([.init(host: host, port: port, tvId: id)]))
                guard b.trust.isEmpty == b.history.isEmpty else { return "令牌没有留到最后一台" }
                for e in b.history {
                    var hello = KeyValues()
                    b.sign(&hello, host: host, port: port, tvId: e.tvId, wallMs: 2) { _ in nil }
                    if !hello.has("qrToken") { return "留下的电视用不了令牌" }
                }
            }
            for u in undo.reversed() { b.restore(u) }
            return b.history == original.history && b.trust == original.trust && b.gone.isEmpty ? nil : "撤销未还原"
        }
    }

    // 2de857f7、07186718：首页询问只改同址同编号的有效名字，不更改身份或用户改名。
    func testWatchNameIsolation() throws {
        try forAll(draw: { ($0.pick(["tv-a", "tv-b", nil]), $0.int(1...2), $0.int(1...2), $0.pick(["新名字", " ", "\u{200B}", "tv1"])) }) { events in
            var b = TvBook()
            b.remember(name: "原名", host: "tv1", port: 1, tvId: "tv-a")
            b.setCustomName(host: "tv1", port: 1, tvId: "tv-a", "客厅")
            var expected = b
            for (id, h, port, name) in events {
                b.takeName(name, host: "tv\(h)", port: port, tvId: id)
                if id == "tv-a", h == 1, port == 1, name == "新名字" { expected.history[0].name = name }
                if b != expected { return "询问改错了记录" }
            }
            return nil
        }
    }

    // 4819d4dc：协议大端、任意分片、重复键、换行、PONG 及握手长度。
    func testWireRoundTrip() throws {
        try forAll(1...8, draw: { ($0.next(), $0.int(1...23), $0.int(1...65535)) }) { events in
            for (bits, chunk, port) in events {
                let pts = Int64(bitPattern: bits)
                var kv = KeyValues()
                kv.put("name", "原名"); kv.put("port", port); kv.put("name", "客厅=\r\n\(bits)")
                let crlf = Data("a=x\ry\(String(repeating: "\r", count: chunk))\n".utf8)
                let value = "x\ry" + String(repeating: "\r", count: chunk - 1)
                guard KeyValues.decode(crlf).get("a") == value else { return "每行只应去掉一个尾回车" }
                let m = Message(type: MsgType.helloAck, flags: UInt8(truncatingIfNeeded: bits), ptsUs: pts, payload: kv.encode())
                let pong = ClockSync.makePong(t1: pts, t2: ~pts, t3: pts)
                var wire = Proto.preamble
                for msg in [m, pong] { wire.append(contentsOf: msg.header); wire.append(msg.payload) }
                let reader = MessageReader(BytesSource(wire, chunk: chunk))
                try reader.readPreamble()
                guard let received = try reader.read(maxPayload: 4096), received.type == m.type, received.flags == m.flags,
                      received.ptsUs == pts, received.kv == kv, received.kv.get("name") == "客厅=  \(bits)",
                      let back = try reader.read(), try ClockSync.parsePong(back) == (~pts, pts),
                      try reader.read() == nil, reader.bytesRead == wire.count else { return "分片往返不一致" }
                let over = Message.encodeHeader(type: MsgType.helloAck, flags: 0, length: 4096 + port, ptsUs: pts)
                let bad = MessageReader(BytesSource(Data(over), chunk: chunk))
                do { _ = try bad.read(maxPayload: 4096); return "接受了超限握手" }
                catch WireError.malformed { if bad.bytesRead != 16 { return "读了超限正文" } }
                let host = "192.0.2.\(chunk)"
                let qr = DiscoveryQr.build(hosts: [host, host], port: port, token: nil)
                guard let info = DiscoveryQr.parse(qr), info.hosts == [host], info.port == port else { return "二维码地址去重" }
                let addr = try AddressParser.parse("１９２。０００．２．\(chunk)：\(port)").get()
                if addr.host != host || addr.port != port { return "全角地址或端口" }
            }
            return nil
        }
    }

    // 76d8dff7：用一个已知 RTT 的样本验证偏移向零取整，包括两项同号、和超过 Int64 的情形。
    func testClockAndRateArithmetic() throws {
        try forAll(draw: { ($0.next(), Int64($0.int(1...1_000_000_000))) }) { values in
            for (bits, d) in values {
                let a = max(Int64.min + d, Int64(bitPattern: bits))
                var c = ClockSync()
                let mid = a - d / 2
                guard c.addSample(0, a, a, d) == d, c.offsetUs == mid - (mid > 0 ? d % 2 : 0) else { return "时钟中点" }
                // 独立算法，先拆商和余数。d ≤ 10^9，余数项可直接乘。
                let bytes = Int64(bits >> 1), scale: Int64 = 8_000_000
                let remainder = bytes % d * scale / d
                let q = bytes / d
                let expected = q > (.max - remainder) / scale ? Int64.max : q * scale + remainder
                if CongestionController.bitsPerSecond(bytes, d) != expected { return "速率不是精确整数商" }
                let video = Int(bytes % 60_000_001)
                let perSec = (Int64(video) + 1_548_800) / 8
                let expectedBuffer = min(1 << 20, max(64 << 10, perSec * 50 / 1000, perSec * min(d, 10_000_000) * 2 / 1_000_000))
                if Connection.sendBufferBytes(videoBps: video, rttUs: d) != expectedBuffer { return "发送缓冲改变" }
                let normal = bytes % 1_000_000_000
                if CongestionController.bitsPerSecond(normal, d) != normal * scale / d { return "普通速率改变" }
            }
            return nil
        }
    }

    func testReportAccounting() throws {
        try forAll(draw: { ($0.int(1...1_000_000), Int64(bitPattern: $0.next()), $0.pick([Int64.min, 0, 1_000_000, .max])) }) { events in
            let cc = CongestionController(actions: nil, mode: .lowLatency, maxBitrate: .max, audioOn: true, initialSentBytes: 0, nowUs: 0)
            var sent: Int64 = 0, ack: Int64 = 0
            for (size, report, now) in events {
                sent += Int64(size)
                cc.onSent(size, startUs: now)
                if cc.snapshot().inflightBytes != sent - ack { return "提前确认了未来写入" }
                cc.onReport(bytes: report, nowUs: now)
                if report > ack { ack = min(sent, report) }
                let s = cc.snapshot()
                guard s.sentBytes == sent, s.inflightBytes == sent - ack, s.netDelayMs >= 0,
                      (1_000_000...8_000_000).contains(s.bitrate) else { return "确认量或码率越界" }
            }
            return nil
        }
    }

    // 1f311c14：两种先后顺序只撤回一次，重试时只保留还没撤的请求。
    func testRetryRounds() throws {
        enum Step: CaseIterable { case connect, lost, saw, withdraw, switchAway, attempt }
        try forAll(8...64, draw: { $0.pick(Step.allCases) }) { steps in
            let p = RetryPolicy(0)
            var connected = false, seen = false, cancelled = false
            for (i, step) in steps.enumerated() {
                let now = Int64(i * 1000)
                switch step {
                case .connect:
                    p.onConnected()
                    connected = true; seen = false; cancelled = false
                case .lost:
                    if p.onLost(now) != 1000 || p.waitedMs(now) != 0 || p.attempts != 0 { return "重连计时" }
                    seen = false; cancelled = false
                case .attempt:
                    if cancelled { seen = false; cancelled = false }
                    p.onAttemptStart(now)
                    let left = p.budgetMs - p.waitedMs(now + 100)
                    if p.onFailure(now + 100, .needConfirm) != (left <= 0 ? nil : min(900, left)) { return "确认重试超预算" }
                case .saw:
                    if p.sawConfirmationRequest() != (cancelled && !seen) { return "等确认误撤回" }
                    seen = true
                case .withdraw, .switchAway:
                    let allowed = step == .withdraw || !connected
                    if p.withdrawConfirmationRequest(firstOnly: step == .switchAway) != (allowed && seen && !cancelled) { return "撤回次数" }
                    if allowed { cancelled = true }
                }
                if p.budgetMs != (connected ? 30_000 : 120_000) { return "预算轮次" }
            }
            return nil
        }
    }
}
