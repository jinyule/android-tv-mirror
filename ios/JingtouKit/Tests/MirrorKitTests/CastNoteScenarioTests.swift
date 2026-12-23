@testable import MirrorKit
import XCTest

/// 按系统的规矩模拟通知中心（排着的到点才出来、同编号互相顶、用户能划掉），把投屏里的各种经过走一遍。
final class CastNoteScenarioTests: XCTestCase {
    private final class Center: NotePoster {
        struct Pending { var note: CastNote; var dueMs: Int64 }
        struct Box {
            var shown: [CastNote.Id: CastNote] = [:]
            var pending: [CastNote.Id: Pending] = [:]
            var adds = 0
            var allowed = true
            var nowMs: Int64 = 1_000_000
        }
        let s = Locked(Box())
        func post(_ n: CastNote, _ id: CastNote.Id, after: TimeInterval?, ifMissing: Bool, done: @escaping @Sendable (Bool) -> Void) {
            let ok: Bool = s.with {
                if ifMissing, $0.shown[id] != nil { return true }
                $0.adds += 1
                guard $0.allowed else { return false }
                if let a = after {
                    $0.pending[id] = Pending(note: n, dueMs: $0.nowMs + Int64(a * 1000))
                } else {
                    $0.pending[id] = nil
                    $0.shown[id] = n
                }
                return true
            }
            done(ok)
        }
        func remove(_ ids: [CastNote.Id], done: @escaping @Sendable () -> Void) {
            s.with { b in ids.forEach { b.shown[$0] = nil; b.pending[$0] = nil } }
            done()
        }
        /// 时间往前走，到点的排队通知出来。
        func pass(_ ms: Int64) {
            s.with { b in
                b.nowMs += ms
                for (id, p) in b.pending where p.dueMs <= b.nowMs {
                    b.shown[id] = p.note
                    b.pending[id] = nil
                }
            }
        }
        var shown: [CastNote.Id: CastNote] { s.with { $0.shown } }
        var pending: [CastNote.Id: CastNote] { s.with { $0.pending.mapValues(\.note) } }
        var adds: Int { s.with { $0.adds } }
    }

    private let center = Center()
    private let on = Locked(true)
    private let tv = TvRecord(id: "a", name: "电视", customName: "客厅", host: "tv.local", port: 1)
    private let tv2 = TvRecord(id: "b", name: "电视", customName: "卧室", host: "tv2.local", port: 1)

    private func notifier(_ host: CastNotifier.Host, other: Bool = false) -> CastNotifier {
        CastNotifier(host, poster: center, enabled: { [on] in on.with { $0 } }, otherCasting: { other }, now: { [center] in center.s.with { $0.nowMs } })
    }
    private func snap(_ phase: SessionPhase, _ code: String? = nil, tv: TvRecord? = nil, since: Date = Date(timeIntervalSince1970: 1)) -> SessionSnapshot {
        SessionSnapshot(phase: phase, tv: tv ?? self.tv, phaseSince: since, endCode: code, settings: CastSettings())
    }
    /// 会话每秒报一次，报 seconds 秒。
    private func run(_ n: CastNotifier, _ phase: SessionPhase, seconds: Int, tv: TvRecord? = nil) {
        for _ in 0..<seconds { center.pass(1000); n.update(snap(phase, tv: tv)) }
    }

    /// 用户在通知中心把「正在投到」划掉（或点「全部清除」）以后，回不回来。
    func testUserClearsCastingNote() {
        let n = notifier(.broadcastExtension)
        run(n, .streaming, seconds: 5)
        XCTAssertNotNil(center.shown[.casting])
        center.s.with { $0.shown[.casting] = nil } // 用户划掉
        run(n, .streaming, seconds: 600)
        XCTAssertNotNil(center.shown[.casting], "划掉以后要能回来")
        XCTAssertNotNil(center.pending[.ended])
    }

