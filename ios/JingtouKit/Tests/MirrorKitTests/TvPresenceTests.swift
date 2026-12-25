@testable import MirrorKit
import XCTest

extension LanInterface {
    /// 本机回环，连本机的假电视用。
    static let loopback = LanInterface(name: "lo0", index: if_nametoindex("lo0"), ip: 0x7F00_0001, prefix: 8)
}

/// 假的家里网络。
final class FakeHome: @unchecked Sendable {
    struct State {
        /// 答搜索包的电视
        var answering: [FoundTv] = []
        /// 端口连得上的地址
        var open: Set<String> = []
        /// 只有默认网络（VPN、代理）连得上的地址
        var openByDefault: Set<String> = []
        var nets = [LanInterface(name: "en0", index: 1, ip: 0x0A00_0002, prefix: 24)]
        var asked: [(known: [String], sweep: Bool)] = []
        var knocks = 0
        /// 轻轻问过的地址，一次一行
        var nudged: [[String]] = []
        /// 只给定时询问的答复
        var nudgeAnswers: [FoundTv] = []
        /// 接下来几轮各答什么，用完了才轮到 `nudgeAnswers`
        var nudgeScript: [[FoundTv]] = []
        /// `nudgeAnswers` 里不是从问的地址答的也算进来
        var nudgeAll = false
        /// 轻轻问时包发不出去：没给权限、断网
        var nudgeRefused = false
        /// 放行以前，连端口不返回
        var knockHold: DispatchSemaphore?
        /// 连过端口的地址
        var knocked: [String] = []
        /// 放行以前，轻轻问了不返回；前 `nudgeFree` 次不拦
        var nudgeHold: DispatchSemaphore?
        var nudgeFree = 0
        var nowMs: Int64 = 1_000_000
        /// 放行以前，问了不返回
        var hold: DispatchSemaphore?
        /// 放行以前，都答了也不算搜完
        var holdAfter: DispatchSemaphore?
        var nothingSent = false
    }
    let s = Locked(State())
    var probe: TvProbe {
        var p = TvProbe()
        p.nets = { self.s.with { $0.nets } }
        p.clock = { self.s.with { $0.nowMs } }
        p.ask = { known, _, sweep, _, heard in
            let (list, hold) = self.s.with { s -> ([FoundTv], DispatchSemaphore?) in
                s.asked.append((known, sweep))
                return (s.answering.filter { sweep || known.contains($0.host) }, s.hold)
            }
            hold?.wait()
            list.forEach(heard)
            self.s.with { $0.holdAfter }?.wait()
            return DeviceDiscovery.Outcome(found: list, nothingSent: self.s.with { $0.nothingSent })
        }
        p.nudge = { hosts, _, _ in
            let (list, hold) = self.s.with { s -> ([FoundTv]?, DispatchSemaphore?) in
                s.nudged.append(hosts)
                let hold = s.nudged.count > s.nudgeFree ? s.nudgeHold : nil
                if s.nudgeRefused { return (nil, hold) }
                let says = s.nudgeScript.isEmpty ? s.answering + s.nudgeAnswers : s.nudgeScript.removeFirst()
                return (says.filter { s.nudgeAll || hosts.contains($0.host) }, hold)
            }
            hold?.wait()
            return list
        }
        p.knockAfterMs = 20
        p.connects = { host, _, nets, _ in
            self.s.with { $0.knocks += 1; $0.knocked.append(host); return $0.knockHold }?.wait()
            return self.s.with { nets == nil ? $0.openByDefault.contains(host) : $0.open.contains(host) }
        }
        return p
    }
    func set(_ f: (inout State) -> Void) { s.with { f(&$0) } }
}

/// 名单上的「在线」「没找到」什么时候变。
@MainActor
final class TvPresenceTests: XCTestCase {
    private var dir: URL!
    private var home: FakeHome!
    private var store: TvStore!
    private var list: TvDirectory!
    private let tv = FoundTv(name: "客厅", host: "10.0.0.5", port: 27183, tvId: "tv-5")
    private let code = "jingtou://tv?2:H10.0.0.5:TABCD2345"

    override func setUp() async throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("presence-\(UUID().uuidString)")
        home = FakeHome()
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
    private var online: Bool? { list.tvs.first { $0.host == "10.0.0.5" }?.online }
    /// 用过这台，搜的时候它没开。
    private func missed(remember: Bool = true) async {
        if remember { store.remember(TvRecord(id: "tv-5", tvId: "tv-5", name: "客厅", host: "10.0.0.5", port: 27183)) }
        await search()
        XCTAssertEqual(online, false)
    }

    // MARK: 刚确认过它在

    func testScannedIsOnlineAtOnce() async throws {
        await missed()
        let added = try list.add(scanned: code)
        XCTAssertEqual(added.online, true)
        XCTAssertEqual(list.tvs.map(\.online), [true], "还是原来那条记录")
        XCTAssertEqual(list.selectedId, "tv-5")
    }

