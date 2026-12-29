@testable import MirrorKit
import XCTest

/// 路由器重启后电视的地址对调、被占：谁的记录都不能丢，也不能投错。
final class TvSwapTests: XCTestCase {
    private var dir: URL!
    private var s: TvStore!
    private let secret = "00112233445566778899aabbccddeeff"
    private let x = "192.0.2.11", y = "192.0.2.12", z = "192.0.2.13", w = "192.0.2.14"

    override func setUp() {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("swap-\(UUID().uuidString)")
        s = TvStore(directory: dir, secrets: NoSecrets(), signal: "test.\(UUID().uuidString)")
    }
    override func tearDown() { try? FileManager.default.removeItem(at: dir) }

    private func said(_ id: String?, _ host: String, _ name: String? = nil) -> FoundTv {
        FoundTv(name: name ?? id.map { "示例\($0)" } ?? "示例老电视", host: host, port: 27183, tvId: id)
    }
    private func record(_ id: String?, _ host: String) -> TvRecord {
        TvRecord(id: TvBook.recordId(tvId: id, host: host, port: 27183), tvId: id, name: id.map { "示例\($0)" } ?? "示例老电视", host: host, port: 27183)
    }
    /// 投过这台：有记录、有凭证、起了名字。
    private func used(_ id: String, _ host: String, pin: Bool = false) {
        var ack = KeyValues()
        for (k, v) in ["tvId": id, "trustV": "1", "trustKey": secret] { ack.put(k, v) }
        s.accepted(host: host, port: 27183, ack: ack, since: 0)
        s.remember(record(id, host), pin: pin)
        s.rename(record(id, host), to: "名字\(id)")
    }
    /// 编号 → 地址
    private var where_: [String: String] {
        Dictionary(s.records().map { ($0.tvId ?? "无", $0.host) }) { a, _ in XCTFail("同一编号两条"); return a }
    }
    /// 地址以外的都没变：顺序、界面用的身份、名字、上次投屏时间、凭证。
    private func assertKept(_ before: TvBook, line: UInt = #line) {
        let now = s.book()
        XCTAssertEqual(now.history.map(\.id), before.history.map(\.id), line: line)
        XCTAssertEqual(now.history.map(\.tvId), before.history.map(\.tvId), line: line)
        XCTAssertEqual(now.history.map(\.name), before.history.map(\.name), line: line)
        XCTAssertEqual(now.history.map(\.lastUsed), before.history.map(\.lastUsed), line: line)
        XCTAssertEqual(now.names, before.names, line: line)
        XCTAssertEqual(now.trust, before.trust, line: line)
    }

    func testPinnedAddressTakenByStranger() {
        for incremental in [false, true] {
            for reverse in [false, true] {
                used("aa01", x, pin: true)
                let before = s.book()
                var replies = [said("aa01", y), said("cc03", x)]
                if reverse { replies.reverse() }
                if incremental { for f in replies { s.applyFound([f], settled: false) } }
                s.applyFound(replies)
                XCTAssertEqual(where_, ["aa01": y])
                XCTAssertNil(s.book().pinned)
                assertKept(before)
                XCTAssertEqual(s.located(record("aa01", x)).host, y)
                _ = s.delete([.init(host: y, port: 27183, tvId: "aa01")])
            }
        }
    }

    func testDeletingOneSharedAddressKeepsUnassignedToken() {
        s.remember(record("aa01", x))
        s.remember(record("bb02", x))
        s.scanned(.init(hosts: [x], port: 27183, tvId: nil, name: nil, token: "ABCD2345"))
        let before = s.book()
        XCTAssertEqual(before.trust.first?.tvId, "")
        let undo = s.delete([.init(host: x, port: 27183, tvId: "aa01")])
        var hello = KeyValues()
        _ = s.sign(&hello, host: x, port: 27183, tvId: "bb02")
        XCTAssertTrue(hello.has("qrToken"))
        s.restore(undo)
        XCTAssertEqual(s.book().trust, before.trust)
        _ = s.delete(["aa01", "bb02"].map { .init(host: x, port: 27183, tvId: $0) })
        XCTAssertTrue(s.book().trust.isEmpty)
    }

    // MARK: 搜索

