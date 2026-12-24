@testable import MirrorKit
import XCTest

final class CastNotificationsTests: XCTestCase {
    /// 记下现在有哪些通知。
    private final class FakePoster: NotePoster {
        struct Box { var shown: [CastNote.Id: CastNote] = [:]; var pending: [CastNote.Id: CastNote] = [:]; var posts: [CastNote] = []; var allowed = true }
        let s = Locked(Box())
        func post(_ n: CastNote, _ id: CastNote.Id, after: TimeInterval?, ifMissing: Bool, done: @escaping @Sendable (Bool) -> Void) {
            let ok: Bool = s.with {
                if ifMissing, $0.shown[id] != nil { return true }
                $0.posts.append(n)
                guard $0.allowed else { return false }
                $0.pending[id] = after == nil ? nil : n
                if after == nil { $0.shown[id] = n }
                return true
            }
            done(ok)
        }
        func remove(_ ids: [CastNote.Id], done: @escaping @Sendable () -> Void) {
            s.with { b in ids.forEach { b.shown[$0] = nil; b.pending[$0] = nil } }
            done()
        }
    }

    private let poster = FakePoster()
    private let clock = Locked<Int64>(1_000_000)
    private let on = Locked(true)
    private let tv = TvRecord(id: "a", name: "电视", customName: "客厅", host: "tv.local", port: 1)

    private func notifier() -> CastNotifier {
        CastNotifier(poster: poster, enabled: { [on] in on.with { $0 } }, now: { [clock] in clock.with { $0 } })
    }
    private func snap(_ phase: SessionPhase, _ code: String? = nil, mode: CastMode = .lowLatency) -> SessionSnapshot {
        SessionSnapshot(phase: phase, tv: tv, endCode: code, settings: CastSettings(mode: mode))
    }
    private var shown: [CastNote.Id: CastNote] { poster.s.with { $0.shown } }
    private var pending: [CastNote.Id: CastNote] { poster.s.with { $0.pending } }
    private var count: Int { poster.s.with { $0.posts.count } }
    private func pass(_ ms: Int64) { clock.with { $0 += ms } }

    /// 实时卡片在的时候不放「正在投到」，两份一样的内容只留一份；卡片没了马上由通知接着说。
    func testCardReplacesCastingNote() {
        let n = notifier()
        n.update(snap(.connecting), onCard: true)
        n.update(snap(.streaming), onCard: true)
        XCTAssertNil(shown[.casting])
        XCTAssertNil(pending[.ended], "被系统杀掉由过期的卡片说，不另排一条")
        pass(1000)
        n.update(snap(.streaming), onCard: false)
        XCTAssertNotNil(shown[.casting])
        XCTAssertNotNil(pending[.ended], "卡片没了马上排上")
        pass(1000)
        n.update(snap(.streaming), onCard: true)
        XCTAssertNil(shown[.casting], "先有通知、后来才开成卡片的，收掉通知")
        XCTAssertNil(pending[.ended], "排着的「中断了」也收掉")
        n.update(snap(.ended, "tv_exit"), onCard: false)
        XCTAssertNotNil(shown[.ended])
    }

    /// 「网络有点慢」：该弹才弹，每次投屏每条一回；答了、换了模式、停了都撤掉。
    func testSlowNote() {
        let n = notifier()
        func at(_ phase: SessionPhase, _ a: SlowAdvice?) {
            var x = snap(phase)
            x.slowAdvice = a
            n.update(x, onCard: true)
        }
        at(.streaming, nil)
        XCTAssertNil(shown[.tip])
        at(.streaming, SlowAdvice(tip: .quality, popup: 1))
        XCTAssertEqual(shown[.tip], .slow(.quality))
        let before = count
        at(.streaming, SlowAdvice(tip: .quality, popup: 1))
        XCTAssertEqual(count, before, "同一回不重发")
        at(.reconnecting, nil)
        XCTAssertNil(shown[.tip])
        at(.streaming, SlowAdvice(tip: .quality, popup: 1))
        XCTAssertNil(shown[.tip], "断线回来只有卡片")
        at(.streaming, SlowAdvice(tip: .res720, popup: 2))
        XCTAssertEqual(shown[.tip], .slow(.res720))
        at(.ended, nil)
        XCTAssertNil(shown[.tip])
        // 下一次投屏从头数
        at(.streaming, SlowAdvice(tip: .quality, popup: 1))
        XCTAssertEqual(shown[.tip], .slow(.quality))
    }

    func testCastingNote() {
        let n = notifier()
        n.update(snap(.connecting))
        n.update(snap(.waitingConfirm))
        XCTAssertTrue(shown.isEmpty, "接上以后才放")
        n.update(snap(.streaming))
        XCTAssertEqual(shown[.casting], CastNote(title: "正在投屏", body: "客厅 · 跟手模式", switchTo: .quality))
        // 每秒一次的快照、断线重连都不重发
        let before = count
        for _ in 0..<10 { pass(1000); n.update(snap(.streaming)) }
        n.update(snap(.reconnecting))
        n.update(snap(.streaming))
        XCTAssertEqual(count, before)
        n.update(snap(.streaming, mode: .quality))
        XCTAssertEqual(shown[.casting]?.switchTo, .lowLatency)
        XCTAssertEqual(shown[.casting]?.body, "客厅 · 观影模式")
        n.update(snap(.ended, "stopped"))
        XCTAssertTrue(shown.isEmpty && pending.isEmpty, "自己停的什么都不留")
    }

