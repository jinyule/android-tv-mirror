@testable import MirrorKit
import XCTest

/// 实时卡片和控制中心按钮：什么时候开、换、收，写什么。
@MainActor
final class CastCardTests: XCTestCase {
    private final class FakeBoard: CastCardBoard {
        var card: CastCardState?
        var staleAt: Date?
        var canOpen = true
        var tries = 0, opens = 0, updates = 0, closes = 0
        var isShowing: Bool { card != nil }

        func open(_ s: CastCardState, staleAt: Date) -> Bool {
            tries += 1
            guard canOpen else { return false }
            opens += 1
            (card, self.staleAt) = (s, staleAt)
            return true
        }
        func update(_ s: CastCardState, staleAt: Date) {
            updates += 1
            (card, self.staleAt) = (s, staleAt)
        }
        func close() {
            closes += 1
            card = nil
        }
    }

    /// 通知中心里有哪些、排着哪些、各发过几次。
    private final class FakePoster: NotePoster {
        struct Box { var shown: [CastNote.Id: CastNote] = [:]; var pending: [CastNote.Id: CastNote] = [:]; var posts: [CastNote.Id: Int] = [:] }
        private let s = Locked(Box())
        var shown: [CastNote.Id: CastNote] { s.with { $0.shown } }
        var pending: [CastNote.Id: CastNote] { s.with { $0.pending } }
        var posts: [CastNote.Id: Int] { s.with { $0.posts } }

        func post(_ n: CastNote, _ id: CastNote.Id, after: TimeInterval?, ifMissing: Bool, done: @escaping @Sendable (Bool) -> Void) {
            s.with {
                if ifMissing, $0.shown[id] != nil { return }
                $0.posts[id, default: 0] += 1
                $0.pending[id] = after == nil ? nil : n
                if after == nil { $0.shown[id] = n }
            }
            done(true)
        }
        func remove(_ ids: [CastNote.Id], done: @escaping @Sendable () -> Void) {
            s.with { b in ids.forEach { b.shown[$0] = nil; b.pending[$0] = nil } }
            done()
        }
    }

    private let board = FakeBoard()
    private let poster = FakePoster()
    private let clock = Locked(Date(timeIntervalSince1970: 1_000_000))
    private var time: Date { get { clock.with { $0 } } set { clock.with { $0 = newValue } } }
    private var on = true
    private let tv = TvRecord(id: "a", name: "电视", customName: "客厅", host: "tv.local", port: 1)

    private func keeper() -> CastCardKeeper { CastCardKeeper(board: board, enabled: { self.on }, now: { self.time }) }
    private func signs() -> CastSigns {
        CastSigns(card: keeper(), notes: CastNotifier(poster: poster, enabled: { true }, now: { [clock] in Int64(clock.with { $0 }.timeIntervalSince1970 * 1000) }))
    }
    private func snap(_ phase: SessionPhase, mode: CastMode = .lowLatency, fps: Int? = nil, code: String? = nil) -> SessionSnapshot {
        SessionSnapshot(phase: phase, tv: tv, endCode: code, settings: CastSettings(mode: mode), fps: fps)
    }

    func testLeftoverIsClosedAtLaunch() {
        board.card = CastCardState(phase: .casting, tv: "客厅", mode: .quality)
        _ = keeper()
        XCTAssertNil(board.card, "上次被杀时留下的，一打开就收")
    }

    func testFollowsSession() {
        let k = keeper()
        XCTAssertFalse(k.update(snap(.idle)))
        XCTAssertTrue(k.update(snap(.connecting)))
        XCTAssertEqual(board.card?.title.text, "正在连接客厅")
        XCTAssertNil(board.card?.switchTo, "还没投上，没有换模式")
        k.update(snap(.waitingConfirm))
        XCTAssertEqual(board.card?.detail.text, "在客厅上按「确认」")
        k.update(snap(.streaming))
        XCTAssertEqual(board.card?.title.text, "正在投到客厅")
        XCTAssertEqual(board.card?.switchTo, .quality)
        k.update(snap(.streaming, mode: .quality))
        XCTAssertEqual(board.card?.detail.text, "观影模式")
        XCTAssertEqual(board.card?.switchTo, .lowLatency)
        k.update(snap(.reconnecting, mode: .quality))
        XCTAssertEqual(board.card?.title.text, "连接断了，正在重连")
        XCTAssertFalse(k.update(snap(.ended)))
        XCTAssertNil(board.card)
        XCTAssertEqual(board.opens, 1)
        XCTAssertTrue(k.update(snap(.connecting)), "下一次投屏重新开")
        XCTAssertEqual(board.opens, 2)
    }

