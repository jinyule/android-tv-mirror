@testable import MirrorKit
import XCTest

final class StoreTests: XCTestCase {
    private let key = "00112233445566778899aabbccddeeff"
    private var dir: URL!

    override func setUp() { dir = FileManager.default.temporaryDirectory.appendingPathComponent("store-\(UUID().uuidString)") }
    override func tearDown() { try? FileManager.default.removeItem(at: dir) }

    private final class MemorySecrets: SecretStore, @unchecked Sendable {
        let s = Locked([String: String]())
        func get(_ a: String) -> String? { s.with { $0[a] } }
        func set(_ a: String, _ v: String) -> Bool { s.with { $0[a] = v }; return true }
        func remove(_ a: String) { s.with { $0[a] = nil } }
    }

    private func store(_ secrets: SecretStore = NoSecrets()) -> TvStore { TvStore(directory: dir, secrets: secrets, signal: "test.\(UUID().uuidString)") }
    private func tv(_ host: String, _ id: String? = nil, _ name: String? = nil, port: Int = 27183) -> TvRecord {
        TvRecord(id: TvBook.recordId(tvId: id, host: host, port: port), tvId: id, name: name ?? host, host: host, port: port)
    }
    private func ack(_ pairs: [String: String]) -> KeyValues {
        var kv = KeyValues()
        for (k, v) in pairs { kv.put(k, v) }
        return kv
    }
    private func signed(_ s: TvStore, _ host: String) -> KeyValues {
        var kv = ack(["id": s.phoneId])
        _ = s.sign(&kv, host: host, port: 27183)
        return kv
    }

    // MARK: 历史

    func testRememberDedupesAndCaps() {
        let s = store()
        for i in 1...10 { s.remember(tv("10.0.0.\(i)")) }
        XCTAssertEqual(s.records().map(\.host), (3...10).reversed().map { "10.0.0.\($0)" })
        s.remember(tv("10.0.0.5", "tv-5", "镜投-卧室"))
        XCTAssertEqual(s.records().first?.name, "卧室")
        XCTAssertEqual(s.records().count, 8)
        // 名字为空时沿用旧名字；换了地址的同一台并成一条，id 不变
        let id = s.records()[0].id
        s.remember(tv("10.0.0.99", "tv-5"))
        XCTAssertEqual(s.records()[0].name, "卧室")
        XCTAssertEqual(s.records()[0].host, "10.0.0.99")
        XCTAssertEqual(s.records()[0].id, id)
        XCTAssertEqual(s.records().count, 8)
    }

    func testDiscoveryFollowsAddressExceptPinned() {
        let s = store()
        s.remember(tv("10.0.0.5", "tv-5", "客厅"))
        s.remember(tv("10.0.0.6"), pin: true)
        s.applyFound([FoundTv(name: "客厅大屏", host: "10.0.0.50", port: 27184, tvId: "tv-5"),
                      FoundTv(name: "卧室", host: "10.0.0.6", port: 27183, tvId: "tv-6")])
        XCTAssertEqual(s.records().map(\.host), ["10.0.0.6", "10.0.0.50"])
        XCTAssertEqual(s.records()[1].port, 27184)
        XCTAssertEqual(s.records()[1].name, "客厅大屏")
        XCTAssertEqual(s.records()[0].tvId, "tv-6")
        // 手填的地址不跟着变
        s.applyFound([FoundTv(name: "卧室", host: "10.0.0.66", port: 27183, tvId: "tv-6")])
        XCTAssertEqual(s.records()[0].host, "10.0.0.6")
        // 没用过的不会自己进记录
        s.applyFound([FoundTv(name: "新的", host: "10.0.0.7", port: 27183, tvId: "tv-7")])
        XCTAssertEqual(s.records().count, 2)
    }