    func testTwoSwapInEitherOrder() {
        for order in [["aa01", "bb02"], ["bb02", "aa01"]] {
            setUp()
            used("aa01", y); used("bb02", x)
            let before = s.book(), now = ["aa01": x, "bb02": y]
            for id in order { s.applyFound([said(id, now[id]!)]) }
            XCTAssertEqual(where_, now)
            assertKept(before)
            tearDown()
        }
    }

    func testThreeRotateInAnyOrder() {
        let ids = ["aa01", "bb02", "cc03"], now = ["aa01": y, "bb02": z, "cc03": x]
        for a in ids { for b in ids where b != a { for c in ids where c != a && c != b {
            setUp()
            used("aa01", x); used("bb02", y); used("cc03", z)
            let before = s.book()
            for id in [a, b, c] { s.applyFound([said(id, now[id]!)]) }
            XCTAssertEqual(where_, now, "\(a)\(b)\(c)")
            assertKept(before)
            tearDown()
        } } }
    }

    /// 乙关着，甲占了它的地址；乙后来从新地址答了。
    func testOneTakesTheOthersAddress() {
        used("aa01", y); used("bb02", x)
        let before = s.book()
        s.applyFound([said("aa01", x)])
        XCTAssertEqual(where_, ["aa01": x, "bb02": x])
        assertKept(before)
        s.applyFound([said("aa01", x)])
        XCTAssertEqual(where_, ["aa01": x, "bb02": x], "再搜一次也一样")
        s.applyFound([said("bb02", z)])
        XCTAssertEqual(where_, ["aa01": x, "bb02": z])
        assertKept(before)
    }

    /// 没有编号的旧记录：同一地址算同一台，不变。
    func testRecordWithoutIdStillMerges() {
        s.remember(record(nil, x)); s.rename(record(nil, x), to: "老名字")
        used("aa01", y)
        s.applyFound([said("aa01", x)])
        XCTAssertEqual(where_, ["aa01": x])
        s.remember(record(nil, z)); s.rename(record(nil, z), to: "老名字")
        s.applyFound([said("bb02", z)])
        XCTAssertEqual(where_, ["aa01": x, "bb02": z])
        XCTAssertEqual(s.records().first { $0.tvId == "bb02" }?.customName, "老名字")
    }

    /// 没用过的一台占了旧地址，原来那台这一轮从新地址答了：先后不影响结果。
    func testNewTvTakesTheAddress() {
        for order in [["cc03", "bb02"], ["bb02", "cc03"]] {
            setUp()
            used("bb02", x)
            let before = s.book(), all = order.map { said($0, $0 == "bb02" ? z : x) }
            for f in all { s.applyFound([f], settled: false) }
            s.applyFound(all)
            XCTAssertEqual(where_, ["bb02": z])
            assertKept(before)
            s.remember(record("bb02", x))
            s.applyFound(all)
            XCTAssertEqual(where_, ["bb02": z], "一次给全也一样")
            tearDown()
        }
    }

    /// 那个地址上只有没见过的编号答：和以前一样，当成这台换了编号。地址上记着两台时认不准，都不改。
    func testUnknownIdAtTheAddress() {
        used("bb02", x)
        let id = s.records()[0].id
        s.applyFound([said("cc03", x)], settled: false)
        XCTAssertEqual(where_, ["bb02": x], "还没搜完，不急着改")
        s.applyFound([said("cc03", x)])
        XCTAssertEqual(where_, ["cc03": x])
        XCTAssertEqual(s.records()[0].id, id)
        used("aa01", x)
        let before = s.book()
        s.applyFound([said("dd04", x)])
        XCTAssertEqual(where_, ["cc03": x, "aa01": x])
        assertKept(before)
    }

    /// 手填的地址平时不跟着变；那里现在是另一台时照样换过去，两台都不再守着旧地址。
    func testTypedAddressSwapped() {
        for order in [["aa01", "bb02"], ["bb02", "aa01"]] {
            setUp()
            used("aa01", y); used("bb02", x, pin: true)
            let now = ["aa01": x, "bb02": y], all = order.map { said($0, now[$0]!) }
            for f in all { s.applyFound([f], settled: false) }
            s.applyFound(all)
            XCTAssertEqual(where_, now)
            s.applyFound([said("aa01", z)])
            XCTAssertEqual(where_, ["aa01": z, "bb02": y])
            tearDown()
        }
        // 另一台是投上时才知道在这个地址的
        setUp()
        used("aa01", y); used("bb02", x, pin: true)
        s.remember(record("aa01", x))
        s.applyFound([said("bb02", z)])
        XCTAssertEqual(where_, ["aa01": x, "bb02": z])
    }

