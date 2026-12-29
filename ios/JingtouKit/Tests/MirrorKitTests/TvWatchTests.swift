@testable import MirrorKit
import XCTest

/// 首页开着时，隔几秒悄悄问一遍用过的电视：开了没有、改名没有。
@MainActor
final class TvWatchTests: XCTestCase {
    private var dir: URL!
    private var home: FakeHome!
    private var store: TvStore!
    private var list: TvDirectory!
    private var changes = 0
    /// 搜到但没用过的
    private let c = FoundTv(name: "没用过的", host: "192.0.2.14", port: 27183, tvId: "cc14-1")
    private let a = FoundTv(name: "示例电视", host: "192.0.2.11", port: 27183, tvId: "aa11-1")
    private let b = FoundTv(name: "示例电视二", host: "192.0.2.12", port: 27183, tvId: "bb12-1")

    override func setUp() async throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("watch-\(UUID().uuidString)")
        home = FakeHome()
        store = TvStore(directory: dir, secrets: NoSecrets(), signal: "test.\(UUID().uuidString)")
        list = TvDirectory(store: store, probe: home.probe)
    }
    override func tearDown() async throws {
        list.watchTvs(false)
        try? FileManager.default.removeItem(at: dir)
    }

    private func until(_ what: String, line: UInt = #line, _ ok: () -> Bool) async {
        for _ in 0..<300 where !ok() { try? await Task.sleep(nanoseconds: 10_000_000) }
        XCTAssertTrue(ok(), what, line: line)
    }
    private func used(_ tvs: FoundTv...) {
        for f in tvs { store.remember(TvRecord(id: f.tvId!, tvId: f.tvId, name: f.name!, host: f.host, port: f.port)) }
    }
    /// 搜一轮，这几台答了；之后谁也不答，改由 `nudgeAnswers` 说。
    private func search(answering: FoundTv...) async {
        home.set { $0.answering = answering }
        list.search()
        await until("搜完") { !list.searching }
        home.set { $0.answering = []; $0.asked = []; $0.knocks = 0 }
        list.onChange = { [unowned self] in changes += 1 }
        changes = 0
    }
    private func says(_ f: FoundTv, _ name: String?, host: String? = nil, port: Int? = nil) -> FoundTv {
        FoundTv(name: name, host: host ?? f.host, port: port ?? f.port, tvId: f.tvId)
    }
    private func watch() { list.watchTvs(true, every: 0.02) }
    private var nudged: [[String]] { home.s.with { $0.nudged } }
    /// 再问满几次：前面问的都处理完了。
    private func rounds(_ n: Int = 3, line: UInt = #line) async {
        let had = nudged.count
        await until("又问了几次", line: line) { nudged.count >= had + n }
    }
    /// 再问 n 轮，a 都没答；第 n + 1 轮起又答了。
    private func miss(_ n: Int, line: UInt = #line) async {
        home.set { $0.nudgeScript = Array(repeating: [], count: n); $0.nudgeAnswers = [self.a] }
        watch()
        await until("\(n) 轮没答", line: line) { home.s.with { $0.nudgeScript.isEmpty } }
        await rounds(2, line: line)
    }
    /// 够问好几次的时间。
    private func wait() async { try? await Task.sleep(nanoseconds: 150_000_000) }
    private func row(_ f: FoundTv) -> TvRecord? { list.tvs.first { $0.tvId == f.tvId } }
    /// 每写一次文件都换一个编号。
    private var fileNumber: Int? { try? FileManager.default.attributesOfItem(atPath: dir.appendingPathComponent("tvs.json").path)[.systemFileNumber] as? Int }

    // MARK: 问谁

    /// 在线的、没找到的、搜到但没用过的都问；用过但没有编号的不问。不搜网段。
    func testAsksEveryTvInTheList() async {
        store.remember(TvRecord(id: "addr/192.0.2.13:27183", name: "192.0.2.13", host: "192.0.2.13", port: 27183))
        used(a, b)
        await search(answering: a, c)
        XCTAssertEqual(list.tvs.count, 4)
        home.set { $0.nudgeAnswers = [self.a, self.c] }
        watch()
        await rounds()
        XCTAssertEqual(Set(nudged.map(Set.init)), [["192.0.2.11", "192.0.2.12", "192.0.2.14"]])
        XCTAssertTrue(nudged.allSatisfy { $0.count == 3 }, "每台一次只问一遍")
        XCTAssertEqual(home.s.with { $0.knocks + $0.asked.count }, 0)
        XCTAssertFalse(list.searching)
    }

    func testUnrecordedLegacyTvReturnsWithoutChangingHistory() async {
        let legacy = FoundTv(name: "老电视", host: a.host, port: a.port, tvId: nil)
        await search(answering: legacy)
        let before = store.book()
        home.set { $0.nudgeAnswers = [legacy] }
        watch()
        await rounds(4)
        XCTAssertEqual(row(legacy)?.online, true)
        home.set { $0.nudgeAnswers = [] }
        await until("选中的老电视保留，写没找到") { row(legacy)?.online == false }
        home.set { $0.nudgeAnswers = [legacy] }
        await until("原地址又答了") { row(legacy)?.online == true }
        XCTAssertEqual(store.book(), before)
    }

    func testEmptyListNothingSent() async {
        await search()
        watch()
        await wait()
        XCTAssertTrue(nudged.isEmpty)
    }

    /// 没搜过之前不发包，免得弹出系统的询问框。
    func testWaitsForPermission() async {
        used(a)
        watch()
        await wait()
        XCTAssertTrue(nudged.isEmpty)
    }

    // MARK: 答了

    func testMissingTurnsOnline() async {
        used(a, b)
        await search(answering: b)
        XCTAssertEqual(row(a)?.online, false)
        home.set { $0.nudgeAnswers = [self.a] }
        watch()
        await until("变在线") { row(a)?.online == true }
        XCTAssertEqual(row(b)?.online, true)
    }

    /// 在线的改了名：列表、选中的那台都是新名字，只通知一次。
    func testNewNameShowsUp() async {
        used(b, a)
        await search(answering: a, b)
        XCTAssertEqual(list.selectedId, a.tvId)
        home.set { $0.nudgeAnswers = [self.says(self.a, "新名字"), self.b] }
        watch()
        await until("换成新名字") { row(a)?.showName == "新名字-AA11" }
        await rounds()
        XCTAssertEqual(list.tvs.first { $0.id == list.selectedId }?.name, "新名字")
        XCTAssertEqual(store.records().map(\.name), ["新名字", "示例电视二"])
        XCTAssertEqual(changes, 1)
    }

    func testMissingComesBackWithNewName() async {
        used(a)
        await search()
        home.set { $0.nudgeAnswers = [self.says(self.a, "新名字")] }
        watch()
        await until("变在线") { row(a)?.online == true }
        XCTAssertEqual(row(a)?.name, "新名字")
        XCTAssertEqual(changes, 1, "两样一起变，只刷新一次")
    }

    /// 编号对不上、换了地址、换了端口的都不算，也不会冒出新的一台。
    func testOnlyTheSameTvAtTheSameAddress() async {
        used(a, b)
        await search()
        let before = store.book()
        for f in [FoundTv(name: "别人", host: a.host, port: a.port, tvId: "cc14-1"), FoundTv(name: "别人", host: a.host, port: a.port, tvId: nil),
                  says(b, "搬家了", host: a.host), says(a, "换端口了", port: 27190)] {
            home.set { $0.nudgeAnswers = [f] }
            watch()
            await rounds()
            XCTAssertEqual(list.tvs.map(\.online), [false, false])
            XCTAssertEqual(store.book(), before)
        }
        XCTAssertEqual(changes, 0)
    }

    /// 没有编号的记录，那个地址上答话的有编号：不补编号，不改名字。
    func testRecordWithoutIdIsNotTouched() async {
        store.remember(TvRecord(id: "addr/192.0.2.11:27183", name: "192.0.2.11", host: "192.0.2.11", port: 27183))
        used(b)
        await search()
        let before = store.book()
        home.set { $0.nudgeAnswers = [self.a] }
        watch()
        await rounds()
        XCTAssertEqual(store.book(), before)
        XCTAssertEqual(list.tvs.map(\.online), [false, false])
    }

    /// 手填的、只有 VPN 连得到的：名字跟着变，在不在线照旧不说。
    func testOffLanTvOnlyTakesTheName() async {
        store.remember(TvRecord(id: "aa11-1", tvId: "aa11-1", name: "示例电视", host: a.host, port: a.port), offLan: true)
        await search()
        home.set { $0.nudgeAnswers = [self.says(self.a, "新名字")] }
        watch()
        await until("换成新名字") { row(a)?.name == "新名字" }
        XCTAssertNil(row(a)?.online)
        XCTAssertTrue(list.isOffLan("aa11-1"))
    }

    /// 在线的答了询问，不等于别的电视也刚确认过：隔久了再搜，照旧先不写在线。
    func testAnswersDoNotRefreshOldOnline() async {
        used(a, b)
        await search(answering: a, b)
        home.set { $0.nowMs += 600_000; $0.nudgeAnswers = [self.a] }
        watch()
        await rounds()
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.hold = hold }
        list.search()
        XCTAssertNotEqual(row(b)?.online, true)
        hold.signal()
        await until("搜完") { !list.searching }
    }

    /// 同一台从两个地址答（网线和 Wi-Fi 都连着）：先到的那份不是记录里的地址，也不耽误后面那份。
    func testAnswersFromTwoAddresses() async {
        used(a)
        await search()
        home.set { $0.nudgeAnswers = [self.says(self.a, "新名字", host: "192.0.2.99"), self.says(self.a, "新名字")] }
        home.set { $0.nudgeAll = true }
        watch()
        await until("变在线") { row(a)?.online == true }
        XCTAssertEqual(store.records().map(\.name), ["新名字"])
        XCTAssertEqual(store.records().map(\.host), ["192.0.2.11"])
    }

    /// 真的发包，只在本机回环上。电视收到一个包，先后答三次：编号一样，报的端口不同。
    /// 单独问：地址加端口不同的都留；另一个地址没答，同一个地址答几次也不能提前收工。搜索：按编号只留一份。
    func testAskKeepsEveryAddressButSearchKeepsOne() throws {
        let tv = try LoopbackTv(id: "aa11-1", ports: [27183, 27184, 27185])
        let asked = DeviceDiscovery.ask(["127.0.0.1", "192.0.2.1"], interfaces: [.loopback], timeoutMs: 600, port: tv.port).found
        XCTAssertEqual(asked.map(\.port), [27183, 27184, 27185])
        XCTAssertEqual(tv.requests, 1, "只发一个包，不重发")
        // 网段写成 32 位：除了 127.0.0.1 不问别的
        let only = LanInterface(name: "lo0", index: if_nametoindex("lo0"), ip: 0x7F00_0001, prefix: 32)
        let found = DeviceDiscovery.search(known: ["127.0.0.1"], interfaces: [only], sweep: true, timeoutMs: 600, port: tv.port).found
        XCTAssertEqual(found.map(\.port), [27183])
    }

    func testAskStopsWhenAllAnswered() throws {
        let tv = try LoopbackTv(id: "aa11-1", ports: [27183])
        let start = Proto.nowMs()
        XCTAssertEqual(DeviceDiscovery.ask(["127.0.0.1"], interfaces: [.loopback], timeoutMs: 20_000, port: tv.port).found.count, 1)
        XCTAssertLessThan(Proto.nowMs() - start, 10_000)
    }

    // MARK: 没答、没变

    /// 丢一两个包不跳；答了就重新数。
    func testOneOrTwoLostPacketsDoNotMatter() async {
        used(a)
        await search(answering: a)
        for lost in [1, 2, 2, 1, 2] {
            await miss(lost)
            XCTAssertEqual(row(a)?.online, true)
        }
        XCTAssertEqual(changes, 0)
        XCTAssertEqual(home.s.with { $0.knocks }, 0, "没到三轮不连端口")
    }

    // MARK: 电视关了、镜投退了

    /// 连着 3 轮没答，端口也连不上：没找到。存着的一样不动，还是选中它；再开了几秒内变回来。
    func testTurnsMissingAndComesBack() async {
        used(b, a)
        await search(answering: a, b)
        let before = store.book()
        home.set { $0.nudgeAnswers = [self.b] }
        watch()
        await until("变成没找到") { row(a)?.online == false }
        XCTAssertEqual(row(b)?.online, true)
        XCTAssertEqual(Array(nudged.map(Set.init).drop { $0.count == 2 }.first ?? []), [a.host], "赶着问的只有没答的那台")
        XCTAssertEqual(home.s.with { $0.knocked }, [a.host], "只连一次")
        XCTAssertEqual(store.book(), before)
        XCTAssertEqual(list.selectedId, a.tvId)
        XCTAssertEqual(changes, 1)
        home.set { $0.nudgeAnswers = [self.a, self.b] }
        await until("再开了") { row(a)?.online == true }
    }

    /// 答话的编号不对、端口不对、地址不对：都不算它答了。
    func testWrongAnswersDoNotKeepItOnline() async {
        for f in [says(a, nil, port: 27190), says(a, nil, host: "192.0.2.99"), FoundTv(name: nil, host: a.host, port: a.port, tvId: nil)] {
            used(a)
            await search(answering: a)
            home.set { $0.nudgeAnswers = [f]; $0.nudgeAll = true }
            watch()
            await until("变成没找到") { row(a)?.online == false }
            list.watchTvs(false)
        }
    }

    /// 路由器挡了搜索包，端口连得上：还在线，30 秒内不再连，过了再连。
    func testOpenPortKeepsItOnline() async {
        used(a)
        await search(answering: a)
        home.set { $0.open = [self.a.host] }
        watch()
        await until("连了端口") { home.s.with { $0.knocks } == 1 }
        await rounds(8)
        XCTAssertEqual(row(a)?.online, true)
        XCTAssertEqual(home.s.with { $0.knocks }, 1)
        home.set { $0.nowMs += 29_000 }
        await rounds(5)
        XCTAssertEqual(home.s.with { $0.knocks }, 1)
        home.set { $0.nowMs += 2_000; $0.open = [] }
        await until("也连不上了") { row(a)?.online == false }
        XCTAssertEqual(home.s.with { $0.knocks }, 2)
    }

    /// 那个地址记着两台：端口连得上也分不出是谁，不连。
    func testSharedAddressIsNotKnocked() async {
        used(a, says(b, "示例电视二", host: a.host))
        await search(answering: a)
        home.set { $0.open = [self.a.host] }
        watch()
        await until("变成没找到") { row(a)?.online == false }
        XCTAssertEqual(home.s.with { $0.knocks }, 0)
    }

    /// 那个地址上答话的是另一台，只答了一轮也算：不连端口。
    func testAddressTakenByAnotherIsNotKnocked() async {
        used(a)
        await search(answering: a)
        home.set { $0.open = [self.a.host]; $0.nudgeScript = [[FoundTv(name: "别人", host: self.a.host, port: self.a.port, tvId: "dd15-1")]] }
        watch()
        await until("变成没找到") { row(a)?.online == false }
        XCTAssertEqual(home.s.with { $0.knocks }, 0)
        XCTAssertEqual(list.tvs.count, 1)
    }

    /// 手填的、不在局域网里的：在不在线说不准，不写「没找到」。
    func testOffLanTvIsNeverMissing() async {
        used(a)
        await search(answering: a)
        store.change { $0.history[0].offLan = true }
        watch()
        await until("不写在线了") { row(a)?.online == nil }
        await rounds(5)
        XCTAssertNil(row(a)?.online)
    }

    /// 没投过的不在了：收掉。
    func testUnusedTvIsRemoved() async {
        used(a)
        await search(answering: a, c)
        home.set { $0.nudgeAnswers = [self.a] }
        watch()
        await until("收掉") { list.tvs.map(\.tvId) == [a.tvId] }
        XCTAssertEqual(store.records().count, 1)
    }

    /// 没投过的正选中着：留着写「没找到」，再开了变回来。没点过、只有它一台时也算选中。
    func testSelectedUnusedTvStays() async {
        for tap in [true, false] {
            await search(answering: c)
            if tap { list.selectedId = c.tvId }
            XCTAssertEqual(list.selectedId, c.tvId)
            watch()
            await until("变成没找到") { row(c)?.online == false }
            XCTAssertEqual(list.selectedId, c.tvId)
            home.set { $0.nudgeAnswers = [self.c] }
            await until("再开了") { row(c)?.online == true }
            XCTAssertTrue(store.records().isEmpty, "不记成用过的")
            list = TvDirectory(store: store, probe: home.probe)
            home.set { $0.nudgeAnswers = [] }
        }
    }

    /// 扫的码不带编号，电视刚搜到过：名字、编号都接上；关了留着名字写「没找到」，再开变回来。
    func testScannedWithoutIdKeepsTheName() async throws {
        await search(answering: c)
        let tv = try list.add(scanned: "jingtou://tv?2:H192.0.2.14:TABCD2345")
        XCTAssertEqual(tv.showName, "没用过的-CC14")
        await missingAndBack()
    }

    /// 没搜到过就扫了：马上问出名字和编号，以后一样。
    func testScannedWithoutIdAsksWhoItIs() async throws {
        await search()
        home.set { $0.nudgeAnswers = [self.c] }
        let tv = try list.add(scanned: "jingtou://tv?2:H192.0.2.14:TABCD2345")
        await until("问出名字") { row(c)?.showName == "没用过的-CC14" }
        XCTAssertEqual(list.selectedId, tv.id)
        home.set { $0.nudgeAnswers = [] }
        await missingAndBack()
    }

    private func missingAndBack(line: UInt = #line) async {
        watch()
        await until("变成没找到", line: line) { row(c)?.online == false }
        XCTAssertEqual(list.tvs.map(\.showName), ["没用过的-CC14"], line: line)
        home.set { $0.nudgeAnswers = [self.c] }
        await until("再开了", line: line) { row(c)?.online == true }
        XCTAssertEqual(list.tvs.map(\.showName), ["没用过的-CC14"], line: line)
    }

    // MARK: 不判的时候

    /// a 正好 2 轮没答，第 3 轮问出去、还没回来时做一件事；第 3 轮也是没答，再往后都答了。
    private func afterTwoMisses(line: UInt = #line, _ what: () async -> Void) async {
        let hold = DispatchSemaphore(value: 0), had = nudged.count
        home.set { $0.nudgeAnswers = []; $0.nudgeFree = had + 2; $0.nudgeHold = hold }
        watch()
        await until("第 3 轮问出去了", line: line) { nudged.count == had + 3 }
        await what()
        home.set { $0.nudgeAnswers = [self.a]; $0.nudgeHold = nil }
        hold.signal()
        await wait()
    }

    /// 离开首页、弹着框：停下重新数，正连着的端口也不算；回来从头数。
    func testLeavingStartsOver() async {
        used(a)
        await search(answering: a)
        for _ in 0..<3 { await afterTwoMisses { list.watchTvs(false) } }
        XCTAssertEqual(changes, 0)
        XCTAssertEqual(home.s.with { $0.knocks }, 0)
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.knockHold = hold; $0.nudgeAnswers = [] }
        watch()
        await until("正连着端口") { home.s.with { $0.knocks } == 1 }
        list.watchTvs(false)
        home.set { $0.knockHold = nil }
        hold.signal()
        await wait()
        XCTAssertEqual(row(a)?.online, true, "框开着，不动")
        XCTAssertEqual(changes, 0)
        watch()
        await until("关了框再改") { row(a)?.online == false }
    }

    func testSearchStartsOver() async {
        used(a)
        await search(answering: a)
        await afterTwoMisses { await search(answering: a) }
        XCTAssertEqual(changes, 0)
        XCTAssertEqual(home.s.with { $0.knocks }, 0)
        // 搜着的时候不问也不判
        list.watchTvs(false)
        await wait() // 停的那一下可能正要问出去，停稳了再数
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.hold = hold; $0.answering = [self.a] }
        list.search()
        let n = nudged.count
        watch()
        await wait()
        XCTAssertEqual(nudged.count, n)
        XCTAssertEqual(row(a)?.online, true)
        hold.signal()
        await until("搜完") { !list.searching }
    }

    private func move(_ n: UInt32) { home.set { $0.nets = [LanInterface(name: "en0", index: 1, ip: 0x0A00_0002 + n, prefix: 24)] } }

    /// 等应答、连端口的时候换了网络：这一轮不算，重新数。
    func testNetworkChangeWhileAsking() async {
        used(a)
        await search(answering: a)
        await afterTwoMisses { move(1) }
        XCTAssertEqual(home.s.with { $0.knocks }, 0)
        list.watchTvs(false)
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.knockHold = hold; $0.nudgeAnswers = [] }
        watch()
        await until("正连着端口") { home.s.with { $0.knocks } == 1 }
        move(2)
        home.set { $0.knockHold = nil; $0.nudgeAnswers = [self.a] }
        hold.signal()
        await rounds()
        XCTAssertEqual(changes, 0)
    }

    /// 两轮中间换了网络：以前没答的不算。
    func testNetworkChangeBetweenRounds() async {
        used(a)
        await search(answering: a)
        list.watchTvs(true, every: 1)
        await until("两轮没答") { nudged.count == 2 }
        try? await Task.sleep(nanoseconds: 50_000_000)
        move(1)
        await until("又问了两轮") { nudged.count == 4 }
        try? await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(row(a)?.online, true)
        XCTAssertEqual(home.s.with { $0.knocks }, 0)
    }

    /// 断了网：不问、不收、不改；回来自动搜一轮，换了 Wi-Fi 也是。10 秒内不反复搜。
    func testSearchesOnceWhenNetworkComesBack() async {
        used(a)
        await search(answering: a, c)
        let net = home.s.with { $0.nets }
        home.set { $0.nets = [] }
        watch()
        await wait()
        XCTAssertTrue(nudged.isEmpty)
        XCTAssertEqual(list.tvs.map(\.online), [true, true])
        XCTAssertEqual(changes, 0)
        home.set { $0.answering = [self.a, self.c]; $0.nowMs += 20_000; $0.nets = net }
        await until("回来搜一轮") { home.s.with { $0.asked.count } == 1 && !list.searching }
        move(1)
        await rounds()
        XCTAssertEqual(home.s.with { $0.asked.count }, 1, "刚搜过，不再搜")
        home.set { $0.nowMs += 20_000 }
        move(2)
        await until("换了网络也搜") { home.s.with { $0.asked.count } == 2 && !list.searching }
        XCTAssertEqual(list.tvs.map(\.online), [true, true])
    }

    /// 锁屏醒来网还没回来，回来以后头两轮也没答：不判。
    func testWakingUpWithoutNetwork() async {
        used(a)
        await search(answering: a)
        let net = home.s.with { $0.nets }
        home.set { $0.nets = [] }
        watch()
        await wait()
        home.set { $0.nudgeScript = [[], []]; $0.nudgeAnswers = [self.a]; $0.nets = net }
        await until("头两轮没答") { home.s.with { $0.nudgeScript.isEmpty } }
        await rounds()
        XCTAssertEqual(row(a)?.online, true)
        XCTAssertEqual(changes, 0)
    }

    /// 记的是主机名，电视关了解析不出来：算没答，不算包发不出去。
    func testUnknownHostNameCountsAsNoAnswer() {
        let p = TvProbe()
        XCTAssertEqual(p.nudge(["no-such-tv..x"], [.loopback]) { false }, [])
        XCTAssertFalse(DeviceDiscovery.ask(["no-such-tv..x"], interfaces: [.loopback], timeoutMs: 200).refused)
        XCTAssertTrue(DeviceDiscovery.probe(.loopback))
        XCTAssertFalse(p.connects("no-such-tv..x", 27183, [.loopback], 100))
    }

    /// 断了网不问；包发不出去（没给本地网络权限）不算没答。好了照样判。
    func testNoNetworkOrPermissionDoesNotCount() async {
        used(a)
        await search(answering: a)
        let net = home.s.with { $0.nets }
        home.set { $0.nets = [] }
        watch()
        await wait()
        XCTAssertTrue(nudged.isEmpty)
        home.set { $0.nets = net; $0.nudgeRefused = true }
        await rounds(8)
        XCTAssertEqual(row(a)?.online, true)
        XCTAssertEqual(home.s.with { $0.knocks }, 0)
        XCTAssertEqual(changes, 0)
        home.set { $0.nudgeRefused = false }
        await until("网好了照样判") { row(a)?.online == false }
    }

    /// 电视关了，系统报「主机不在」：那是真没答。别的发不出去是权限或网络的事。
    func testDeadHostIsNotARefusal() {
        XCTAssertFalse(DeviceDiscovery.isRefusal(EHOSTDOWN))
        for e in [EHOSTUNREACH, ENETUNREACH, ENETDOWN, EPERM] { XCTAssertTrue(DeviceDiscovery.isRefusal(e)) }
    }

    /// 间隔 1 秒时：没答的隔 0.4 秒就再问，不等下一个 1 秒；别的照旧。
    func testAsksAgainSooner() async {
        used(a)
        await search(answering: a)
        let start = Proto.nowMs()
        list.watchTvs(true, every: 1)
        await until("变成没找到") { row(a)?.online == false }
        let took = Proto.nowMs() - start
        XCTAssertEqual(nudged.count, 3, "正好三轮")
        XCTAssertGreaterThanOrEqual(took, 1_790)
        XCTAssertLessThan(took, 2_600)
    }

    /// 除了那台自己的名字，存着的一样都不变。
    func testOnlyTheNameChanges() async {
        used(a, b)
        store.change {
            $0.pinned = TvBook.key("192.0.2.11", 27183)
            $0.trust = [TvBook.Trust(tvId: "aa11-1", addrs: ["192.0.2.11:27183"], token: "ABCD2345", tokenWallMs: 5, useToken: true, hasKey: true, key: "k", ctr: 7)]
            $0.history[1].lastUsed = Date(timeIntervalSince1970: 1_000)
        }
        await search(answering: a, b)
        list.selectedId = a.tvId
        var want = store.book()
        XCTAssertEqual(want.history.map(\.tvId), ["bb12-1", "aa11-1"])
        want.history[1].name = "新名字"
        home.set { $0.nudgeAnswers = [self.says(self.a, "新名字"), self.b] }
        watch()
        await until("换成新名字") { row(a)?.name == "新名字" }
        await rounds()
        XCTAssertEqual(store.book(), want)
        XCTAssertEqual(list.selectedId, a.tvId)
    }

    /// 自己起的名字不被盖掉，电视原来的名字照样跟着变。
    func testOwnNameWins() async {
        used(a)
        await search(answering: a)
        list.rename("aa11-1", to: "我起的")
        home.set { $0.nudgeAnswers = [self.says(self.a, "新名字")] }
        watch()
        await until("原名变了") { row(a)?.originalName == "新名字-AA11" }
        XCTAssertEqual(row(a)?.showName, "我起的")
    }

    /// 名字是空的、清理完是空的、和现在一样的：不写文件，不刷新界面。
    func testNothingNewNothingWritten() async {
        used(a)
        await search(answering: a)
        let file = fileNumber
        XCTAssertNotNil(file)
        for name in [nil, "", " \n\t", "\u{200B}\u{7}", "示例电视", " 示例电视\n", "镜投-示例电视"] {
            home.set { $0.nudgeAnswers = [self.says(self.a, name)] }
            watch()
            await rounds()
        }
        XCTAssertEqual(row(a)?.name, "示例电视")
        XCTAssertEqual(fileNumber, file)
        XCTAssertEqual(changes, 0)
    }

    /// 全是看不见的字、只是地址的，当作没说名字；在线照改。
    func testInvisibleNameIsNoName() async {
        for name in ["\u{3000}", "\u{A0}\u{A0}", "\u{200D}", "\u{200B}\u{2060}\u{FEFF}", "\u{7}\u{85}", "镜投-\u{3000}", "192.0.2.11"] {
            used(a)
            await search()
            let before = store.book()
            home.set { $0.nudgeAnswers = [self.says(self.a, name)] }
            watch()
            await until("变在线") { row(a)?.online == true }
            XCTAssertEqual(store.book(), before, name.unicodeScalars.map { String($0.value, radix: 16) }.joined(separator: " "))
            list.watchTvs(false)
        }
        home.set { $0.nudgeAnswers = [self.says(self.a, "新\u{3000}名字")] }
        watch()
        await until("夹着空白的照用") { row(a)?.name == "新\u{3000}名字" }
    }

    /// 名字没变时不去拿锁：拿锁会把锁文件建出来。
    func testNothingNewTakesNoLock() async throws {
        used(a)
        await search(answering: a)
        let lock = dir.appendingPathComponent("tvs.lock")
        try FileManager.default.removeItem(at: lock)
        home.set { $0.nudgeAnswers = [self.a] }
        watch()
        await rounds()
        XCTAssertFalse(FileManager.default.fileExists(atPath: lock.path))
        home.set { $0.nudgeAnswers = [self.says(self.a, "新名字")] }
        await until("换成新名字") { row(a)?.name == "新名字" }
        XCTAssertTrue(FileManager.default.fileExists(atPath: lock.path), "真要写时拿")
    }

    // MARK: 应答晚到

    /// 问出去还没答：先停在这里，`meanwhile` 做完再让应答回来。
    private func late(_ answers: [FoundTv], _ meanwhile: () -> Void) async {
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.nudgeAnswers = answers; $0.nudgeHold = hold }
        watch()
        await until("问出去了") { !nudged.isEmpty }
        meanwhile()
        home.set { $0.nudgeHold = nil }
        hold.signal()
        await wait()
    }

    /// 删掉的不回来；撤销以后是原来那条，再问才换名字。
    func testDeletedStaysDeleted() async {
        used(b, a)
        await search(answering: a, b)
        await late([says(a, "新名字"), b]) { list.remove(["aa11-1"]) }
        XCTAssertEqual(list.tvs.map(\.tvId), ["bb12-1"])
        XCTAssertEqual(store.records().map(\.tvId), ["bb12-1"])
        list.watchTvs(false)
        list.undoRemove()
        XCTAssertEqual(list.tvs.map(\.name), ["示例电视", "示例电视二"])
        watch()
        await until("撤销以后接着跟") { row(a)?.name == "新名字" }
        XCTAssertEqual(list.tvs.count, 2)
    }

    func testNamedWhileAsking() async {
        used(a)
        await search(answering: a)
        await late([says(a, "新名字")]) { list.rename("aa11-1", to: "我起的") }
        XCTAssertEqual(row(a)?.showName, "我起的")
    }

    /// 离开首页（进后台、打开别的页面、开始投）以后才到的不要；回来接着问。
    func testLeavingDropsLateAnswers() async {
        used(a, b)
        await search(answering: a)
        let before = store.book()
        await late([says(a, "新名字"), b]) { list.watchTvs(false) }
        XCTAssertEqual(store.book(), before)
        XCTAssertEqual(row(b)?.online, false)
        XCTAssertEqual(changes, 0)
        let n = nudged.count
        await wait()
        XCTAssertEqual(nudged.count, n, "停了就不再问")
        watch()
        await until("回来接着问") { row(a)?.name == "新名字" && row(b)?.online == true }
    }

    /// 等的时候又开始搜了：搜到的更新，晚到的不能把名字改回去。
    func testSearchWinsOverLateAnswers() async {
        used(a)
        await search(answering: a)
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.hold = hold; $0.answering = [self.says(self.a, "更新的")] }
        let old = says(a, "旧应答")
        await late([old]) { list.search() }
        XCTAssertEqual(row(a)?.name, "示例电视")
        XCTAssertTrue(list.searching)
        list.watchTvs(false)
        hold.signal()
        await until("搜完") { !list.searching }
        XCTAssertEqual(row(a)?.name, "更新的")
    }

    // MARK: 什么时候问

    /// 一轮比间隔还长（主机名解析卡住了）：完了要歇一会儿，不能一轮接一轮。间隔 1 秒时至少歇 0.2 秒。
    func testLongRoundIsFollowedByARest() async {
        used(a)
        await search(answering: a)
        let hold = DispatchSemaphore(value: 0)
        home.set { $0.nudgeHold = hold }
        list.watchTvs(true, every: 1)
        await until("问出去了") { !nudged.isEmpty }
        try? await Task.sleep(nanoseconds: 1_200_000_000)
        XCTAssertEqual(nudged.count, 1, "上一轮没完，不叠着问")
        home.set { $0.nudgeHold = nil }
        let end = Proto.nowMs()
        hold.signal()
        await until("歇完接着问") { nudged.count > 1 }
        XCTAssertGreaterThanOrEqual(Proto.nowMs() - end, 190)
    }

    func testOnlyOnAnIdleHomePage() {
        func ok(inFront: Bool = true, covered: Bool = false, preparing: Bool = false, _ phase: SessionPhase = .idle) -> Bool {
            TvDirectory.mayWatch(inFront: inFront, covered: covered, preparing: preparing, phase: phase)
        }
        for p in [SessionPhase.idle, .ended, .denied] { XCTAssertTrue(ok(p), "\(p)") }
        for p in [SessionPhase.connecting, .waitingConfirm, .streaming, .reconnecting] { XCTAssertFalse(ok(p), "\(p)") }
        XCTAssertFalse(ok(inFront: false))
        XCTAssertFalse(ok(covered: true))
        XCTAssertFalse(ok(preparing: true))
    }
}