    /// 路由器挡了搜索包，端口连得上。
    func testTypedAddressIsOnlineEvenWhenSearchIsBlocked() async throws {
        await missed()
        home.set { $0.open = ["10.0.0.5"] }
        let added = try await list.add(host: "10.0.0.5")
        XCTAssertEqual(added.online, true)
        XCTAssertEqual(list.tvs.map(\.online), [true])
    }

    func testTypedAddressThatAnswersIsOnline() async throws {
        await missed()
        home.set { $0.answering = [self.tv]; $0.knocks = 0 }
        let added = try await list.add(host: "10.0.0.5")
        XCTAssertEqual(added.online, true)
        XCTAssertEqual(home.s.with { $0.knocks }, 0, "答了就不用再连端口")
    }

    /// 靠 VPN 才连得到的：照样加得上；不写在线，搜不到也不写「没找到」，重开镜投、投过以后都一样。
    func testTypedAddressOnlyByDefaultNetwork() async throws {
        await search()
        home.set { $0.openByDefault = ["10.0.0.5"] }
        let added = try await list.add(host: "10.0.0.5")
        XCTAssertNil(added.online)
        XCTAssertEqual(list.selectedId, added.id)
        XCTAssertTrue(list.isOffLan(added.id))
        await search()
        XCTAssertEqual(list.tvs.map(\.online), [nil])
        store.remember(TvRecord(id: added.id, tvId: "tv-5", name: "客厅", host: "10.0.0.5", port: 27183))
        list = TvDirectory(store: store, probe: home.probe)
        await search()
        XCTAssertEqual(list.tvs.map(\.online), [nil])

        // 后来在局域网里连上了，就和别的电视一样
        home.set { $0.open = ["10.0.0.5"] }
        await search()
        XCTAssertEqual(online, true)
        XCTAssertFalse(list.isOffLan(added.id))
        home.set { $0.open = [] }
        await search()
        XCTAssertEqual(online, false)
    }

    /// 扫了它的码，就按普通电视对待：没答搜索的写「没找到」。
    func testScanClearsOffLan() async throws {
        home.set { $0.openByDefault = ["10.0.0.5"] }
        let typed = try await list.add(host: "10.0.0.5")
        XCTAssertTrue(list.isOffLan(typed.id))
        let scanned = try list.add(scanned: code)
        XCTAssertEqual(scanned.id, typed.id, "还是原来那条记录")
        XCTAssertFalse(list.isOffLan(typed.id))
        XCTAssertEqual(online, true)
        await search()
        XCTAssertEqual(online, false)
    }

    /// 刚才还在线的，重新填一遍地址时局域网里已经连不上：不能还写在线。
    func testTypedAddressDropsOldOnline() async throws {
        home.set { $0.answering = [self.tv] }
        await search()
        XCTAssertEqual(online, true)
        home.set { $0.answering = []; $0.openByDefault = ["10.0.0.5"] }
        _ = try await list.add(host: "10.0.0.5")
        XCTAssertEqual(list.tvs.map(\.online), [nil])
    }

    /// 没连局域网：搜索包走的也是默认网络，答了只用来认它是谁，不写在线。
    func testTypedAddressWithoutLan() async throws {
        home.set { $0.nets = []; $0.answering = [self.tv] }
        let added = try await list.add(host: "10.0.0.5")
        XCTAssertEqual(added.tvId, "tv-5")
        XCTAssertNil(added.online)
    }

    func testTypedAddressNowhere() async {
        do { _ = try await list.add(host: "10.0.0.5"); XCTFail("不该加上") } catch { XCTAssertEqual(error as? TvDirectory.AddFailure, .notFound) }
        XCTAssertTrue(list.tvs.isEmpty)
    }

    func testCastingTvIsOnline() async {
        await missed()
        list.connected(list.tvs[0])
        XCTAssertEqual(online, true)
        await search()
        XCTAssertEqual(online, false, "停了以后再搜，电视已经关了")
    }

