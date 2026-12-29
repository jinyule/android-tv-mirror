@testable import MirrorKit
import XCTest

/// 安卓端单测里的固定向量和边界；随机输入的逐条对照在 GoldenTests。
final class ProtocolTests: XCTestCase {
    func testKeyValuesRemovesOnlyOneTrailingCR() {
        // 与 Java ProtocolPropTest 共用线格式。第二个 CR 是分隔符的一部分，第一个属于值。
        let wire = Data("a=旧\r\n=b\nb=值=2\r\r\nbad\na=新\rc\nempty=\r".utf8)
        let kv = KeyValues.decode(wire)
        XCTAssertEqual(kv.get("b"), "值=2\r")
        XCTAssertEqual(kv.encode(), Data("a=新\rc\nb=值=2\r\nempty=\n".utf8))
    }

    private func wire(_ type: UInt8, length: UInt32, _ body: Data = Data()) -> Data {
        var h = Data([type, 0, 0, 0])
        withUnsafeBytes(of: length.bigEndian) { h.append(contentsOf: $0) }
        return h + Data(count: 8) + body
    }

    func testHeaderIsBigEndian() {
        XCTAssertEqual(Message.encodeHeader(type: 0x11, flags: 3, length: 1, ptsUs: 0x0102030405060708),
                       [0x11, 3, 0, 0, 0, 0, 0, 1, 1, 2, 3, 4, 5, 6, 7, 8])
    }

    func testTrustVector() {
        let key = "00112233445566778899aabbccddeeff"
        XCTAssertEqual(TrustProof.mac(key: key, tvId: "tv-1", phoneId: "phone-1", ctr: 42),
                       "4aceaf329d2d0ec207546e1dab0f2ba80c7808771a89fedc907a506840e772a3")
        var h = KeyValues()
        h.put("id", "phone-1")
        TrustProof.putProof(&h, key: key, tvId: "tv-1", phoneId: "phone-1", ctr: 42)
        let p = TrustProof.read(h)
        XCTAssertTrue(TrustProof.verify(p, key: key, tvId: "tv-1", phoneId: "phone-1"))
        XCTAssertFalse(TrustProof.verify(p, key: key, tvId: "tv-2", phoneId: "phone-1"))
        XCTAssertFalse(TrustProof.verify(p, key: key, tvId: "tv-1", phoneId: "phone-2"))
        h.put("trustCtr", 43)
        XCTAssertFalse(TrustProof.verify(TrustProof.read(h), key: key, tvId: "tv-1", phoneId: "phone-1"))
    }

    func testRedactHidesSecrets() {
        var h = KeyValues()
        for (k, v) in [("name", "TV"), ("id", "phone-secret"), ("trustKey", "aabbsecret"), ("trustMac", "macsecret"), ("qrToken", "TOKsecret")] { h.put(k, v) }
        let s = TrustProof.redact(h)
        XCTAssertTrue(s.contains("TV"))
        XCTAssertFalse(s.contains("secret"), s)
    }

    func testReaderLimits() {
        for (type, limit) in [(MsgType.videoData, Proto.maxPayload), (MsgType.audioData, Proto.maxAudioPayload), (MsgType.stats, Proto.maxControlPayload), (0x66, Proto.maxControlPayload)] {
            XCTAssertThrowsError(try MessageReader(BytesSource(wire(type, length: UInt32(limit + 1)))).read()) {
                guard case WireError.malformed = $0 else { return XCTFail("\($0)") }
            }
            // 上限以内，但数据没来全
            XCTAssertThrowsError(try MessageReader(BytesSource(wire(type, length: UInt32(limit), Data(count: 10)))).read()) { XCTAssertEqual($0 as? WireError, .truncated) }
        }
        for n in [UInt32.max, 0x8000_0000] { XCTAssertThrowsError(try MessageReader(BytesSource(wire(MsgType.videoData, length: n))).read()) }
    }

    func testReaderEndAndPreamble() throws {
        XCTAssertNil(try MessageReader(BytesSource(Data())).read())
        XCTAssertThrowsError(try MessageReader(BytesSource(Data(count: 5))).read()) { XCTAssertEqual($0 as? WireError, .truncated) }
        XCTAssertThrowsError(try MessageReader(BytesSource(Data("MIRROR02".utf8))).readPreamble())
        let big = Data((0..<300_000).map { UInt8(truncatingIfNeeded: $0) })
        let r = MessageReader(BytesSource(Proto.preamble + wire(MsgType.videoData, length: 300_000, big), chunk: 9_999))
        try r.readPreamble()
        XCTAssertEqual(try r.read()?.payload, big)
        XCTAssertEqual(r.bytesRead, Int64(8 + 16 + 300_000))
    }

    func testDiscoveryDatagrams() {
        XCTAssertTrue(Discovery.isRequest(Discovery.buildRequest()))
        let r = Discovery.parseResponse(Discovery.buildResponse(name: "客厅", port: 27184, tvId: "tv-1"))
        XCTAssertEqual(r?.get("name"), "客厅")
        XCTAssertEqual(r?.getInt("port", 0), 27184)
        XCTAssertEqual(ProtocolFields.tvId(r), "tv-1")
        XCTAssertNil(Discovery.parseResponse(Discovery.buildRequest()))
        XCTAssertNil(Discovery.parseResponse(Data([1, 2, 3])))
    }