    // MARK: 扫码、手填、投上

    func testRememberKeepsTheOther() {
        used("aa01", y); used("bb02", x)
        let before = s.book()
        s.remember(record("aa01", x))
        XCTAssertEqual(where_, ["aa01": x, "bb02": x])
        XCTAssertEqual(s.records().map(\.tvId), ["aa01", "bb02"])
        XCTAssertEqual(s.book().names, before.names)
        XCTAssertEqual(s.book().trust, before.trust)
        // 那个地址写着不止一台：没见过的认不准是哪台换了编号，另记一条
        s.remember(record("cc03", x), used: false)
        XCTAssertEqual(where_, ["aa01": x, "bb02": x, "cc03": x])
        XCTAssertEqual(Set(s.records().map(\.id)).count, 3)
        // 没报编号的：算最近用过的那台，别的留着
        s.remember(record("aa01", x))
        s.remember(record(nil, x))
        XCTAssertEqual(where_, ["aa01": x, "bb02": x, "cc03": x])
        XCTAssertEqual(s.records()[0].tvId, "aa01")
    }

    /// 投的就是这台，连上后报了没见过的编号：还是这一条。
    func testSameTvWithNewId() {
        used("bb02", x)
        var tv = s.records()[0]
        tv.tvId = "cc03"
        s.remember(tv)
        XCTAssertEqual(where_, ["cc03": x])
        XCTAssertEqual(s.records()[0].id, tv.id)
    }

    /// 码里写着编号、地址原来是另一台的：另一台的凭证不动。
    func testScannedCodeLeavesTheOthersTrust() {
        used("bb02", x)
        let before = s.book().trust[0]
        s.scanned(DiscoveryQr.Info(hosts: [x], port: 27183, tvId: "aa01", name: nil, token: "ABCD2345"))
        let t = s.book().trust
        XCTAssertEqual(t.map(\.tvId), ["aa01", "bb02"])
        XCTAssertEqual(t.last?.key, before.key)
        XCTAssertEqual(t.last?.token, "")
    }

    /// 同一个地址记着两台时，带的是要投的那台的凭证；只清听到的那台的「不在局域网」。
    func testSharedAddressUsesTheRightOne() {
        used("aa01", x); used("bb02", x)
        for id in ["aa01", "bb02"] {
            var kv = KeyValues()
            kv.put("id", s.phoneId)
            _ = s.sign(&kv, host: x, port: 27183, tvId: id)
            XCTAssertTrue(TrustProof.verify(TrustProof.read(kv), key: secret, tvId: id, phoneId: s.phoneId))
        }
        s.remember(record("aa01", x), offLan: true)
        s.remember(record("bb02", x), offLan: true)
        s.heardOnLan([said("aa01", x)])
        XCTAssertEqual(s.book().history.map(\.offLan), [true, nil])
    }

    /// 要投的那台没有凭证、它的地址写在另一台的凭证里：不带另一台的。扫了它的码，令牌归它，另一台的不动。
    func testNoProofOfAnotherTv() {
        used("aa01", x)
        s.applyFound([said("aa01", y)])
        s.remember(record("bb02", x), used: false)
        func hello(_ id: String?) -> KeyValues {
            var kv = KeyValues()
            kv.put("id", s.phoneId)
            _ = s.sign(&kv, host: x, port: 27183, tvId: id)
            return kv
        }
        for id in ["bb02", nil] { XCTAssertNil(hello(id).get("trustMac")) }
        let before = s.book().trust
        s.scanned(DiscoveryQr.Info(hosts: [x], port: 27183, tvId: nil, name: nil, token: "ABCD2345"))
        XCTAssertNil(hello("bb02").get("trustMac"))
        XCTAssertEqual(hello("bb02").get("qrToken"), "ABCD2345")
        XCTAssertNil(hello("aa01").get("qrToken"))
        XCTAssertEqual(s.book().trust.first { $0.tvId == "aa01" }?.key, before[0].key)
        // 接受以后令牌跟着它
        var ack = KeyValues()
        ack.put("tvId", "bb02")
        s.accepted(host: x, port: 27183, ack: ack, since: 0)
        XCTAssertEqual(s.book().trust.map(\.tvId), ["bb02", "aa01"])
        XCTAssertEqual(s.book().trust.map(\.token), ["ABCD2345", ""])
    }