    /// 每秒都有快照，内容没变只隔一阵续一次；续不上时卡片自己过期。
    func testRenewsBeforeStale() {
        let k = keeper()
        k.update(snap(.streaming))
        for i in 1...19 {
            time += 1
            k.update(snap(.streaming, fps: i))
        }
        XCTAssertEqual(board.updates, 0)
        time += 1
        k.update(snap(.streaming))
        XCTAssertEqual(board.updates, 1)
        XCTAssertEqual(board.staleAt, time + 60)
        XCTAssertGreaterThan(CastCardKeeper.staleAfter, CastCardKeeper.renewEvery * 2)
    }

    /// 用户划掉了就不再开，改由通知说；下一次投屏再开。
    func testDismissedStaysAway() {
        let k = keeper()
        k.update(snap(.streaming))
        board.card = nil
        XCTAssertFalse(k.update(snap(.streaming)))
        time += 100
        XCTAssertFalse(k.update(snap(.streaming, mode: .quality)))
        XCTAssertEqual(board.opens, 1)
        k.update(snap(.ended))
        XCTAssertTrue(k.update(snap(.streaming)))
    }

    /// 镜投不在前台时开不成：状态变了就再试，没变就隔一阵，不是每秒都去要。
    func testRetriesOpening() {
        let k = keeper()
        board.canOpen = false
        XCTAssertFalse(k.update(snap(.connecting)))
        XCTAssertEqual(board.tries, 1)
        time += 5
        XCTAssertFalse(k.update(snap(.connecting)))
        XCTAssertEqual(board.tries, 1, "没变化，不到时候")
        XCTAssertFalse(k.update(snap(.streaming)))
        XCTAssertEqual(board.tries, 2, "刚出画面，马上再试")
        board.canOpen = true
        time += 19
        XCTAssertFalse(k.update(snap(.streaming, fps: 30)))
        time += 1
        XCTAssertTrue(k.update(snap(.streaming)))
    }

    /// 回到前台马上补开，那条通知跟着收掉；划掉的不再开，没在投的不开。
    func testOpensWhenBackInFront() {
        let s = signs()
        s.cameToFront()
        XCTAssertEqual(board.tries, 0)
        board.canOpen = false
        s.update(snap(.streaming))
        XCTAssertNotNil(poster.shown[.casting])
        XCTAssertNotNil(poster.pending[.ended])
        board.canOpen = true
        time += 1
        s.update(snap(.streaming))
        XCTAssertNil(board.card)
        s.cameToFront()
        XCTAssertNotNil(board.card)
        XCTAssertNil(poster.shown[.casting])
        XCTAssertNil(poster.pending[.ended])
        board.card = nil
        s.cameToFront()
        XCTAssertNil(board.card, "用户划掉的")
        XCTAssertNotNil(poster.shown[.casting])
        s.update(snap(.ended))
        s.cameToFront()
        XCTAssertNil(board.card)
    }

    // MARK: 卡片和通知一起用

    /// 重连时划掉卡片：马上补一条通知，不然没有不回镜投就能停的地方。
    func testSwipedWhileReconnecting() {
        let s = signs()
        s.update(snap(.connecting))
        s.update(snap(.streaming))
        s.update(snap(.reconnecting))
        XCTAssertTrue(poster.shown.isEmpty)
        board.card = nil
        time += 1
        s.update(snap(.reconnecting))
        XCTAssertEqual(poster.shown[.casting], CastNote(title: "连接断了，正在重连", body: "跟手模式", switchTo: .quality))
        XCTAssertNotNil(poster.pending[.ended])
        for _ in 0..<60 {
            time += 1
            s.update(snap(.reconnecting))
        }
        XCTAssertEqual(poster.posts[.casting], 1, "补一次就够，不反复弹")
        s.update(snap(.streaming))
        XCTAssertEqual(poster.shown[.casting]?.title, "正在投到「客厅」")
        s.update(snap(.reconnecting))
        XCTAssertEqual(poster.shown[.casting]?.title, "正在投到「客厅」", "已经有一条的，重连不打扰")
    }