    /// 电视上改了名：搜到、连上都跟着变；用户自己起的名字不动，恢复原名时看到的是新名字。
    func testRenamedOnTheTv() {
        let s = store()
        s.remember(tv("10.0.0.5", "aa05-1", "示例电视"))
        s.remember(tv("10.0.0.6", "bb06-1", "示例电视"))
        s.rename(s.records().first { $0.tvId == "aa05-1" }!, to: "客厅")
        func names(_ id: String) -> [String] { s.records().filter { $0.tvId == id }.flatMap { [$0.showName, $0.originalName] } }
        s.applyFound([FoundTv(name: "示例新名", host: "10.0.0.5", port: 27183, tvId: "aa05-1"),
                      FoundTv(name: "示例新名", host: "10.0.0.6", port: 27183, tvId: "bb06-1")])
        XCTAssertEqual(names("aa05-1"), ["客厅", "示例新名-AA05"])
        XCTAssertEqual(names("bb06-1"), ["示例新名-BB06", "示例新名-BB06"])
        s.remember(tv("10.0.0.5", "aa05-1", "示例又改"))
        s.remember(tv("10.0.0.6", "bb06-1", "示例又改"))
        XCTAssertEqual(names("aa05-1"), ["客厅", "示例又改-AA05"])
        XCTAssertEqual(names("bb06-1"), ["示例又改-BB06", "示例又改-BB06"])
        s.rename(s.records().first { $0.tvId == "aa05-1" }!, to: "")
        XCTAssertEqual(names("aa05-1"), ["示例又改-AA05", "示例又改-AA05"])
    }

    /// 老记录没有编号，电视升级后带了编号、端口也变了：起的名字跟过去；已经按编号起过的不被旧的盖掉。
    func testCustomNameSurvivesUpgradeWithNewPort() {
        let s = store()
        s.remember(TvRecord(id: "a", name: "示例电视", host: "10.0.0.5", port: 27190))
        s.rename(s.records()[0], to: "客厅")
        s.applyFound([FoundTv(name: "示例电视", host: "10.0.0.5", port: 27183, tvId: "aa05-1")])
        XCTAssertEqual(s.records().map(\.port), [27183])
        XCTAssertEqual(s.records()[0].showName, "客厅")
        s.applyFound([FoundTv(name: "示例电视", host: "10.0.0.9", port: 27183, tvId: "aa05-1")])
        XCTAssertEqual(s.records()[0].showName, "客厅")

        // 同一个地址后来是另一台：不沿用
        s.applyFound([FoundTv(name: "别的", host: "10.0.0.9", port: 27183, tvId: "bb06-1")])
        XCTAssertNotEqual(s.records().first { $0.tvId == "bb06-1" }?.showName, "客厅")
    }

    func testCustomNamesFollowTheTv() {
        let s = store()
        s.remember(tv("10.0.0.5", nil, "电视"))
        s.rename(s.records()[0], to: "  客厅 \n 大  屏 ")
        XCTAssertEqual(s.records()[0].customName, "客厅 大 屏")
        // 后来知道了 tvId，又换了地址
        s.applyFound([FoundTv(name: "电视", host: "10.0.0.5", port: 27183, tvId: "tv-5")])
        s.applyFound([FoundTv(name: "电视", host: "10.0.0.8", port: 27183, tvId: "tv-5")])
        XCTAssertEqual(s.records()[0].customName, "客厅 大 屏")
        s.rename(s.records()[0], to: "一二三四五六七八九十十一十二")
        XCTAssertEqual(s.records()[0].customName, "一二三四五六七八九十十一")
        s.rename(s.records()[0], to: " ")
        XCTAssertNil(s.records()[0].customName)
    }

    // MARK: 信任

    func testScanTokenUntilTrusted() {
        let s = store()
        s.scanned(DiscoveryQr.parse("jingtou://tv?2:H10.0.0.5+10.1.0.5:TABCD2345")!)
        XCTAssertEqual(signed(s, "10.1.0.5").get("qrToken"), "ABCD2345")
        XCTAssertNil(signed(s, "10.0.0.9").get("qrToken"))
        XCTAssertNil(signed(s, "10.0.0.5").get("trustMac"))
        s.accepted(host: "10.0.0.5", port: 27183, ack: ack(["tvId": "tv-5", "trustV": "1", "trustKey": key]), since: 0)
        let h = signed(s, "10.0.0.5")
        XCTAssertNil(h.get("qrToken"))
        XCTAssertTrue(TrustProof.verify(TrustProof.read(h), key: key, tvId: "tv-5", phoneId: s.phoneId))
        XCTAssertEqual(s.book().trust[0].token, "", "用完就清")
        // 电视说不认识：密钥不丢；重新扫码后令牌又带上
        s.rejected(host: "10.0.0.5", port: 27183, tvId: "tv-5", firstVisit: true, since: 0)
        XCTAssertNil(signed(s, "10.0.0.5").get("qrToken"))
        XCTAssertNotNil(signed(s, "10.0.0.5").get("trustMac"))
        s.scanned(DiscoveryQr.parse("jingtou://tv?2:H10.0.0.5:TABCD2346")!)
        let again = signed(s, "10.0.0.5")
        XCTAssertEqual(again.get("qrToken"), "ABCD2346")
        XCTAssertNotNil(again.get("trustMac"))
    }