    func testTvTipAndLabel() {
        XCTAssertEqual(TvTip.code(TvTip.message(TvTip.black)), TvTip.black)
        for s in ["", "BLACK", "black ", "slow"] { XCTAssertEqual(TvTip.code(TvTip.message(s)), TvTip.none, s) }
        XCTAssertEqual(TvTip.code(Message(type: MsgType.tvTip, payload: Data([0xFF, 0xFE, 0, 61]))), TvTip.none)
        XCTAssertEqual(TvLabel.full(" 客厅电视 ", "7f3a41c8-0000-4000-8000-000000000001"), "客厅电视-7F3A")
        XCTAssertEqual(TvLabel.code("ab-1234567890"), "AB12")
        XCTAssertEqual(TvLabel.full(nil, nil), "")
    }

    func testQrNeverCrashesOnHugeInput() {
        XCTAssertNil(DiscoveryQr.parse("jingtou://tv?v=1&h=1.2.3.4&p=5&n=" + String(repeating: "a", count: 100_000)))
        XCTAssertNil(DiscoveryQr.build(hosts: ["::1", "0.0.0.0"], port: 27183, token: "ABCD2345"))
        XCTAssertTrue(DiscoveryQr.isValidToken(DiscoveryQr.newToken()))
    }

    // MARK: 发现

    func testSweepTargets() {
        let ip = IPv4.value("192.0.2.77")!
        let small = DeviceDiscovery.targets(ip: ip, prefix: 24)
        XCTAssertEqual(small.count, 253)
        XCTAssertFalse(small.contains(ip))
        XCTAssertEqual(Set([small.min()!, small.max()!].map(IPv4.text)), ["192.0.2.1", "192.0.2.254"])
        XCTAssertEqual(DeviceDiscovery.targets(ip: ip, prefix: 28).count, 13)
        // /16 只问附近 1024 个，自己这一段排最前
        let big = DeviceDiscovery.targets(ip: ip, prefix: 16)
        XCTAssertEqual(big.count, 1024)
        XCTAssertEqual(Set(big).count, 1024)
        XCTAssertTrue(big.prefix(255).allSatisfy { $0 >> 8 == ip >> 8 })
        XCTAssertTrue(big.allSatisfy { abs(Int($0 >> 8) - Int(ip >> 8)) <= 3 })
        let edge = DeviceDiscovery.targets(ip: IPv4.value("10.0.0.5")!, prefix: 8)
        XCTAssertEqual(edge.count, 1024)
        XCTAssertEqual(DeviceDiscovery.targets(ip: ip, prefix: 32), [])
        XCTAssertEqual(DeviceDiscovery.targets(ip: 5, prefix: 0).count, 1024)
    }

    /// 本机开几个假应答，走真的 UDP。
    func testSearchOverLoopback() throws {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        defer { close(fd) }
        var a = sockaddr_in()
        a.sin_family = sa_family_t(AF_INET)
        a.sin_addr.s_addr = inet_addr("127.0.0.1")
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        withUnsafeMutablePointer(to: &a) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { p in
                XCTAssertEqual(Darwin.bind(fd, p, len), 0)
                getsockname(fd, p, &len)
            }
        }
        let port = Int(in_port_t(bigEndian: a.sin_port))
        Thread {
            var buf = [UInt8](repeating: 0, count: 1500), from = sockaddr(), n = socklen_t(MemoryLayout<sockaddr>.size)
            while case let got = recvfrom(fd, &buf, 1500, 0, &from, &n), got > 0 {
                guard Discovery.isRequest(Data(buf[0..<got])) else { continue }
                for d in [Data([9, 9]), Discovery.buildResponse(name: "镜投-客厅", port: 27200, tvId: "tv-1"), Discovery.buildResponse(name: "客厅", port: 27200, tvId: "tv-1")] {
                    _ = d.withUnsafeBytes { sendto(fd, $0.baseAddress, d.count, 0, &from, n) }
                }
            }
        }.start()
        let out = DeviceDiscovery.search(known: ["127.0.0.1"], interfaces: [], sweep: false, timeoutMs: 1500, port: port, enough: { _ in true })
        XCTAssertEqual(out.found, [FoundTv(name: "客厅", host: "127.0.0.1", port: 27200, tvId: "tv-1")])
        XCTAssertFalse(out.nothingSent)
    }

    func testAudioWaitSpeaksOnlyWhenLate() {
        var w = AudioWait()
        w.add(waitUs: 100_000, writeUs: 50_000)
        XCTAssertNil(w.take(netDelayMs: 9), "刚好 150 毫秒不算")
        w.add(waitUs: 160_000, writeUs: 1_000)
        w.add(waitUs: 20_000, writeUs: 40_000)
        XCTAssertEqual(w.take(netDelayMs: 210), "近 1 秒声音在本机最多排队 160ms、写出 40ms（网络积压 210ms）")
        XCTAssertNil(w.take(netDelayMs: 0), "取过就清零")
    }
}
