@testable import MirrorKit
import XCTest

/// 和安卓端的真代码逐条对答案。数据由 Golden/gen.sh 生成；想多跑一些：
/// `Golden/gen.sh /tmp/目录 30 123 && GOLDEN_DIR=/tmp/目录 swift test --filter GoldenTests`
final class GoldenTests: XCTestCase {
    private func lines(_ name: String, _ kinds: Set<String>) throws -> [[String]] {
        let dir = ProcessInfo.processInfo.environment["GOLDEN_DIR"].map { URL(fileURLWithPath: $0) }
            ?? URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("Golden")
        let out = try String(contentsOf: dir.appendingPathComponent(name + ".tsv"), encoding: .utf8).split(separator: "\n")
            .map { $0.split(separator: "\t", omittingEmptySubsequences: false).map(String.init) }.filter { kinds.contains($0[0]) }
        XCTAssertGreaterThan(out.count, 50)
        return out
    }

    private func bytes(_ s: String) -> Data { Data(base64Encoded: String(s.dropFirst()))! }
    private func text(_ s: String) -> String? { s == "-" ? nil : String(decoding: bytes(s), as: UTF8.self) }
    /// Swift 的 == 把组合字符当相等，这里要逐字节一样。
    private func same(_ a: String?, _ b: String?, _ why: String, line: UInt = #line) {
        XCTAssertEqual(a.map { Array($0.utf8) }, b.map { Array($0.utf8) }, "\(why)：\(a ?? "nil") ≠ \(b ?? "nil")", line: line)
    }

    func testDiscoveryQrParse() throws {
        for f in try lines("proto", ["qr"]) {
            let s = text(f[1])!, i = DiscoveryQr.parse(s)
            let kind: String
            switch DiscoveryQr.kind(of: s) {
            case .discovery: kind = "DISCOVERY"
            case .discoveryUnsupported: kind = "DISCOVERY_UNSUPPORTED"
            case .adbPairing: kind = "ADB_PAIRING"
            case .other: kind = "OTHER"
            }
            XCTAssertEqual(kind, f[2], s)
            XCTAssertEqual(i?.hosts.joined(separator: ",") ?? "-", f[3], s)
            XCTAssertEqual(i.map { String($0.port) } ?? "-", f[4], s)
            same(i?.tvId, text(f[5]), s)
            same(i?.name, text(f[6]), s)
            same(i?.token, text(f[7]), s)
            same(DiscoveryQr.toAppLink(s), text(f[8]), s)
        }
    }

    func testDiscoveryQrBuild() throws {
        for f in try lines("proto", ["build"]) {
            let hosts = text(f[1])!.split(separator: "|", omittingEmptySubsequences: false).map(String.init), port = Int(f[2])!
            same(DiscoveryQr.build(hosts: hosts, port: port, token: text(f[5])), text(f[6]), f[1])
            same(DiscoveryQr.buildLegacy(hosts: hosts, port: port, tvId: text(f[3]), name: text(f[4]), token: text(f[5])), text(f[7]), f[1])
        }
    }

    func testTrustProof() throws {
        for f in try lines("proto", ["trust"]) {
            var kv = KeyValues()
            kv.put("id", text(f[3])!)
            TrustProof.putProof(&kv, key: f[1], tvId: f[2], phoneId: text(f[3]), ctr: Int64(f[4])!)
            XCTAssertEqual(kv.encode(), bytes(f[5]), f[2])
        }
    }

    func testKeyValuesAndMessages() throws {
        for f in try lines("proto", ["kv", "msg"]) {
            if f[0] == "kv" {
                let kv = KeyValues.decode(bytes(f[1]))
                XCTAssertEqual(kv.encode(), bytes(f[2]), f[1])
                XCTAssertEqual(String(kv.getLong("a", -7)), f[3], f[1])
                XCTAssertEqual(String(kv.getInt("b", -7)), f[4], f[1])
                XCTAssertEqual(Caps(kv, mode: .quality, res: 1080).description, f[5], f[1])
                XCTAssertEqual(Caps(kv, mode: .lowLatency, res: 720).description, f[6], f[1])
            } else {
                let payload = bytes(f[4])
                let m = Message(type: UInt8(f[1])!, flags: UInt8(f[2])!, ptsUs: Int64(f[3])!, payload: payload)
                XCTAssertEqual(Data(Message.encodeHeader(type: m.type, flags: m.flags, length: payload.count, ptsUs: m.ptsUs)) + payload, bytes(f[5]))
                let back = try MessageReader(BytesSource(bytes(f[5]), chunk: 7)).read()
                XCTAssertEqual(back?.type, m.type)
                XCTAssertEqual(back?.flags, m.flags)
                XCTAssertEqual(back?.ptsUs, m.ptsUs)
                XCTAssertEqual(back?.payload, payload)
            }
        }
    }