    /// 老电视不认识信任字段：令牌留到过期。
    func testTokenKeptForOldTv() {
        let s = store()
        s.scanned(DiscoveryQr.parse("jingtou://tv?2:H10.0.0.5:TABCD2345")!)
        s.accepted(host: "10.0.0.5", port: 27183, ack: ack(["tvId": "tv-5"]), since: 0)
        XCTAssertEqual(signed(s, "10.0.0.5").get("qrToken"), "ABCD2345")
    }

    func testTokenExpiresAfterADay() {
        var b = TvBook()
        b.scanned(hosts: ["10.0.0.5"], port: 27183, tvId: nil, token: "ABCD2345", wallMs: 1000)
        for (now, has) in [(1000 + TvBook.tokenKeepMs, true), (1001 + TvBook.tokenKeepMs, false), (999, false)] {
            var kv = KeyValues()
            b.sign(&kv, host: "10.0.0.5", port: 27183, wallMs: now) { _ in nil }
            XCTAssertEqual(kv.has("qrToken"), has)
        }
    }

    /// 地址换给另一台电视后，不能拿旧电视的凭据去签。
    func testAddressChangesOwner() {
        let s = store()
        s.accepted(host: "10.0.0.5", port: 27183, ack: ack(["tvId": "tv-a", "trustV": "1", "trustKey": key]), since: 0)
        s.rejected(host: "10.0.0.5", port: 27183, tvId: "tv-b", firstVisit: true, since: 0)
        XCTAssertNil(signed(s, "10.0.0.5").get("trustMac"))
        s.remember(tv("10.0.0.77", "tv-a"))
        XCTAssertNotNil(signed(s, "10.0.0.77").get("trustMac"))
    }

    /// App 和扩展是两个进程：各开一个 store 同时签，计数不能撞、只能涨。
    func testCounterIsUniqueAcrossStores() {
        store().accepted(host: "10.0.0.5", port: 27183, ack: ack(["tvId": "tv-5", "trustV": "1", "trustKey": key]), since: 0)
        let stores = [store(), store(), store(), store()]
        let all = Locked([Int64]())
        DispatchQueue.concurrentPerform(iterations: 200) { i in
            let c = TrustProof.read(signed(stores[i % 4], "10.0.0.5")).ctr
            all.with { $0.append(c) }
        }
        XCTAssertEqual(Set(all.with { $0 }).count, 200)
        // 系统时间往回拨也不倒退
        var b = store().book()
        let top = b.trust[0].ctr
        var kv = KeyValues()
        b.sign(&kv, host: "10.0.0.5", port: 27183, wallMs: 5) { $0.key }
        XCTAssertEqual(b.trust[0].ctr, top + 1)
    }

    // MARK: 删除和撤销

    func testDeleteForgetsEverythingAndUndoRestores() {
        let secrets = MemorySecrets(), s = store(secrets)
        s.remember(tv("10.0.0.4", "tv-4", "A"))
        s.remember(tv("10.0.0.5", "tv-5", "B"))
        s.remember(tv("10.0.0.6", "tv-6", "C"))
        s.rename(s.records()[1], to: "我的")
        s.accepted(host: "10.0.0.5", port: 27183, ack: ack(["tvId": "tv-5", "trustV": "1", "trustKey": key]), since: 0)
        XCTAssertEqual(secrets.get("tv-5"), key)
        XCTAssertNil(s.book().trust[0].key, "密钥只该在钥匙串里")
        let before = s.records()
        let u = s.delete([.init(host: "10.0.0.5", port: 27183, tvId: "tv-5")])
        XCTAssertEqual(s.records().map(\.host), ["10.0.0.6", "10.0.0.4"])
        XCTAssertNil(secrets.get("tv-5"))
        XCTAssertTrue(s.book().names.isEmpty && s.book().trust.isEmpty)
        XCTAssertNil(signed(s, "10.0.0.5").get("trustMac"))
        s.restore(u)
        XCTAssertEqual(s.records(), before)
        XCTAssertEqual(secrets.get("tv-5"), key)
        XCTAssertNil(s.book().trust[0].key)
        XCTAssertNotNil(signed(s, "10.0.0.5").get("trustMac"))
    }