    /// 系统设置里把通知权限关了再开（关的时候系统会清掉已有的和排着的）。
    func testPermissionRevokedThenGranted() {
        let n = notifier(.broadcastExtension)
        run(n, .streaming, seconds: 5)
        center.s.with { $0.allowed = false; $0.shown = [:]; $0.pending = [:] }
        run(n, .streaming, seconds: 60)
        center.s.with { $0.allowed = true }
        run(n, .streaming, seconds: 60)
        XCTAssertNotNil(center.shown[.casting])
        XCTAssertNotNil(center.pending[.ended])
    }

    /// 一直没权限时，10 分钟里白发多少次。
    func testDeniedCost() {
        center.s.with { $0.allowed = false }
        let n = notifier(.broadcastExtension)
        run(n, .streaming, seconds: 600)
        XCTAssertLessThanOrEqual(center.adds, 60)
    }

    /// 有权限时 10 分钟的开销。
    func testAllowedCost() {
        let n = notifier(.broadcastExtension)
        run(n, .streaming, seconds: 600)
        XCTAssertLessThanOrEqual(center.adds, 31, "还在就不重发")
    }

    /// App 里的会话被挂起 90 秒（没人续期），之后接着投：那条到点出来的「中断了」还在不在。
    func testSuspendedThenResumed() {
        let n = notifier(.app)
        run(n, .streaming, seconds: 30)
        center.pass(90_000) // 进程被挂起，没人续
        let fired = center.shown[.ended]
        run(n, .reconnecting, seconds: 3)
        run(n, .streaming, seconds: 120)
        XCTAssertEqual(fired, .interrupted)
        XCTAssertNil(center.shown[.ended], "接着投了，「中断了」要撤掉")
        XCTAssertNotNil(center.pending[.ended])
        XCTAssertNotNil(center.shown[.casting])
    }

    /// iPad 27 上两条路同时存在。扩展正在投（从控制中心开始的），用户在 App 里点开始又在系统框里取消。
    func testAppCancelWhileExtensionCasting() {
        let ext = notifier(.broadcastExtension), app = notifier(.app, other: true)
        run(ext, .streaming, seconds: 5)
        app.update(snap(.ended, "cancelled", since: Date()))
        XCTAssertNotNil(center.shown[.casting])
        XCTAssertNotNil(center.pending[.ended])
    }

    /// 各种正常变化会不会误出「中断了」。
    func testNormalFlowsNeverFireInterrupted() {
        let n = notifier(.broadcastExtension)
        var bad: [String] = []
        func check(_ what: String) { if center.shown[.ended] == .interrupted { bad.append(what) } }
        run(n, .connecting, seconds: 2); check("连接")
        run(n, .waitingConfirm, seconds: 120); check("等确认 2 分钟")
        run(n, .streaming, seconds: 300); check("静止 5 分钟")
        run(n, .reconnecting, seconds: 30); check("重连 30 秒")
        run(n, .streaming, seconds: 10, tv: tv2); check("换电视")
        XCTAssertEqual(center.shown[.casting]?.title, "正在投到「卧室」")
        n.update(snap(.ended, "stopped", since: Date()))
        center.pass(120_000); check("正常停止后 2 分钟")
        XCTAssertEqual(bad, [])
        XCTAssertTrue(center.shown.isEmpty)
    }

    /// 等确认时扩展被杀，60 秒后说的话对不对；之后从控制中心开始新的一次，旧的清不清。
    func testKilledThenNextCast() {
        let a = notifier(.broadcastExtension)
        run(a, .streaming, seconds: 30)
        center.pass(61_000) // 被杀
        XCTAssertEqual(center.shown[.ended], .interrupted)
        let b = notifier(.broadcastExtension)
        run(b, .connecting, seconds: 1)
        run(b, .waitingConfirm, seconds: 20)
        XCTAssertTrue(center.shown.isEmpty, "上一次的都清掉")
    }
}