    func testProtocolFields() throws {
        for f in try lines("proto", ["fields"]) {
            let kv = KeyValues.decode(bytes(f[1])), d = ProtocolFields.denial(kv)
            let got: [String] = [String(d.idle), String(d.retryAfterMs), String(d.retryAfterSeconds)]
            XCTAssertEqual(got, Array(f[2...4]), f[1])
            same(ProtocolFields.tvId(kv), text(f[5]), f[1])
            same(ProtocolFields.pipeline(kv), text(f[6]), f[1])
            let rest: [String] = [String(ProtocolFields.pairQrVersion(kv)), String(ProtocolFields.isMediaStuck(kv)),
                                  String(ProtocolFields.waitMs(kv) ?? -1), String(ProtocolFields.waitLeftMs(kv) ?? -1),
                                  String(TvTip.supported(kv)), String(TrustProof.isFirstVisit(kv)), String(TrustProof.isScanOnly(kv)),
                                  String(TrustProof.supported(kv)), String(kv.getLong("maxBitrate", 0))]
            XCTAssertEqual(rest, Array(f[7...]), "\(kv)")
        }
    }

    func testAddressParser() throws {
        for f in try lines("proto", ["addr"]) {
            let s = text(f[1])!
            switch AddressParser.parse(s) {
            case .success(let a):
                XCTAssertEqual("true \(a.host) \(a.port)", "\(f[2]) \(f[3]) \(f[4])", s)
                same(a.normalized, text(f[5]), s)
            case .failure: XCTAssertEqual("false", f[2], s)
            }
        }
    }

    func testClockSync() throws {
        var c = ClockSync()
        for f in try lines("proto", ["clock0", "clock"]) {
            if f[0] == "clock0" { c = ClockSync(); continue }
            let t = f[1...4].map { Int64($0)! }
            XCTAssertEqual([c.addSample(t[0], t[1], t[2], t[3]), c.offsetUs, c.bestRttUs].map(String.init), Array(f[5...7]))
        }
    }

    func testRetryPolicy() throws {
        let failures: [String: ConnectFailure] = ["RECEIVER_NOT_RUNNING": .refused, "UNREACHABLE": .unreachable, "HANDSHAKE": .handshake,
                                                  "NEED_CONFIRM": .needConfirm, "BUSY": .busy, "FIRST_VISIT": .firstVisit,
                                                  "FIRST_BUSY": .firstBusy, "FIRST_SCAN": .firstScan]
        var p = RetryPolicy(0)
        for f in try lines("session", ["retry0", "retry"]) {
            if f[0] == "retry0" { p = RetryPolicy(Int64(f[1])!); continue }
            let now = Int64(f[2])!
            let got: String
            switch f[1] {
            case "ok": p.onConnected(); got = "0"
            case "lost": got = String(p.onLost(now))
            case "saw": got = String(p.sawConfirmationRequest())
            case "withdraw": got = String(p.withdrawConfirmationRequest())
            case "start": p.onAttemptStart(now); got = String(p.waitedMs(now))
            default: got = String(p.onFailure(now, try XCTUnwrap(failures[f[1]])) ?? -1)
            }
            XCTAssertEqual(got, f[3], "\(f)")
        }
    }

    func testMediaScheduler() throws {
        var s = MediaScheduler()
        for f in try lines("session", ["sched"]) {
            let audio = s.pickAudio(audioReady: f[2] == "true", videoReady: f[3] == "true", nowUs: Int64(f[1])!)
            if audio { s.onAudioTaken(Int(f[4])!) }
            XCTAssertEqual(String(audio), f[5], "\(f)")
        }
    }

    func testTips() throws {
        final class Link {}
        var c = CastTips(), tv = TvTipSender(), links: [String: Link] = [:], wasQuality: String?
        for f in try lines("session", ["tips0", "tips"]) {
            if f[0] == "tips0" { c = CastTips(); tv = TvTipSender(); links = [:]; wasQuality = f.dropFirst().first; continue }
            let now = Int64(f[1])!, n = { (i: Int) in Int64(f[i])! }, b = { (i: Int) in f[i] == "true" }
            let act = f[16]
            switch act {
            case "-": break
            case "net8": c.netChanged(now)
            case "net15": c.netChanged(now, mode: true)
            case _ where act.hasPrefix("black"): XCTAssertEqual("black\(c.dismissBlack())", act)
            default:
                // yesQ、yes720、noQ、no720 后面接返回值
                let yes = act.hasPrefix("yes"), rest = act.dropFirst(yes ? 3 : 2)
                let tip = rest.hasPrefix("Q") ? SlowTip.quality : .res720
                XCTAssertEqual("\(c.answerSlow(tip, accept: yes))", String(rest.dropFirst(tip == .quality ? 1 : 3)), "\(f)")
            }
            // 模式翻了的那行，按换模式重新算
            if let q = wasQuality, q != f[7] { c.netChanged(now, mode: true) }
            wasQuality = f[7]
            var i = CastTips.Input()
            i.steady = b(2); i.sound = b(3); i.selfFront = b(4); i.above720 = b(5); i.blackForMs = n(6); i.lowLatency = !b(7)
            if i.steady {
                i.net = .init(mode: b(7) ? .quality : .lowLatency, bitrate: Int(n(8)), maxBitrate: 8_000_000, sendBps: n(9), audio: true,
                              delayMs: n(10), rttMs: n(11), congested: b(12), congestionEvents: n(13), stalls: n(14))
            }
            let changed = c.tick(now, i), onTv = c.blackOnTv(now)
            let link = links[f[15]] ?? Link()
            links[f[15]] = link
            let code = tv.next(now, link: link, supported: n(15) % 3 != 2, want: i.blackForMs > 0 && onTv)
            let kind: String
            switch c.show {
            case .none: kind = "NONE"
            case .black: kind = "BLACK"
            case .slow(.quality): kind = "SLOW_QUALITY"
            case .slow(.res720): kind = "SLOW_720"
            }
            XCTAssertEqual([String(changed), kind, String(c.netSlow), String(onTv), code ?? "null"], Array(f[17...]), "\(f)")
        }
    }