    /// 扩展被杀时来不及说话：一直排着一条，活着就往后推。
    func testInterruptedStaysArmed() {
        let n = notifier()
        n.update(snap(.streaming))
        XCTAssertEqual(pending, [.ended: .interrupted])
        let before = count
        for _ in 0..<60 { pass(1000); n.update(snap(.streaming)) }
        XCTAssertEqual(count - before, 3)
        XCTAssertLessThan(CastNotifier.renewMs * 2, CastNotifier.deadAfterMs)
        n.update(snap(.ended, "reconnect_failed"))
        XCTAssertEqual(shown, [.ended: CastNote(title: "投屏已结束", body: "断线后 30 秒没能重连")])
        XCTAssertTrue(pending.isEmpty)
    }

    func testEndedOnceAndClearedByNextCast() {
        let n = notifier(), end = snap(.ended, "user")
        n.update(snap(.streaming))
        n.update(end)
        XCTAssertEqual(shown[.ended]?.body, "电视「客厅」结束了投屏")
        let before = count
        n.update(end)
        XCTAssertEqual(count, before)
        n.update(snap(.connecting))
        XCTAssertNil(shown[.ended])
    }

    /// 用户自己停的，两种方式都不发，投屏中的那条和排着的也都收走；锁屏、系统停、出错照旧发。
    func testWhoStopped() {
        for (code, sent) in [("stopped", false), ("cancelled", false), ("projection_stopped", false), ("system_stopped", true),
                             ("screen_off", true), ("encoder_error", true), ("timeout_unreachable", true)] {
            let n = notifier()
            n.update(snap(.streaming))
            XCTAssertNotNil(shown[.casting])
            n.update(snap(.ended, code))
            XCTAssertEqual(Array(shown.keys), sent ? [.ended] : [], code)
            XCTAssertTrue(pending.isEmpty, code)
        }
        XCTAssertEqual(CastNote.ended(snap(.denied, "怪的"))?.body, "电视拒绝了连接")
        XCTAssertNil(CastNote.ended(snap(.idle)))
    }

    /// 没授权：隔一阵才再试；投到一半允许了，能补上。
    func testNotAllowedThenAllowed() {
        poster.s.with { $0.allowed = false }
        let n = notifier()
        for _ in 0..<10 { n.update(snap(.streaming)); pass(1000) }
        XCTAssertEqual(count, 2)
        poster.s.with { $0.allowed = true }
        pass(CastNotifier.renewMs)
        n.update(snap(.streaming))
        XCTAssertNotNil(shown[.casting])
        n.flush()
    }

    func testSwitchedOff() {
        let n = notifier()
        n.update(snap(.streaming))
        on.with { $0 = false }
        n.update(snap(.streaming))
        XCTAssertTrue(shown.isEmpty && pending.isEmpty)
        let before = count
        n.update(snap(.ended, "reconnect_failed"))
        n.update(snap(.streaming))
        XCTAssertEqual(count, before)
        on.with { $0 = true }
        n.update(snap(.streaming))
        XCTAssertNotNil(shown[.casting])
        XCTAssertNotNil(pending[.ended])
    }

    func testActionIds() {
        for a in [CastNotificationAction.stop, .setMode(.quality), .setMode(.lowLatency)] {
            XCTAssertEqual(CastNotificationCenter.action(CastNotificationCenter.actionId(a)), a)
        }
        XCTAssertNil(CastNotificationCenter.action("com.apple.UNNotificationDefaultActionIdentifier"))
    }

    /// 动作经通道交给扩展；扩展不在了就不留指令。
    func testActionsThroughLink() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("note-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: dir) }
        let link = try CastLink(container: dir, group: "test.\(UUID().uuidString)")
        let store = TvStore(directory: dir, secrets: NoSecrets(), signal: "test.\(UUID().uuidString)")
        link.perform(.stop, store: store)
        XCTAssertEqual(link.takeCommands(), [])
        // 正在用 720p（只管这次），存着的是 1080p：切模式不能把两边混了
        let using = CastSettings(maxHeight: 720)
        try link.writeSnapshot(SessionSnapshot(phase: .streaming, tv: tv, settings: using))
        link.perform(.setMode(.quality), store: store)
        link.perform(.answerSlow(.quality, accept: true), store: store)
        XCTAssertEqual(link.takeCommands().last, .answerSlow(.quality, accept: true))
        link.perform(.setMode(.quality), store: store)
        link.perform(.stop, store: store)
        XCTAssertEqual(link.takeCommands(), [.settings(CastSettings(mode: .quality, maxHeight: 720)), .stop])
        XCTAssertEqual(store.settings, CastSettings(mode: .quality))
        try link.writeSnapshot(SessionSnapshot(phase: .streaming, tv: tv), now: Date(timeIntervalSinceNow: -CastLink.staleAfter - 1))
        link.perform(.stop, store: store)
        XCTAssertEqual(link.takeCommands(), [])
    }
}
