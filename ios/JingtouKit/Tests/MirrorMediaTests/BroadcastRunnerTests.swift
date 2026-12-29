import XCTest
@testable import MirrorMedia

final class BroadcastRunnerTests: XCTestCase {
    private final class FakeSession: BroadcastSession, @unchecked Sendable {
        let lock = NSLock()
        var snap = SessionSnapshot()
        var log: [String] = []
        var startedWith: CastRequest?
        /// 收到停止以后多快真的结束；nil = 一直不结束。
        var stopsAfter: Double? = 0
        var onChange: (SessionSnapshot) -> Void = { _ in }
        var snapshot: SessionSnapshot { lock.withLock { snap } }
        func start() { lock.withLock { log.append("start"); snap.phase = .streaming }; onChange(snapshot) }
        func stop(_ reason: String) {
            lock.withLock { log.append("stop " + reason) }
            if let s = stopsAfter { DispatchQueue.global().asyncAfter(deadline: .now() + s) { self.end(reason) } }
        }
        func end(_ code: String) { lock.withLock { snap.phase = .ended; snap.endCode = code }; onChange(snapshot) }
        func update(settings s: CastSettings) { lock.withLock { log.append("fit " + s.fit.rawValue); snap.settings = s }; onChange(snapshot) }
        func waitUntilEnded(timeout: TimeInterval) -> Bool {
            let end = Date().addingTimeInterval(timeout)
            while snapshot.phase != .ended, Date() < end { usleep(5000) }
            return snapshot.phase == .ended
        }
        func switchTv(to tv: TvRecord) { lock.withLock { log.append("tv " + tv.name) } }
        func answerSlow(_ t: SlowTip, accept: Bool) { lock.withLock { log.append("slow \(t.rawValue) \(accept)") } }
    }

    private final class FakeNotes: BroadcastNotifier, @unchecked Sendable {
        let lock = NSLock()
        var log: [String] = []
        func update(_ s: SessionSnapshot) { lock.withLock { log.append(s.phase == .ended ? "结束 " + (s.endCode ?? "") : "\(s.phase)") } }
        func flush(timeout: TimeInterval) { lock.withLock { log.append("送完") } }
        var last: [String] { lock.withLock { Array(log.suffix(2)) } }
    }

    private let notes = FakeNotes()
    private var dir: URL!
    private var app: CastLink!
    private var runner: BroadcastRunner!
    private let session = FakeSession()
    private final class Stored: @unchecked Sendable { var value = CastSettings() }
    private let stored = Stored()
    private let lock = NSLock()
    private var finished: [String?] = []
    private let tv = TvRecord(id: "a", name: "客厅", host: "tv.local", port: 1)