    /// 两台写着同一个地址时，才把以前连上过的地址也拿出来问。
    func testVacatedAddresses() {
        used("aa01", y); used("bb02", x)
        used("cc03", z)
        // 甲以前还在别的地址上连上过；记录里没有的电视也留着凭证
        for (id, h) in [("aa01", w), ("aa01", y), ("ee05", "192.0.2.15")] {
            var ack = KeyValues()
            ack.put("tvId", id)
            s.accepted(host: h, port: 27183, ack: ack, since: 0)
        }
        XCTAssertEqual(s.book().vacated(), [], "平时不多问")
        s.applyFound([said("aa01", x)])
        XCTAssertEqual(Set(s.book().vacated()), [y, w], "甲原来的地址空出来了，多半归了乙")
        // 三台轮换、乙关着：空出来的是没有争议的那台原来的
        s.applyFound([said("cc03", y), said("aa01", x)])
        XCTAssertEqual(Set(s.book().vacated()), [z, w])
        s.applyFound([said("bb02", z)])
        XCTAssertEqual(s.book().vacated(), [], "都对上了，不再多问")
        // 主机名要解析，不问
        s.applyFound([said("bb02", x)])
        var ack = KeyValues()
        ack.put("tvId", "aa01")
        s.accepted(host: "tv.example", port: 27183, ack: ack, since: 0)
        XCTAssertEqual(Set(s.book().vacated()), [z, w])
    }

    /// 存盘的样子没变：几条同地址的记录存了再读，一样。
    func testSharedAddressRoundTrips() {
        used("aa01", x); used("bb02", x)
        XCTAssertEqual(TvStore(directory: dir, secrets: NoSecrets(), signal: "test").book(), s.book())
    }
}

/// 地址对调、被占时，名单上写什么、扫码认成谁。
@MainActor
final class TvSwapListTests: XCTestCase {
    private var dir: URL!
    private var home: FakeHome!
    private var store: TvStore!
    private var list: TvDirectory!
    private let code = "jingtou://tv?2:H192.0.2.5:TABCD2345"

