@testable import MirrorKit
import XCTest

final class CastLanesTests: XCTestCase {
    private let tv = TvRecord(id: "a", name: "客厅", host: "tv.local", port: 1)
    private func snap(_ p: SessionPhase, _ code: String? = nil) -> SessionSnapshot { SessionSnapshot(phase: p, tv: tv, endCode: code) }

    /// 平时在 App 里投，这次从控制中心开：扩展写的快照要显示，指令要发给它，结束后要有结果。
    func testBroadcastSeenWhateverTheWay() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("lanes-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: dir) }
        let ext = try CastLink(container: dir, group: "test.\(UUID().uuidString)"), app = ext
        var lanes = CastLanes()
        try ext.writeSnapshot(snap(.streaming))
        XCTAssertTrue(lanes.report(try XCTUnwrap(app.readSnapshot()), from: .broadcast))
        XCTAssertEqual(lanes.owner, .broadcast)
        try ext.writeSnapshot(snap(.ended, "user"))
        XCTAssertTrue(lanes.report(try XCTUnwrap(app.readSnapshot()), from: .broadcast))
        XCTAssertNil(lanes.owner)
    }

    func testOnlyTheRunningLaneIsShown() {
        var lanes = CastLanes()
        XCTAssertTrue(lanes.report(snap(.connecting), from: .inApp))
        XCTAssertFalse(lanes.report(snap(.ended, "user"), from: .broadcast))
        XCTAssertFalse(lanes.report(snap(.streaming), from: .broadcast))
        XCTAssertTrue(lanes.report(snap(.streaming), from: .inApp))
        XCTAssertEqual(lanes.owner, .inApp)
        // 这一路完了，另一路要是还在投，下一份快照就接上
        XCTAssertTrue(lanes.report(snap(.ended, "projection_stopped"), from: .inApp))
        XCTAssertTrue(lanes.report(snap(.streaming), from: .broadcast))
        XCTAssertEqual(lanes.owner, .broadcast)
        // 还没连电视就取消的，不能盖掉正在投的
        XCTAssertFalse(lanes.report(snap(.ended, "cancelled"), from: .inApp))
        XCTAssertEqual(lanes.owner, .broadcast)
    }

    func testInAppMarkGoesStale() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("lanes-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: dir) }
        let link = try CastLink(container: dir, group: "test"), t = Date()
        XCTAssertFalse(link.isInAppCasting())
        link.writeInApp(SessionSnapshot(phase: .streaming), now: t)
        XCTAssertTrue(link.isInAppCasting(now: t.addingTimeInterval(2)))
        XCTAssertFalse(link.isInAppCasting(now: t.addingTimeInterval(CastLink.staleAfter + 1)))
        link.writeInApp(nil)
        XCTAssertFalse(link.isInAppCasting(now: t))
    }
}
