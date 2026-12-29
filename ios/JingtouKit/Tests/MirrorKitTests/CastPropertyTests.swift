import PropertySupport
import XCTest
@testable import MirrorKit

final class CastPropertyTests: XCTestCase {
    private let a = TvRecord(id: "a", name: "客厅", host: "tv.local", port: 1)
    private let b = TvRecord(id: "b", name: "书房", host: "tv.local", port: 2)

    // 9a4b730e、708bd73a：系统时钟双向跳变；新请求隔离上次没取走的指令。
    func testExpiryAndRequestGenerations() throws {
        enum Action: CaseIterable { case request, stop, change, drain }
        try forAll(4...12, draw: { ($0.pick(Action.allCases), $0.pick([-6, -5, 0, 5, 6]), $0.int(0...3)) }) { events in
            let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            defer { try? FileManager.default.removeItem(at: dir) }
            let app = try CastLink(container: dir, group: dir.lastPathComponent)
            let ext = try CastLink(container: dir, group: dir.lastPathComponent)
            let now = Date(timeIntervalSince1970: 1_800_000_000)
            var pending: [CastCommand] = []
            for (action, age, phase) in events {
                switch action {
                case .request:
                    let request = CastRequest(tv: phase % 2 == 0 ? a : b, settings: CastSettings(), createdAt: now)
                    try app.writeRequest(request)
                    if ext.readRequest() != request { return "请求往返" }
                    pending.removeAll()
                case .stop: try app.send(.stop); pending.append(.stop)
                case .change: try app.send(.switchTv(b)); pending.append(.switchTv(b))
                case .drain:
                    if ext.takeCommands() != pending || !ext.takeCommands().isEmpty { return "旧代指令泄漏、乱序或重复" }
                    pending.removeAll()
                }
                let p: SessionPhase = [.connecting, .waitingConfirm, .streaming, .reconnecting][phase]
                let snap = SessionSnapshot(phase: p, tv: a, phaseSince: now, switchingTo: b)
                try ext.writeSnapshot(snap, now: now)
                app.writeInApp(snap, now: now)
                let read = now.addingTimeInterval(Double(age)), live = abs(age) <= 5
                guard ext.isInAppCasting(now: read) == live, let got = app.readSnapshot(now: read) else { return "存活期" }
                if live {
                    if got != snap { return "有效快照变化" }
                } else if got.phase != .ended || got.endCode != "projection_stopped" || got.switchingTo != nil || app.current(now: read) != nil {
                    return "过期仍占用或残留切换"
                }
            }
            return ext.takeCommands() == pending ? nil : "末轮指令错误"
        }
    }

    // 945bd858、fe425337：一路占用期间另一条不能覆盖，切换候选不改变选中。
    func testLaneOwnershipAndSelection() throws {
        try forAll(draw: { ($0.int(0...6), $0.pick([CastLanes.Lane.inApp, .broadcast]), $0.int(0...1)) }) { trace in
            let phases: [SessionPhase] = [.idle, .ended, .denied, .connecting, .waitingConfirm, .streaming, .reconnecting]
            var lanes = CastLanes(), owner: CastLanes.Lane?, last: TvRecord?
            var previous = SessionSnapshot()
            for (index, lane, target) in trace {
                let tv = target == 0 ? a : b
                let snap = SessionSnapshot(phase: phases[index], tv: tv, switchingTo: target == 0 ? b : a)
                let accept = owner == nil || owner == lane
                if lanes.report(snap, from: lane) != accept { return "另一路覆盖" }
                if accept {
                    let active = index >= 3
                    let moved = active && last != nil && last != tv
                    if snap.moved(from: previous) != (moved ? tv : nil) { return "默认选中跟错了" }
                    previous = snap
                    last = active ? tv : nil
                    owner = active ? lane : nil
                }
                if lanes.owner != owner { return "占用者错误" }
            }
            return nil
        }
    }

    // 25282607、2c935b6d：持续慢、换台中断、恢复和用户晚答。
    func testSlowAdviceLifetime() throws {
        try forAll(1...5, draw: { ($0.int(0...1), $0.int(6...25), $0.int(1...9), $0.int(0...2)) }) { events in
            for (mode, bad, gap, action) in events {
                var tips = CastTips(), i = CastTips.Input()
                i.steady = true; i.lowLatency = mode == 0; i.above720 = true
                i.net = .init(mode: mode == 0 ? .lowLatency : .quality, bitrate: 8_000_000, maxBitrate: 8_000_000,
                              sendBps: 8_000_000, audio: true, delayMs: 5, rttMs: 5, congested: true, congestionEvents: 0)
                let advice: SlowTip = mode == 0 ? .quality : .res720
                var now: Int64 = 0
                func feed(_ seconds: Int) { for _ in 0..<seconds { now += 1000; tips.tick(now, i) } }
                feed(5)
                i.steady = false; feed(gap)
                i.steady = true; feed(8)
                if tips.netSlow || tips.show != .none { return "取消切换沿用旧拥塞" }
                feed(bad)
                if tips.show != .slow(advice) { return "持续拥塞建议错误" }
                if tips.answerSlow(mode == 0 ? .res720 : .quality, accept: true) { return "接受了另一条建议" }
                switch action {
                case 0:
                    i.net?.congested = false
                    feed(50)
                case 1:
                    // SessionEngine.applySettings 在换模式时重置判断窗口。
                    i.lowLatency.toggle()
                    i.net?.mode = mode == 0 ? .quality : .lowLatency
                    tips.netChanged(now, mode: true)
                    feed(1)
                default:
                    if !tips.answerSlow(advice, accept: false) { return "无法拒绝" }
                    feed(100)
                }
                if tips.show != .none || tips.answerSlow(advice, accept: true) { return "已过时的建议仍可执行" }
            }
            return nil
        }
    }
}