    override func setUp() async throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("swaplist-\(UUID().uuidString)")
        home = FakeHome()
        home.set { $0.nets = [LanInterface(name: "en0", index: 1, ip: 0xC000_0202, prefix: 24)] }
        store = TvStore(directory: dir, secrets: NoSecrets(), signal: "test.\(UUID().uuidString)")
        list = TvDirectory(store: store, probe: home.probe)
    }
    override func tearDown() async throws { try? FileManager.default.removeItem(at: dir) }

    private func until(_ what: String, line: UInt = #line, _ ok: () -> Bool) async {
        for _ in 0..<300 where !ok() { try? await Task.sleep(nanoseconds: 10_000_000) }
        XCTAssertTrue(ok(), what, line: line)
    }
    private func search(line: UInt = #line) async {
        list.search()
        await until("搜完", line: line) { !list.searching }
    }
    private func used(_ id: String, _ host: String) {
        store.remember(TvRecord(id: id, tvId: id, name: "示例\(id)", host: host, port: 27183))
    }
    private var onlineById: [String: Bool?] { Dictionary(uniqueKeysWithValues: list.tvs.map { ($0.tvId ?? "无", $0.online) }) }

    /// tv-6 占了 tv-5 的旧地址、tv-5 关着：tv-5 写「没找到」，不能因为端口连得上就算它在；它后来开了又对得上。
    func testAnotherTvTookItsAddress() async {
        used("tv-6", "192.0.2.6"); used("tv-5", "192.0.2.5")
        let b = FoundTv(name: "示例甲", host: "192.0.2.5", port: 27183, tvId: "tv-6")
        home.set { $0.open = ["192.0.2.5"]; $0.answering = [b] }
        await search()
        XCTAssertEqual(onlineById, ["tv-5": false, "tv-6": true])
        XCTAssertEqual(list.tvs.map(\.host), ["192.0.2.5", "192.0.2.5"])
        // 又搜一轮，谁都还没答：端口分不出是谁，不连
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.hold = hold; $0.knocks = 0 }
        list.search()
        try? await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertEqual(onlineById["tv-5"], false)
        XCTAssertEqual(home.s.with { $0.knocks }, 0)
        home.set { $0.answering = [b, FoundTv(name: "示例乙", host: "192.0.2.7", port: 27183, tvId: "tv-5")]; $0.hold = nil }
        hold.signal()
        await until("搜完") { !list.searching }
        await search()
        XCTAssertEqual(onlineById, ["tv-5": true, "tv-6": true])
        XCTAssertEqual(store.records().map(\.host), ["192.0.2.7", "192.0.2.5"])
    }

    /// 应答在前、连端口在后：地址上已经是另一台，不连。
    func testNoKnockWhereAnotherAnswered() async {
        used("tv-5", "192.0.2.5")
        home.set {
            $0.open = ["192.0.2.5"]
            $0.answering = [FoundTv(name: "示例丙", host: "192.0.2.5", port: 27183, tvId: "tv-9"),
                            FoundTv(name: "示例乙", host: "192.0.2.7", port: 27183, tvId: "tv-5")]
        }
        await search()
        XCTAssertEqual(home.s.with { $0.knocks }, 0)
        XCTAssertEqual(onlineById, ["tv-5": true, "tv-9": true])
        XCTAssertEqual(store.records().map(\.host), ["192.0.2.7"], "没用过的那台先答，也不会占掉这条记录")

        // 原来那台没答、还没搜完：也不连
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.answering = [FoundTv(name: "示例丙", host: "192.0.2.7", port: 27183, tvId: "tv-9")]; $0.open = ["192.0.2.7"]; $0.holdAfter = hold }
        list.search()
        try? await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertEqual(home.s.with { $0.knocks }, 0)
        hold.signal()
        await until("搜完") { !list.searching }
    }

    /// 没用过的 tv-9 占了地址、记录跟着换成了它；原来的 tv-5 又出现时是另一行，点它选到的是它。
    func testReplacedTvComesBack() async {
        used("tv-5", "192.0.2.5")
        let c = FoundTv(name: "示例丙", host: "192.0.2.5", port: 27183, tvId: "tv-9")
        home.set { $0.answering = [c] }
        await search()
        XCTAssertEqual(store.records().map(\.tvId), ["tv-9"])
        home.set { $0.answering = [c, FoundTv(name: "示例乙", host: "192.0.2.7", port: 27183, tvId: "tv-5")] }
        await search()
        XCTAssertEqual(Set(list.tvs.map(\.id)).count, 2)
        list.selectedId = list.tvs.first { $0.tvId == "tv-5" }?.id
        XCTAssertEqual(list.tvs.first { $0.id == list.selectedId }?.tvId, "tv-5")
    }

    /// 两台写着同一个地址：空出来的地址单独问，手机和电视隔着路由器也找得回来。首页的定时询问不多问。
    func testAsksTheVacatedAddress() async {
        used("tv-6", "192.0.2.6"); used("tv-5", "192.0.2.5")
        var ack = KeyValues()
        ack.put("tvId", "tv-6")
        store.accepted(host: "192.0.2.6", port: 27183, ack: ack, since: 0)
        home.set { $0.answering = [FoundTv(name: "示例甲", host: "192.0.2.5", port: 27183, tvId: "tv-6")] }
        await search()
        await search()
        XCTAssertEqual(home.s.with { $0.asked.map(\.known) }, [["192.0.2.5", "192.0.2.6"], ["192.0.2.5", "192.0.2.5", "192.0.2.6"]])
        list.watchTvs(true, every: 0.05)
        await until("定时问") { self.home.s.with { !$0.nudged.isEmpty } }
        list.watchTvs(false)
        XCTAssertEqual(home.s.with { $0.nudged[0] }, ["192.0.2.5"])
        // 乙开了，拿到的正是那个地址
        home.set { $0.answering.append(FoundTv(name: "示例乙", host: "192.0.2.6", port: 27183, tvId: "tv-5")) }
        await search()
        XCTAssertEqual(onlineById, ["tv-5": true, "tv-6": true])
        await search()
        XCTAssertEqual(Set(home.s.with { $0.asked.last!.known }), ["192.0.2.5", "192.0.2.6"])
    }

    /// 冷启动扫码：先记到了 tv-5 上，问出来是 tv-6。tv-5 的凭证恢复成扫码以前的样子，原来有的一样不少。
    func testScanTakesBackTheToken() async throws {
        for old in [nil, "WXYZ2345", "ABCD2345"] {
            store = TvStore(directory: dir.appendingPathComponent(old ?? "无"), secrets: NoSecrets(), signal: "test.\(UUID().uuidString)")
            list = TvDirectory(store: store, probe: home.probe)
            used("tv-6", "192.0.2.6"); used("tv-5", "192.0.2.5")
            for (id, hosts) in [("tv-6", ["192.0.2.6"]), ("tv-5", (0..<5).map { "192.0.2.\(20 + $0)" } + ["192.0.2.5"])] {
                var ack = KeyValues()
                for (k, v) in ["tvId": id, "trustV": "1", "trustKey": "00112233445566778899aabbccddeeff"] { ack.put(k, v) }
                for h in hosts { store.accepted(host: h, port: 27183, ack: ack, since: 0) }
            }
            if let t = old { store.scanned(DiscoveryQr.Info(hosts: ["192.0.2.5"], port: 27183, tvId: "tv-5", name: nil, token: t)) }
            let before = store.book().trust.first { $0.tvId == "tv-5" }!
            XCTAssertEqual(before.addrs.count, 6)
            home.set { $0.answering = [FoundTv(name: "示例甲", host: "192.0.2.5", port: 27183, tvId: "tv-6")] }
            _ = try list.add(scanned: "jingtou://tv?2:H192.0.2.5+192.0.2.50:TABCD2345")
            XCTAssertEqual(store.book().trust.first { $0.tvId == "tv-5" }?.token, "ABCD2345", "还没问出来，先记在这台上")
            await until("认出来") { self.store.book().trust.first { $0.tvId == "tv-6" }?.token == "ABCD2345" }
            var want = before
            want.addrs.removeAll { $0 == "192.0.2.5:27183" } // 这个地址现在是 tv-6 的
            if old == "ABCD2345" { want.token = ""; want.tokenWallMs = 0; want.useToken = false }
            XCTAssertEqual(store.book().trust.first { $0.tvId == "tv-5" }, want)
            XCTAssertEqual(store.book().trust.first { $0.tvId == "tv-6" }?.addrs.prefix(2), ["192.0.2.5:27183", "192.0.2.50:27183"])
        }
    }

    /// 等着问清楚的时候又点了别的电视：不抢走选中，令牌照样还回去。
    func testScanAnswerAfterPickingAnother() async throws {
        used("tv-6", "192.0.2.6"); used("tv-5", "192.0.2.5"); used("tv-7", "192.0.2.7")
        var ack = KeyValues()
        ack.put("tvId", "tv-5")
        store.accepted(host: "192.0.2.5", port: 27183, ack: ack, since: 0)
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.answering = [FoundTv(name: "示例甲", host: "192.0.2.5", port: 27183, tvId: "tv-6")]; $0.nudgeHold = hold }
        _ = try list.add(scanned: code)
        list.selectedId = "tv-7"
        hold.signal()
        await until("还回去") { self.store.book().trust.first { $0.tvId == "tv-5" }?.token == "" }
        XCTAssertEqual(store.book().trust.first { $0.tvId == "tv-6" }?.token, "ABCD2345")
        XCTAssertEqual(list.selectedId, "tv-7")
    }

    /// 问出来是没见过的编号，还要再问一轮：这几秒里开始投，照样带着令牌。问完了再收回来、记给新的。
    func testTokenStaysWhileSettling() async throws {
        let old = DiscoveryQr.buildLegacy(hosts: ["192.0.2.5"], port: 27183, tvId: "tv-9", name: "示例丙", token: "ABCD2345")!
        for (way, trusted) in [(code, true), (code, false), (old, true), (old, false)] {
            let what = way + (trusted ? "，旧编号有凭证" : "")
            store = TvStore(directory: dir.appendingPathComponent(UUID().uuidString), secrets: NoSecrets(), signal: "test.\(UUID().uuidString)")
            list = TvDirectory(store: store, probe: home.probe)
            used("tv-5", "192.0.2.5")
            var ack = KeyValues()
            ack.put("tvId", "tv-5")
            if trusted { store.accepted(host: "192.0.2.5", port: 27183, ack: ack, since: 0) }
            let hold = DispatchSemaphore(value: 0), store = store!
            home.set { $0.answering = [FoundTv(name: "示例丙", host: "192.0.2.5", port: 27183, tvId: "tv-9")]; $0.asked = []; $0.holdAfter = hold }
            func token(_ tv: TvRecord) -> String? {
                var kv = KeyValues()
                _ = store.sign(&kv, host: tv.host, port: tv.port, tvId: tv.tvId)
                return kv.get("qrToken")
            }
            let tv = try list.add(scanned: way)
            await until("问到一半：" + what) { home.s.with { !$0.asked.isEmpty } }
            XCTAssertEqual(token(tv), "ABCD2345", what)
            hold.signal()
            await until("问完了：" + what) { store.records().map(\.tvId) == ["tv-9"] }
            XCTAssertEqual(token(store.records()[0]), "ABCD2345", what)
            XCTAssertFalse(store.book().trust.contains { $0.tvId == "tv-5" && !$0.token.isEmpty }, what)
        }
    }

    /// 投着时扫码：选中的已经改回正在投的 tv-7，正问着要不要换。问清楚是另一台，要说一声，框里好跟着换；选中的不动。
    func testTellsWhichOneWasScanned() async throws {
        for id in ["tv-6", "tv-9"] {
            store = TvStore(directory: dir.appendingPathComponent(id), secrets: NoSecrets(), signal: "test.\(UUID().uuidString)")
            list = TvDirectory(store: store, probe: home.probe)
            used("tv-6", "192.0.2.6"); used("tv-5", "192.0.2.5"); used("tv-7", "192.0.2.7")
            // tv-9 没见过：tv-5 从别处答了，才是另一台
            home.set {
                $0.answering = [FoundTv(name: "示例甲", host: "192.0.2.5", port: 27183, tvId: id),
                                FoundTv(name: "示例乙", host: "192.0.2.8", port: 27183, tvId: "tv-5")]
            }
            var told: [[TvRecord]] = []
            list.onScannedAnother = { told.append([$0, $1]) }
            let first = try list.add(scanned: code)
            XCTAssertEqual(first.tvId, "tv-5")
            list.selectedId = "tv-7"
            await until("说了：" + id) { !told.isEmpty }
            XCTAssertEqual(told.map { $0.map(\.id) }, [["tv-5", id]])
            // 点「切换」是按编号从名单里找的
            XCTAssertEqual(list.tvs.first { $0.id == told.last?.last?.id }?.host, "192.0.2.5", id)
            XCTAssertEqual(list.selectedId, "tv-7", id)
        }
        // 扫的就是记着的那台，或者那台只是换了编号：不说
        for id in ["tv-5", "tv-9"] {
            home.set { $0.answering = [FoundTv(name: "示例乙", host: "192.0.2.5", port: 27183, tvId: id)]; $0.nudged = [] }
            store = TvStore(directory: dir.appendingPathComponent("就是它" + id), secrets: NoSecrets(), signal: "test.\(UUID().uuidString)")
            list = TvDirectory(store: store, probe: home.probe)
            used("tv-5", "192.0.2.5")
            list.onScannedAnother = { _, _ in XCTFail("没有另一台：" + id) }
            _ = try list.add(scanned: code)
            await until("问了") { home.s.with { !$0.nudged.isEmpty } }
            try? await Task.sleep(nanoseconds: 100_000_000)
            XCTAssertEqual(store.records().map(\.tvId), [id])
        }
    }

    /// 现在的码只有地址：扫的是 tv-6，那个地址记的是 tv-5。问清楚是谁，tv-5 留着。
    func testScannedAddressBelongsToAnotherTv() async throws {
        used("tv-6", "192.0.2.6"); used("tv-5", "192.0.2.5")
        home.set { $0.answering = [FoundTv(name: "示例甲", host: "192.0.2.5", port: 27183, tvId: "tv-6")] }
        _ = try list.add(scanned: code)
        await until("认出来") { list.selectedId == "tv-6" }
        XCTAssertEqual(store.records().map(\.tvId), ["tv-6", "tv-5"])
        XCTAssertEqual(onlineById["tv-6"], true)
        XCTAssertNotEqual(onlineById["tv-5"], true)
        XCTAssertEqual(store.book().trust.first?.tvId, "tv-6")
        XCTAssertEqual(store.book().trust.first?.token, "ABCD2345")
        XCTAssertTrue(home.s.with { $0.asked.isEmpty }, "记着的，不用问整个网段")
    }

    /// 那个地址答的编号没见过。扫码（码里带不带编号都一样）、手填和搜索一条规矩：原来那台没从别处答，就是它换了编号，
    /// 还是那条记录；从别处答了，就是另一台，各是各的；那个地址写着不止一台的认不准，另记一条。
    func testUnknownIdWhenAdding() async throws {
        let new = FoundTv(name: "示例丙", host: "192.0.2.5", port: 27183, tvId: "tv-9")
        let old = DiscoveryQr.buildLegacy(hosts: ["192.0.2.5"], port: 27183, tvId: "tv-9", name: "示例丙", token: "ABCD2345")!
        let moved = [FoundTv(name: "示例乙", host: "192.0.2.7", port: 27183, tvId: "tv-5")]
        for way in [code, old, "手填"] {
            for (n, more) in [("重装过", []), ("开着、搬了家", moved), ("写着两台", [])].enumerated() {
                let what = way + more.0
                store = TvStore(directory: dir.appendingPathComponent(UUID().uuidString), secrets: NoSecrets(), signal: "test.\(UUID().uuidString)")
                list = TvDirectory(store: store, probe: home.probe)
                if n == 2 { used("tv-6", "192.0.2.5") }
                used("tv-5", "192.0.2.5")
                store.rename(store.records()[0], to: "我的")
                home.set { $0.answering = [new] + more.1; $0.asked = [] }
                if way == "手填" { _ = try await list.add(host: "192.0.2.5") } else {
                    let tv = try list.add(scanned: way)
                    var kv = KeyValues()
                    _ = store.sign(&kv, host: tv.host, port: tv.port, tvId: tv.tvId)
                    XCTAssertEqual(kv.get("qrToken"), "ABCD2345", "还没问清楚就开始投，也带着令牌：" + what)
                }
                await until("认出来：" + what) { list.tvs.first { $0.id == list.selectedId }?.tvId == "tv-9" }
                let r = store.records()
                switch n {
                case 0:
                    XCTAssertEqual(r.map(\.tvId), ["tv-9"], what)
                    XCTAssertEqual(r.first?.id, "tv-5", what)
                case 1:
                    XCTAssertEqual(r.map(\.tvId), ["tv-9", "tv-5"], what)
                    XCTAssertEqual(r.map(\.host), ["192.0.2.5", "192.0.2.7"], what)
                    XCTAssertEqual(r.last?.customName, "我的", what)
                default:
                    XCTAssertEqual(r.map(\.tvId), ["tv-9", "tv-5", "tv-6"], what)
                    XCTAssertFalse(home.s.with { $0.asked.contains { $0.sweep } }, what)
                }
                if way != "手填" { XCTAssertEqual(store.book().trust.first { $0.tvId == "tv-9" }?.token, "ABCD2345", what) }
                XCTAssertEqual(list.tvs.count, r.count, what)
            }
        }
        // 一个包都没发出去：说不准，不改旧的
        store = TvStore(directory: dir.appendingPathComponent("没网"), secrets: NoSecrets(), signal: "test.\(UUID().uuidString)")
        list = TvDirectory(store: store, probe: home.probe)
        used("tv-5", "192.0.2.5")
        home.set { $0.answering = []; $0.nothingSent = true }
        _ = try list.add(scanned: old)
        await until("加上了") { store.records().map(\.tvId) == ["tv-9", "tv-5"] }
    }
}