    func testCongestionController() throws {
        final class Actions: CongestionController.Actions {
            var log = ""
            func setVideoBitrate(_ bps: Int) { log += "b\(bps)" }
            func requestKeyFrame() { log += "k" }
            func onEvent(_ msg: String) {}
        }
        var acts = Actions(), last = "", n = 0
        var c = CongestionController(actions: acts, mode: .quality, maxBitrate: 0, audioOn: true, initialSentBytes: 0, nowUs: 0)
        for f in try lines("congestion", ["cc0", "cc", "bps"]) {
            n += 1
            if f[0] == "bps" {
                XCTAssertEqual(String(CongestionController.defaultVideoBps(lowLatency: f[1] == "true", fps: Int(f[2])!, boxLong: Int(f[3])!, boxShort: Int(f[4])!)), f[5])
                continue
            }
            if f[0] == "cc0" {
                acts = Actions()
                last = ""
                c = CongestionController(actions: acts, mode: f[1] == "true" ? .quality : .lowLatency, maxBitrate: Int64(f[2])!, lowLatencyDefaultBps: Int(f[3])!,
                                         qualityDefaultBps: Int(f[4])!, audioOn: f[5] == "true", initialSentBytes: Int64(f[6])!, nowUs: Int64(f[7])!)
                continue
            }
            let o = f[1].split(separator: " ").map(String.init)
            let x = { (i: Int) in Int64(o[i])! }
            switch o[0] {
            case "V": XCTAssertEqual(String(c.shouldSendVideo(key: o[1] == "true", config: false, enqueueUs: x(2), nowUs: x(3))), o[4], "第 \(n) 行")
            case "A":
                let ok = c.shouldSendAudio(enqueueUs: x(1), nowUs: x(2))
                XCTAssertEqual(String(ok), o[3], "第 \(n) 行")
                if ok { c.onSent(1936, startUs: x(1)) }
            case "S": c.onSent(Int(x(1)), startUs: x(2))
            case "R": c.onReport(bytes: x(1), nowUs: x(2))
            case "T": c.tick(x(1))
            case "P": c.onRttSample(x(1))
            case "M": c.setMode(o[1] == "true" ? .quality : .lowLatency, nowUs: x(2))
            case "U": c.setAudioOn(o[1] == "true")
            case "C": c.setCaps(maxBitrate: x(1), lowLatencyDefaultBps: Int(x(2)), qualityDefaultBps: Int(x(3)), nowUs: x(4))
            case "K": c.expectKeyFrame()
            case "D": c.onLocalVideoDrop()
            case "d": c.onLocalAudioDrop()
            default: XCTFail("不认识 \(o)")
            }
            let s = c.snapshot()
            let state = "\(s.bitrate),\(s.congested),\(s.netDelayMs),\(s.rttMs),\(s.sentBytes),\(s.inflightBytes),\(s.droppedVideo),\(s.droppedAudio),\(s.congestionEvents),\(c.modeMaxBps)"
            if f[3] != "." { last = f[3] }
            XCTAssertEqual(state, last, "第 \(n) 行 \(f[1])")
            XCTAssertEqual(acts.log.isEmpty ? "-" : acts.log, f[2], "第 \(n) 行 \(f[1])")
            acts.log = ""
            if state != last { return }
        }
    }
}

/// 每次只给几个字节，模拟网络里的半包。
final class BytesSource: ByteSource {
    private var data: Data
    private let chunk: Int
    init(_ d: Data, chunk: Int = .max) { data = d; self.chunk = chunk }

    func read(into b: UnsafeMutableRawBufferPointer) throws -> Int {
        let n = min(chunk, b.count, data.count)
        data.copyBytes(to: b, count: n)
        data = Data(data.dropFirst(n))
        return n
    }
}