    /// 连接开始以后才删的：晚到的结果不能把它写回来；删掉以后新开始的连接可以。
    func testLateResultsDoNotResurrect() {
        let s = store()
        s.remember(tv("10.0.0.5", "tv-5"))
        var kv = KeyValues()
        let since = s.sign(&kv, host: "10.0.0.5", port: 27183)
        _ = s.delete([.init(host: "10.0.0.5", port: 27183, tvId: "tv-5")])
        s.accepted(host: "10.0.0.5", port: 27183, ack: ack(["tvId": "tv-5", "trustKey": key]), since: since)
        s.remember(tv("10.0.0.5", "tv-5"), since: since)
        XCTAssertTrue(s.records().isEmpty && s.book().trust.isEmpty)
        s.remember(tv("10.0.0.5", "tv-5"), since: s.sign(&kv, host: "10.0.0.5", port: 27183))
        XCTAssertEqual(s.records().count, 1)
    }

    func testDamagedFileStartsOver() throws {
        let s = store()
        s.remember(tv("10.0.0.5"))
        let f = dir.appendingPathComponent("tvs.json")
        // 某一项的格式不对，别的照样留着
        var o = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: f)) as? [String: Any])
        o["trust"] = "坏的"
        try JSONSerialization.data(withJSONObject: o).write(to: f)
        XCTAssertEqual(s.records().count, 1)
        // 整个文件坏了：正开着的这边接着用读到过的，手机标识不变；坏文件改名留底
        let id = s.phoneId, bad = Data("不是 JSON".utf8)
        try bad.write(to: f)
        XCTAssertEqual(s.phoneId, id)
        XCTAssertEqual(s.records().count, 1)
        XCTAssertEqual(store().phoneId, id, "已经重新写好")
        XCTAssertEqual(try damaged().map { try Data(contentsOf: $0) }, [bad])
        // 刚启动就碰上坏文件：只能从头来，但坏文件还在
        try bad.write(to: f)
        let fresh = store()
        XCTAssertTrue(fresh.records().isEmpty)
        XCTAssertNotNil(UUID(uuidString: fresh.phoneId))
        XCTAssertEqual(fresh.phoneId, store().phoneId)
        XCTAssertEqual(try damaged().count, 2)
    }

    private func damaged() throws -> [URL] {
        try FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil).filter { $0.lastPathComponent.hasPrefix("tvs.damaged-") }
    }

    /// 只是这会儿读不了（开机后还没解锁过）：不改名、不覆盖，读得了以后原样还在。
    func testUnreadableFileIsLeftAlone() throws {
        let s = store()
        s.remember(tv("10.0.0.5"))
        let id = s.phoneId, f = dir.appendingPathComponent("tvs.json")
        try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: f.path)
        let other = store()
        XCTAssertEqual(other.phoneId, other.phoneId)
        other.remember(tv("10.0.0.6"))
        XCTAssertEqual(s.phoneId, id)
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: f.path)
        XCTAssertEqual(other.phoneId, id)
        XCTAssertEqual(other.records().map(\.host), ["10.0.0.5"])
        XCTAssertEqual(try damaged().count, 0)
    }

    /// 另一边拿着锁被挂起：等一会儿就不等了，会话不能卡死。
    func testStuckLockDoesNotBlock() {
        let s = store()
        let id = s.phoneId
        let fd = open(dir.appendingPathComponent("tvs.lock").path, O_RDWR)
        XCTAssertEqual(flock(fd, LOCK_EX), 0)
        let t = Proto.nowMs()
        s.remember(tv("10.0.0.5"))
        let took = Proto.nowMs() - t
        XCTAssertGreaterThanOrEqual(took, TvStore.lockWaitMs)
        XCTAssertLessThan(took, TvStore.lockWaitMs + 1000)
        close(fd)
        XCTAssertEqual(store().records().count, 1)
        XCTAssertEqual(store().phoneId, id)
    }

    func testNotInBackup() throws {
        store().remember(tv("10.0.0.5"))
        let v = try URL(fileURLWithPath: dir.path).resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(v.isExcludedFromBackup, true)
    }

    // MARK: 名单

    func testMergeFoundIntoHistory() {
        var b = TvBook()
        b.remember(name: "老电视", host: "10.0.0.3", port: 5000, tvId: nil)
        b.remember(name: "B", host: "10.0.0.5", port: 27183, tvId: "tv-5")
        b.remember(name: "A", host: "10.0.0.4", port: 27183, tvId: "tv-4")
        let found = [FoundTv(name: "B", host: "10.0.0.50", port: 27183, tvId: "tv-5"), FoundTv(name: "老电视", host: "10.0.0.3", port: 27183, tvId: nil),
                     FoundTv(name: nil, host: "10.0.0.9", port: 8000, tvId: nil)]
        let list = TvDirectory.merge(b, found, searched: true)
        XCTAssertEqual(list.map(\.name), ["A", "B", "老电视", "10.0.0.9:8000"])
        XCTAssertEqual(list.map(\.online), [false, true, true, true])
        XCTAssertEqual(TvDirectory.merge(b, [], searched: false).map(\.online), [nil, nil, nil])
    }

    @MainActor
    func testDirectory() async throws {
        // 本机可能正开着别的模拟接收端，会替假地址答搜索包
        var probe = TvProbe()
        probe.ask = { _, _, _, _, _ in DeviceDiscovery.Outcome(found: [], nothingSent: false) }
        probe.nets = { [.loopback] }
        let s = store(), d = TvDirectory(store: s, probe: probe)
        var changes = 0
        d.onChange = { changes += 1 }
        XCTAssertNil(d.selectedId)
        s.remember(tv("127.0.0.1", "tv-0", "上次用的", port: 9))
        let scanned = try d.add(scanned: "https://jinyule.github.io/android-tv-mirror/tv/#2:H192.0.2.7:TABCD2345")
        XCTAssertEqual(d.selectedId, scanned.id)
        XCTAssertEqual(d.tvs.map(\.host), ["192.0.2.7", "127.0.0.1"])
        XCTAssertNil(scanned.lastUsed)
        XCTAssertGreaterThan(changes, 0)
        for (text, why) in [("https://example.com", TvDirectory.AddFailure.notTvCode), ("jingtou://tv?3:H1.2.3.4", .unsupportedCode),
                            ("WIFI:T:ADB;S:x;P:123456;;", .adbPairingCode)] {
            XCTAssertThrowsError(try d.add(scanned: text)) { XCTAssertEqual($0 as? TvDirectory.AddFailure, why) }
        }
        let fake = FakeTv()
        defer { fake.close() }
        let typed = try await d.add(host: "127.0.0.1", port: fake.port)
        XCTAssertEqual(typed.port, fake.port)
        XCTAssertEqual(d.selectedId, typed.id)
        do { _ = try await d.add(host: "127.0.0.1", port: 1); XCTFail("不该加上") } catch { XCTAssertEqual(error as? TvDirectory.AddFailure, .notFound) }
        do { _ = try await d.add(host: "1.2.3", port: 1); XCTFail("不该加上") } catch { XCTAssertEqual(error as? AddressParser.Failure, .parts(3)) }
        d.rename(scanned.id, to: "客厅")
        XCTAssertEqual(d.tvs.first { $0.id == scanned.id }?.customName, "客厅")
        d.remove([scanned.id, typed.id])
        XCTAssertEqual(d.tvs.map(\.name), ["上次用的"])
        XCTAssertEqual(d.selectedId, d.tvs[0].id)
        d.undoRemove()
        XCTAssertEqual(d.tvs.count, 3)
        XCTAssertEqual(d.tvs.first { $0.id == scanned.id }?.customName, "客厅")
    }
}