    /// 搜到一半扫了码：搜完没听到它，也不能改回「没找到」。
    func testConfirmedDuringSearchSurvives() async throws {
        await missed()
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.hold = hold }
        list.search()
        _ = try list.add(scanned: code)
        hold.signal()
        await until("搜完") { !list.searching }
        XCTAssertEqual(online, true)
    }

    // MARK: 之后还会变

    func testTurnedOffGoesBackToMissing() async throws {
        await missed()
        _ = try list.add(scanned: code)
        XCTAssertEqual(online, true)
        await search()
        XCTAssertEqual(online, false)
        home.set { $0.answering = [self.tv] }
        await search()
        XCTAssertEqual(online, true)
    }

    /// 没答搜索包的，端口连得上也算在；一轮只连一次，答了的、没有记录的不连。
    func testBlockedSearchFallsBackToThePort() async {
        store.remember(TvRecord(id: "tv-6", tvId: "tv-6", name: "卧室", host: "10.0.0.6", port: 27183))
        home.set { $0.open = ["10.0.0.5"]; $0.answering = [FoundTv(name: "卧室", host: "10.0.0.6", port: 27183, tvId: "tv-6")] }
        await missedNot()
        XCTAssertEqual(list.tvs.map(\.online), [true, true])
        XCTAssertEqual(home.s.with { $0.knocks }, 1)
        home.set { $0.open = [] }
        await search()
        XCTAssertEqual(online, false)
        XCTAssertEqual(home.s.with { $0.knocks }, 2)
    }

    /// 不等搜完：没答的先去连端口，连上马上写在线。从图标进来只等 2.5 秒，靠的就是这个。
    func testPortIsTriedWhileSearching() async {
        await missed()
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.hold = hold; $0.open = ["10.0.0.5"] }
        list.search()
        await until("没搜完就在线") { online == true }
        XCTAssertTrue(list.searching)
        hold.signal()
        await until("搜完") { !list.searching }
        XCTAssertEqual(online, true)
    }

    /// 连端口在前、答话在后，答话的是搬到那个地址的另一台：原来那台不能写在线。
    func testPortBelongsToAnotherTv() async {
        let b = FoundTv(name: "卧室", host: "10.0.0.5", port: 27183, tvId: "tv-6")
        await missed()
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.hold = hold; $0.open = ["10.0.0.5"]; $0.answering = [b] }
        list.search()
        await until("连过端口") { online == true }
        hold.signal()
        await until("搜完") { !list.searching }
        XCTAssertFalse(list.tvs.contains { $0.tvId == "tv-5" && $0.online == true })
        XCTAssertEqual(list.tvs.first { $0.tvId == "tv-6" }?.online, true)
    }

    /// 在后台：不搜索；搜到一半退到后台，不再连端口。
    func testNothingInBackground() async {
        await missed()
        var front = false
        list.inFront = { front }
        home.set { $0.asked = []; $0.knocks = 0 }
        list.search()
        XCTAssertFalse(list.searching)
        XCTAssertEqual(home.s.with { $0.asked.count }, 0)
        front = true
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.hold = hold }
        list.search()
        front = false
        hold.signal()
        await until("搜完") { !list.searching }
        XCTAssertEqual(home.s.with { $0.knocks }, 0)
    }

    /// 开着代理时，默认网络对谁都会马上「连上」。指定不了局域网接口就算连不上，不许写在线。
    func testPortOnlyOverTheLan() async {
        let tv = FakeTv()
        defer { tv.close() }
        let real = TvProbe()
        XCTAssertTrue(real.connects("127.0.0.1", tv.port, [.loopback], 1_000))
        let gone = LanInterface(name: "en99", index: 0x7FFF, ip: 0x7F00_0001, prefix: 8)
        XCTAssertFalse(real.connects("127.0.0.1", tv.port, [], 1_000))
        XCTAssertFalse(real.connects("127.0.0.1", tv.port, [gone], 1_000))

        var probe = home.probe
        probe.connects = real.connects
        probe.nets = { [gone] }
        list = TvDirectory(store: store, probe: probe)
        store.remember(TvRecord(id: "tv-7", tvId: "tv-7", name: "本机", host: "127.0.0.1", port: tv.port))
        await search()
        XCTAssertEqual(list.tvs.map(\.online), [false])
        XCTAssertTrue(DeviceDiscovery.search(known: ["127.0.0.1"], interfaces: [gone], sweep: false, timeoutMs: 50).nothingSent, "搜索包也不退回默认网络")
    }

    func testDeletedTvIsNotKnocked() async {
        home.set { $0.answering = [self.tv] }
        await missedNot()
        list.remove(["tv-5"])
        home.set { $0.answering = []; $0.open = ["10.0.0.5"] }
        await search()
        XCTAssertTrue(list.tvs.isEmpty)
        XCTAssertEqual(home.s.with { $0.knocks }, 0)
    }
    private func missedNot() async {
        store.remember(TvRecord(id: "tv-5", tvId: "tv-5", name: "客厅", host: "10.0.0.5", port: 27183))
        await search()
        XCTAssertEqual(online, true)
    }

    /// 在后台待久了：搜的时候先不写「在线」，从图标进来的不会当它还开着。
    func testOldOnlineIsNotTrusted() async {
        home.set { $0.answering = [self.tv] }
        await missedNot()
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.hold = hold; $0.nowMs += 60_000 }
        list.search(auto: true)
        XCTAssertEqual(online, true, "刚确认过，搜的时候照写")
        hold.signal()
        await until("搜完") { !list.searching }
        home.set { $0.nowMs += 600_000 }
        list.search(auto: true)
        XCTAssertNotEqual(online, true)
        hold.signal()
        await until("搜完") { !list.searching }
        XCTAssertEqual(online, true)
    }

    /// 扫过码、没投过的，在线也算有记录；只是搜到的不算。
    func testScannedTvHasARecord() async throws {
        home.set { $0.answering = [self.tv, FoundTv(name: "新的", host: "10.0.0.9", port: 27183, tvId: "tv-9")] }
        let added = try list.add(scanned: code)
        await search()
        XCTAssertEqual(list.tvs.count, 2)
        XCTAssertTrue(list.isRecorded(added.id))
        XCTAssertFalse(list.isRecorded("tv-9"))
    }
}