    /// 镜投被系统杀掉只说一遍：卡片在就等它过期改口，没有卡片才靠排好的通知。
    func testKilledSaysItOnce() {
        let s = signs()
        for _ in 0..<90 {
            time += 1
            s.update(snap(.streaming))
            XCTAssertNil(poster.pending[.ended])
        }
        XCTAssertGreaterThan(board.staleAt!, time)
        board.card = nil
        time += 1
        s.update(snap(.streaming))
        XCTAssertNotNil(poster.pending[.ended], "划掉以后由通知说")

        s.update(snap(.ended, code: "stopped"))
        XCTAssertNil(poster.pending[.ended])
        board.canOpen = false
        s.update(snap(.connecting))
        XCTAssertNotNil(poster.pending[.ended], "卡片没开成")
    }

    /// 设置里的「投屏通知」也管卡片。
    func testSwitch() {
        let k = keeper()
        k.update(snap(.streaming))
        on = false
        XCTAssertFalse(k.update(snap(.streaming)))
        XCTAssertNil(board.card)
        on = true
        XCTAssertTrue(k.update(snap(.streaming)))
    }

    // MARK: 控制中心按钮

    func testControlFace() {
        XCTAssertEqual(CastControlFace(nil).text, "开始投屏")
        XCTAssertFalse(CastControlFace(snap(.ended)).isOn)
        XCTAssertEqual(CastControlFace(snap(.streaming)).text, "客厅")
        XCTAssertEqual(CastControlFace(snap(.streaming)).hint, "停止投屏")
        for p in [SessionPhase.connecting, .waitingConfirm, .reconnecting] { XCTAssertTrue(CastControlFace(snap(p)).isOn, "\(p) 时按一下也是停") }
    }

    func testControlReloadsOnlyWhenChanged() {
        let n = Locked(0)
        let r = CastControlRefresher { n.with { $0 += 1 } }
        r.update(nil)
        XCTAssertEqual(n.with { $0 }, 1, "刚打开总要叫一次，上次可能是被杀的")
        r.update(snap(.idle))
        XCTAssertEqual(n.with { $0 }, 1)
        r.update(snap(.connecting))
        r.update(snap(.waitingConfirm))
        for i in 0..<5 { r.update(snap(.streaming, fps: i)) }
        r.update(snap(.ended))
        XCTAssertEqual(n.with { $0 }, 4)
    }

    /// 两种投法按钮都看得到；写的那边没了，过一会儿就当没在投。
    func testCurrentFromEitherLane() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("card-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: dir) }
        let link = try CastLink(container: dir, group: "test"), t = Date()
        XCTAssertNil(link.current())
        link.writeInApp(snap(.streaming), now: t)
        XCTAssertEqual(link.current(now: t)?.tv, tv)
        XCTAssertNil(link.current(now: t + CastLink.staleAfter + 1))
        link.writeInApp(snap(.ended), now: t)
        XCTAssertNil(link.current(now: t))
        try link.writeSnapshot(snap(.reconnecting), now: t)
        XCTAssertEqual(link.current(now: t)?.phase, .reconnecting)
        XCTAssertNil(link.current(now: t + CastLink.staleAfter + 1))
        try link.writeSnapshot(snap(.ended), now: t)
        XCTAssertNil(link.current(now: t))
    }

    /// 写的那边没了，系统时间又往回调过：两种投法都照样过期，不会一直算在投。
    func testExpiresWhenClockGoesBack() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("card-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: dir) }
        let link = try CastLink(container: dir, group: "test"), t = Date()
        try link.writeSnapshot(snap(.streaming), now: t)
        XCTAssertEqual(link.current(now: t - 1)?.phase, .streaming, "只差一点不算")
        XCTAssertNil(link.current(now: t - 3600))
        XCTAssertEqual(link.readSnapshot(now: t - 3600)?.phase, .ended)
        link.writeInApp(snap(.streaming), now: t)
        XCTAssertNil(link.current(now: t - 3600))
    }
}