/// 本机回环上答搜索包的电视：收到一个包，隔一会儿答一次，每次报一个端口。
private final class LoopbackTv: @unchecked Sendable {
    let port: Int
    private let count = Locked(0)
    var requests: Int { count.with { $0 } }

    init(id: String, ports: [Int]) throws {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        var a = sockaddr_in(), n = socklen_t(MemoryLayout<sockaddr_in>.size)
        a.sin_family = sa_family_t(AF_INET)
        a.sin_addr.s_addr = in_addr_t(0x7F00_0001).bigEndian
        let ok = withUnsafeMutablePointer(to: &a) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(fd, $0, n) == 0 && getsockname(fd, $0, &n) == 0 }
        }
        guard ok else { throw POSIXError(.EADDRNOTAVAIL) }
        // 5 秒没人问就收摊
        var quiet = timeval(tv_sec: 5, tv_usec: 0)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &quiet, socklen_t(MemoryLayout<timeval>.size))
        port = Int(UInt16(bigEndian: a.sin_port))
        Thread.detachNewThread { [count] in
            var buf = [UInt8](repeating: 0, count: 1500)
            while true {
                var from = sockaddr_in(), len = socklen_t(MemoryLayout<sockaddr_in>.size)
                let got = withUnsafeMutablePointer(to: &from) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { recvfrom(fd, &buf, buf.count, 0, $0, &len) }
                }
                if got <= 0 { break }
                count.with { $0 += 1 }
                for p in ports {
                    let d = Discovery.buildResponse(name: "示例电视", port: p, tvId: id)
                    _ = d.withUnsafeBytes { b in
                        withUnsafePointer(to: &from) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sendto(fd, b.baseAddress, b.count, 0, $0, len) } }
                    }
                    usleep(50_000)
                }
            }
            close(fd)
        }
    }
}