    override func setUpWithError() throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("runner-\(UUID().uuidString)")
        let group = "test.\(UUID().uuidString)"
        app = try CastLink(container: dir, group: group)
        runner = BroadcastRunner(link: try CastLink(container: dir, group: group), settings: { [stored] in stored.value }, notifier: notes,
                                 makeSession: { [session] r, _, changed in
                                     session.lock.withLock { session.startedWith = r }
                                     session.onChange = changed
                                     return session
                                 },
                                 finish: { [weak self] t in self?.lock.withLock { self?.finished.append(t) } })
    }

    override func tearDown() { try? FileManager.default.removeItem(at: dir) }

    private func wait(_ what: String, _ ok: () -> Bool) {
        let end = Date().addingTimeInterval(2.5)
        while !ok(), Date() < end { usleep(5000) }
        XCTAssertTrue(ok(), what)
    }

    private var messages: [String?] { lock.withLock { finished } }

    func testNoTarget() {
        runner.start()
        wait("要提示先选电视") { messages.first??.contains("还没选电视") == true }
    }

    func testCommandsSnapshotsAndQuietStop() throws {
        try app.writeRequest(CastRequest(tv: tv, settings: CastSettings()))
        runner.start()
        wait("快照写出来") { app.readSnapshot()?.phase == .streaming }
        try app.send(.settings(CastSettings(fit: .cover)))
        try app.send(.switchTv(tv))
        wait("设置写回快照") { app.readSnapshot()?.settings.fit == .cover }
        try app.send(.stop)
        wait("停了") { messages.count == 1 }
        XCTAssertNil(messages[0]) // 自己停的不弹窗
        XCTAssertEqual(app.readSnapshot()?.endCode, "stopped")
        XCTAssertEqual(session.log, ["start", "fit cover", "tv 客厅", "stop stopped"])
        runner.systemFinished() // 系统随后还会叫一次，不能再来一遍
        XCTAssertEqual(messages.count, 1)
    }

    /// 不经 App、直接从控制中心开始：上次剩下的指令不执行，设置用现在存着的。
    func testStartFromControlCenter() throws {
        try app.writeRequest(CastRequest(tv: tv, settings: CastSettings(fit: .cover)))
        try app.send(.stop)
        try app.send(.settings(CastSettings(fit: .cover)))
        stored.value = CastSettings(fit: .stretch, maxHeight: 720)
        runner.start()
        wait("开始") { app.readSnapshot()?.phase == .streaming }
        usleep(200_000)
        XCTAssertEqual(session.lock.withLock { session.log }, ["start"])
        XCTAssertEqual(session.startedWith?.settings, stored.value)
        XCTAssertEqual(session.startedWith?.tv.id, tv.id)
        try app.send(.stop) // 开始以后发的照样管用
        wait("停了") { messages.count == 1 }
    }

    /// 请求读不懂（比如旧版本写的）和没选过电视一样处理。
    func testBrokenRequest() throws {
        try app.writeRequest(CastRequest(tv: tv, settings: CastSettings()))
        try Data("{}".utf8).write(to: dir.appendingPathComponent("CastLink/request.json"))
        runner.start()
        wait("要提示先选电视") { messages.first??.contains("还没选电视") == true }
    }

    /// 选好的电视删掉了，App 会清掉请求。
    func testDeletedTv() throws {
        try app.writeRequest(CastRequest(tv: tv, settings: CastSettings()))
        app.clearRequest()
        runner.start()
        wait("要提示先选电视") { messages.first??.contains("还没选电视") == true }
        XCTAssertEqual(session.log, [])
    }

    /// App 里正在投时又从控制中心开直播：说明白再退出，不投第二路，也不动 App 那一路的快照和通知。
    func testRefusedWhileCastingInApp() throws {
        try app.writeRequest(CastRequest(tv: tv, settings: CastSettings()))
        app.writeInApp(SessionSnapshot(phase: .streaming))
        runner.start(inAppGrace: 0.3)
        wait("要说已经在投") { messages.first??.contains("已经在投屏了") == true }
        runner.systemFinished()
        usleep(300_000)
        XCTAssertEqual(messages.count, 1)
        XCTAssertEqual(session.log, [])
        XCTAssertEqual(notes.log, [])
        XCTAssertNil(app.readSnapshot())
    }

    /// 系统开直播时把 App 的采集停了：App 一让出来就接着投。
    func testTakesOverWhenInAppStops() throws {
        try app.writeRequest(CastRequest(tv: tv, settings: CastSettings()))
        app.writeInApp(SessionSnapshot(phase: .streaming))
        runner.start(inAppGrace: 2)
        usleep(300_000)
        XCTAssertEqual(session.log, [])
        app.writeInApp(nil)
        wait("接着投") { app.readSnapshot()?.phase == .streaming }
        XCTAssertEqual(messages.count, 0)
    }

    /// 还在等的时候用户停了直播，之后不能又自己开起来。
    func testStoppedWhileWaitingForInApp() throws {
        try app.writeRequest(CastRequest(tv: tv, settings: CastSettings()))
        app.writeInApp(SessionSnapshot(phase: .streaming))
        runner.start(inAppGrace: 2)
        usleep(150_000)
        runner.systemFinished()
        app.writeInApp(nil)
        usleep(400_000)
        XCTAssertEqual(session.log, [])
        XCTAssertEqual(messages.count, 0)
    }

    func testOnlyCandidateSaveFailureReachesAppAndAlertOnce() throws {
        try app.writeRequest(CastRequest(tv: tv, settings: CastSettings()))
        runner.start()
        wait("开始") { app.readSnapshot()?.phase == .streaming }
        session.end("trust_save_failed")
        session.end("tv_exit")
        wait("结束提示") { !messages.isEmpty }
        runner.systemFinished()
        XCTAssertEqual(app.readSnapshot()?.endCode, "trust_save_failed")
        XCTAssertEqual(notes.last, ["结束 trust_save_failed", "送完"])
        XCTAssertEqual(messages, ["本机没能保存投屏授权。请解锁设备，检查可用存储空间，然后回到「镜投」重试。"])
    }

    func testTvEndsWithReason() throws {
        try app.writeRequest(CastRequest(tv: tv, settings: CastSettings()))
        runner.start()
        wait("开始") { app.readSnapshot()?.phase == .streaming }
        session.end("replaced")
        wait("说清楚原因") { messages.first??.contains("另一台设备") == true }
        XCTAssertEqual(notes.last, ["结束 replaced", "送完"]) // 先送完通知再结束，不然进程就没了
    }

    func testSystemStopWaitsForGoodbyeButNotForever() throws {
        for (after, limit) in [(0.1 as Double?, 0.6), (nil, 0.6)] {
            session.stopsAfter = after
            session.lock.withLock { session.snap = SessionSnapshot() }
            try app.writeRequest(CastRequest(tv: tv, settings: CastSettings()))
            let r = BroadcastRunner(link: try CastLink(container: dir, group: "x.\(UUID().uuidString)"), settings: { CastSettings() }, notifier: notes, makeSession: { [session] _, _, changed in session.onChange = changed; return session }, finish: { _ in })
            r.start()
            wait("开始") { app.readSnapshot()?.phase == .streaming }
            let t = Date()
            r.systemFinished(maxWait: 0.4)
            XCTAssertLessThan(Date().timeIntervalSince(t), limit)
            XCTAssertEqual(app.readSnapshot()?.phase, .ended)
            XCTAssertEqual(app.readSnapshot()?.endCode, "projection_stopped")
            XCTAssertEqual(notes.last, ["结束 projection_stopped", "送完"])
        }
    }
}
