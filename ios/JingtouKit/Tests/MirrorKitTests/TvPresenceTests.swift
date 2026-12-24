@testable import MirrorKit
import XCTest

/// 名单上的「在线」「没找到」什么时候变。
@MainActor
final class TvPresenceTests: XCTestCase {
    /// 假的家里网络。
    private final class Home: @unchecked Sendable {
        struct State {
            /// 答搜索包的电视
            var answering: [FoundTv] = []
            /// 端口连得上的地址
            var open: Set<String> = []
            var asked: [(known: [String], sweep: Bool)] = []
            var knocks = 0
            /// 轻轻问过的地址，一次一行
            var nudged: [[String]] = []
            var nowMs: Int64 = 1_000_000
            /// 放行以前，问了不返回
            var hold: DispatchSemaphore?
        }
        let s = Locked(State())
        var probe: TvProbe {
            var p = TvProbe()
            p.nets = { [LanInterface(name: "en0", index: 1, ip: 0x0A00_0002, prefix: 24)] }
            p.clock = { self.s.with { $0.nowMs } }
            p.ask = { known, _, sweep, _, heard in
                let (list, hold) = self.s.with { s -> ([FoundTv], DispatchSemaphore?) in
                    s.asked.append((known, sweep))
                    return (s.answering.filter { sweep || known.contains($0.host) }, s.hold)
                }
                hold?.wait()
                list.forEach(heard)
                return DeviceDiscovery.Outcome(found: list, nothingSent: false)
            }
            p.nudge = { hosts, _, _ in
                let (list, hold) = self.s.with { s -> ([FoundTv], DispatchSemaphore?) in
                    s.nudged.append(hosts)
                    return (s.answering.filter { hosts.contains($0.host) }, s.hold)
                }
                hold?.wait()
                return list
            }
            p.connects = { host, _, _ in self.s.with { $0.knocks += 1; return $0.open.contains(host) } }
            return p
        }
        func set(_ f: (inout State) -> Void) { s.with { f(&$0) } }
    }

    private var dir: URL!
    private var home: Home!
    private var store: TvStore!
    private var list: TvDirectory!
    private let tv = FoundTv(name: "客厅", host: "10.0.0.5", port: 27183, tvId: "tv-5")
    private let code = "jingtou://tv?2:H10.0.0.5:TABCD2345"

    override func setUp() async throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("presence-\(UUID().uuidString)")
        home = Home()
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
    private func missed() async {
        store.remember(TvRecord(id: "tv-5", tvId: "tv-5", name: "客厅", host: "10.0.0.5", port: 27183))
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

    // MARK: 「没找到」的，后来开了

    private var nudged: [[String]] { home.s.with { $0.nudged } }
    /// 够问好几次的时间。
    private func wait() async { try? await Task.sleep(nanoseconds: 150_000_000) }

    func testTurnsOnlineByItself() async {
        store.remember(TvRecord(id: "tv-6", tvId: "tv-6", name: "卧室", host: "10.0.0.6", port: 27183))
        home.set { $0.answering = [FoundTv(name: "卧室", host: "10.0.0.6", port: 27183, tvId: "tv-6")] }
        await missed()
        home.set { $0.knocks = 0; $0.asked = [] }
        list.watchMissing(true, every: 0.02)
        await until("问过") { nudged.count >= 2 }
        XCTAssertEqual(Set(nudged), [["10.0.0.5"]], "只问没找到的那台")
        XCTAssertEqual(online, false)
        home.set { $0.answering.append(self.tv) }
        await until("变在线") { online == true }
        await wait()
        let n = nudged.count
        await wait()
        XCTAssertEqual(nudged.count, n, "都在线了，一个包也不发")
        XCTAssertEqual(home.s.with { $0.knocks + $0.asked.count }, 0, "不连端口，不搜网段")
        XCTAssertFalse(list.searching)
    }

    func testStopsWhenLeavingHome() async {
        await missed()
        list.watchMissing(true, every: 0.02)
        await until("问过") { !nudged.isEmpty }
        list.watchMissing(false)
        let n = nudged.count
        home.set { $0.answering = [self.tv] }
        await wait()
        XCTAssertEqual(nudged.count, n)
        XCTAssertEqual(online, false)
        list.watchMissing(true, every: 0.02)
        await until("回来接着问") { online == true }
    }

    /// 问到一半离开首页：晚到的答复不算。
    func testLateAnswerAfterLeavingIsDropped() async {
        await missed()
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.hold = hold; $0.answering = [self.tv] }
        list.watchMissing(true, every: 0.02)
        await until("问过") { !nudged.isEmpty }
        list.watchMissing(false)
        hold.signal()
        await wait()
        XCTAssertEqual(online, false)
    }

    /// 那个地址换给了另一台电视：答话的不是它，不能写在线，也不能把记录改成那一台。
    func testAnswerFromAnotherTvDoesNotCount() async {
        await missed()
        home.set { $0.answering = [FoundTv(name: "别人", host: "10.0.0.5", port: 27183, tvId: "tv-9")] }
        list.watchMissing(true, every: 0.02)
        await until("问过") { nudged.count >= 2 }
        XCTAssertEqual(online, false)
        XCTAssertEqual(store.records().map(\.tvId), ["tv-5"])
    }

    /// 少答一次不会从在线掉下去；没搜过之前不发包，免得弹出系统的询问框。
    func testNeverTurnsMissingAndWaitsForPermission() async {
        store.remember(TvRecord(id: "tv-5", tvId: "tv-5", name: "客厅", host: "10.0.0.5", port: 27183))
        list.watchMissing(true, every: 0.02)
        await wait()
        XCTAssertTrue(nudged.isEmpty)
        home.set { $0.answering = [self.tv] }
        await search()
        home.set { $0.answering = [] }
        await wait()
        XCTAssertEqual(online, true)
        XCTAssertTrue(nudged.isEmpty)
    }
}
