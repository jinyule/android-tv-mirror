import XCTest
@testable import MirrorKit

final class CastLinkTests: XCTestCase {
    private var dir: URL!
    private var app: CastLink!
    private var ext: CastLink!
    private let tv = TvRecord(id: "a", name: "客厅", host: "tv.local", port: 1)

    override func setUpWithError() throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("castlink-\(UUID().uuidString)")
        let group = "test.\(UUID().uuidString)"
        app = try CastLink(container: dir, group: group)
        ext = try CastLink(container: dir, group: group)
    }

    override func tearDown() { try? FileManager.default.removeItem(at: dir) }

    func testRequestAndCommandsInOrder() throws {
        let req = CastRequest(tv: tv, settings: CastSettings(maxHeight: 720))
        try app.writeRequest(req)
        XCTAssertEqual(ext.readRequest()?.tv, tv)
        XCTAssertEqual(ext.readRequest()?.settings.maxHeight, 720)

        try app.send(.settings(CastSettings(fit: .cover)))
        try app.send(.switchTv(tv))
        try app.send(.stop)
        XCTAssertEqual(ext.takeCommands(), [.settings(CastSettings(fit: .cover)), .switchTv(tv), .stop])
        XCTAssertEqual(ext.takeCommands(), [])
    }

    /// 上一次剩下的停止指令不能把新的一次投屏停掉。
    func testNewRequestDropsOldCommands() throws {
        try app.send(.stop)
        try app.writeRequest(CastRequest(tv: tv, settings: CastSettings()))
        XCTAssertEqual(ext.takeCommands(), [])
        app.clearRequest()
        XCTAssertNil(ext.readRequest())
    }

    func testStaleSnapshotBecomesEnded() throws {
        let t = Date()
        try ext.writeSnapshot(SessionSnapshot(phase: .streaming, tv: tv), now: t)
        XCTAssertEqual(app.readSnapshot(now: t.addingTimeInterval(2))?.phase, .streaming)
        let dead = app.readSnapshot(now: t.addingTimeInterval(CastLink.staleAfter + 1))
        XCTAssertEqual(dead?.phase, .ended)
        XCTAssertEqual(dead?.endCode, "projection_stopped")

        // 已经结束的不改原因。
        try ext.writeSnapshot(SessionSnapshot(phase: .ended, endCode: "user"), now: t)
        XCTAssertEqual(app.readSnapshot(now: t.addingTimeInterval(60))?.endCode, "user")
        app.clearSnapshot()
        XCTAssertNil(app.readSnapshot())
    }

    func testSignals() throws {
        let got = expectation(description: "收到指令通知")
        let o = ext.observe(.command) { got.fulfill() }
        XCTAssertNotNil(o)
        try app.send(.stop)
        wait(for: [got], timeout: 2)
    }
}
