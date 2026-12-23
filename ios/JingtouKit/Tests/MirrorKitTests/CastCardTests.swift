@testable import MirrorKit
import XCTest

/// 实时卡片和控制中心按钮：什么时候开、换、收，写什么。
@MainActor
final class CastCardTests: XCTestCase {
    private final class FakeBoard: CastCardBoard {
        var card: CastCardState?
        var staleAt: Date?
        var canOpen = true
        var opens = 0, updates = 0, closes = 0
        var isShowing: Bool { card != nil }

        func open(_ s: CastCardState, staleAt: Date) -> Bool {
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

    private let board = FakeBoard()
    private var time = Date(timeIntervalSince1970: 1_000_000)
    private var on = true
    private let tv = TvRecord(id: "a", name: "电视", customName: "客厅", host: "tv.local", port: 1)

    private func keeper() -> CastCardKeeper { CastCardKeeper(board: board, enabled: { self.on }, now: { self.time }) }
    private func snap(_ phase: SessionPhase, mode: CastMode = .lowLatency, fps: Int? = nil) -> SessionSnapshot {
        SessionSnapshot(phase: phase, tv: tv, settings: CastSettings(mode: mode), fps: fps)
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
        XCTAssertEqual(board.card?.title, "正在连接客厅")
        XCTAssertNil(board.card?.switchTo, "还没投上，没有换模式")
        k.update(snap(.waitingConfirm))
        XCTAssertEqual(board.card?.detail, "在客厅上按「确认」")
        k.update(snap(.streaming))
        XCTAssertEqual(board.card?.title, "正在投到客厅")
        XCTAssertEqual(board.card?.switchTo, .quality)
        k.update(snap(.streaming, mode: .quality))
        XCTAssertEqual(board.card?.detail, "观影模式")
        XCTAssertEqual(board.card?.switchTo, .lowLatency)
        k.update(snap(.reconnecting, mode: .quality))
        XCTAssertEqual(board.card?.title, "连接断了，正在重连")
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

    /// 镜投已经不在前台时开不成，隔一阵再试，不是每秒都去要。
    func testRetriesOpening() {
        let k = keeper()
        board.canOpen = false
        XCTAssertFalse(k.update(snap(.connecting)))
        board.canOpen = true
        time += 5
        XCTAssertFalse(k.update(snap(.streaming)))
        time += 20
        XCTAssertTrue(k.update(snap(.streaming)))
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
        XCTAssertEqual(CastControlFace(snap(.streaming)).text, "正在投到客厅")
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
}
