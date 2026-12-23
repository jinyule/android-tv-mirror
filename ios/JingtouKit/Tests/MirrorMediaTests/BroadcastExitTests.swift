@testable import MirrorKit
@testable import MirrorMedia
import XCTest

/// 扩展退出前等通知，系统那头不回话时会卡多久。用真的 CastNotifier，通知中心换成不回话的。
final class BroadcastExitTests: XCTestCase {
    /// 回调永远不来。
    private final class Silent: NotePoster {
        func post(_ n: CastNote, _ id: CastNote.Id, after: TimeInterval?, ifMissing: Bool, done: @escaping @Sendable (Bool) -> Void) {}
        func remove(_ ids: [CastNote.Id], done: @escaping @Sendable () -> Void) {}
    }

    /// 撤通知要 0.15 秒才办完。
    private final class Slow: NotePoster {
        let removed = Locked(0)
        func post(_ n: CastNote, _ id: CastNote.Id, after: TimeInterval?, ifMissing: Bool, done: @escaping @Sendable (Bool) -> Void) { done(true) }
        func remove(_ ids: [CastNote.Id], done: @escaping @Sendable () -> Void) {
            DispatchQueue.global().asyncAfter(deadline: .now() + 0.15) { [removed] in
                removed.with { $0 += 1 }
                done()
            }
        }
    }

    private final class FakeSession: BroadcastSession, @unchecked Sendable {
        let lock = NSLock()
        var snap = SessionSnapshot()
        var stopsAfter: Double? = 0
        var onChange: (SessionSnapshot) -> Void = { _ in }
        var snapshot: SessionSnapshot { lock.withLock { snap } }
        func start() { lock.withLock { snap.phase = .streaming }; onChange(snapshot) }
        func stop(_ reason: String) {
            if let s = stopsAfter { DispatchQueue.global().asyncAfter(deadline: .now() + s) { self.end(reason) } }
        }
        func end(_ code: String) { lock.withLock { snap.phase = .ended; snap.endCode = code; snap.phaseSince = Date() }; onChange(snapshot) }
        func update(settings s: CastSettings) {}
        func waitUntilEnded(timeout: TimeInterval) -> Bool {
            let end = Date().addingTimeInterval(timeout)
            while snapshot.phase != .ended, Date() < end { usleep(2000) }
            return snapshot.phase == .ended
        }
        func switchTv(to tv: TvRecord) {}
        func answerSlow(_ tip: SlowTip, accept: Bool) {}
    }

    private func make(_ session: FakeSession, finished: Locked<Date?>, poster: NotePoster = Silent()) throws -> (BroadcastRunner, CastLink, URL) {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("rc-\(UUID().uuidString)")
        let group = "test.\(UUID().uuidString)"
        let app = try CastLink(container: dir, group: group)
        try app.writeRequest(CastRequest(tv: TvRecord(id: "a", name: "客厅", host: "tv.local", port: 1), settings: CastSettings()))
        let notifier = CastNotifier(poster: poster, enabled: { true })
        let r = BroadcastRunner(link: try CastLink(container: dir, group: group), settings: { CastSettings() }, notifier: notifier,
                                makeSession: { _, _, changed in session.onChange = changed; return session },
                                finish: { _ in finished.with { $0 = Date() } })
        r.start()
        let end = Date().addingTimeInterval(2)
        while app.readSnapshot()?.phase != .streaming, Date() < end { usleep(2000) }
        return (r, app, dir)
    }

    func testExitTimes() throws {
        // 1：电视结束了投屏（带原因），通知中心不回话
        do {
            let s = FakeSession(), fin = Locked<Date?>(nil)
            let (r, _, dir) = try make(s, finished: fin)
            defer { try? FileManager.default.removeItem(at: dir) }
            let t = Date()
            s.end("replaced")
            while fin.with({ $0 }) == nil, Date().timeIntervalSince(t) < 5 { usleep(2000) }
                XCTAssertLessThan(try XCTUnwrap(fin.with { $0 }).timeIntervalSince(t), 1)
            _ = r
        }
        // 2：用户在系统界面停，会话 0.9 秒才收完尾，通知中心不回话
        for after in [0.0, 0.9, nil] as [Double?] {
            let s = FakeSession(), fin = Locked<Date?>(nil)
            s.stopsAfter = after
            let (r, app, dir) = try make(s, finished: fin)
            defer { try? FileManager.default.removeItem(at: dir) }
            let t = Date()
            r.systemFinished()
                XCTAssertLessThan(Date().timeIntervalSince(t), 1.8)
            XCTAssertEqual(app.readSnapshot()?.phase, .ended)
        }
    }

    /// 用户自己停的没有要发的，只有要撤的：也要等撤完再返回，不然「正在投到」会留着，过后还误报「中断了」。
    func testUserStopWaitsForRemoval() throws {
        let s = FakeSession(), fin = Locked<Date?>(nil), slow = Slow()
        let (r, _, dir) = try make(s, finished: fin, poster: slow)
        defer { try? FileManager.default.removeItem(at: dir) }
        usleep(250_000)
        let before = slow.removed.with { $0 }
        r.systemFinished()
        XCTAssertEqual(slow.removed.with { $0 }, before + 2)
    }
}
