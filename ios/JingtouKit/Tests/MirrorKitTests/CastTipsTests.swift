@testable import MirrorKit
import XCTest

/// 「网络有点慢」：什么时候说、说哪条、说几次。和安卓一致的部分另有对照数据（GoldenTests.testTips）。
final class CastTipsTests: XCTestCase {
    private var tips = CastTips()
    private var now: Int64 = 1_000_000
    private var stalls: Int64 = 0

    private func input(_ s: CastSettings, bad: Bool = false) -> CastTips.Input {
        var i = CastTips.Input()
        i.steady = true
        i.lowLatency = s.mode == .lowLatency
        i.above720 = s.maxHeight > 720
        i.net = .init(mode: s.mode, bitrate: 8_000_000, maxBitrate: 8_000_000, sendBps: 8_000_000, audio: true, delayMs: 5, rttMs: 5,
                      congested: bad, congestionEvents: 0, stalls: stalls)
        return i
    }

    /// 每秒一次走这么久；每隔 `every` 秒停一下。返回第几秒开始显示 `want`，或第几秒收起。
    @discardableResult
    private func run(_ s: CastSettings, _ seconds: Int, stallEvery every: Int? = nil, bad: Bool = false, until want: SlowTip? = nil,
                     untilGone: Bool = false) -> Int? {
        for k in 1...seconds {
            now += 1000
            if let every, k % every == 0 { stalls += 1 }
            tips.tick(now, input(s, bad: bad))
            if let want, tips.show == .slow(want) { return k }
            if untilGone, tips.show == .none { return k }
        }
        return nil
    }

    private func start() {
        tips = CastTips()
        tips.netChanged(now)
    }

    func testStallsCountTowardsSlowInBothModes() {
        for s in [CastSettings(mode: .lowLatency, maxHeight: 720), CastSettings(mode: .lowLatency), CastSettings(mode: .quality)] {
            start()
            let at = run(s, 60, stallEvery: 3, until: s.mode == .lowLatency ? .quality : .res720)
            XCTAssertNotNil(at, "每 3 秒停一下要说得出来：\(s)")
            XCTAssertLessThanOrEqual(at ?? 99, 8 + 9)
            XCTAssertTrue(tips.netSlow)
        }
        // 15 秒里只停两次，不说
        start()
        XCTAssertNil(run(CastSettings(), 90, stallEvery: 8, until: .quality))
        XCTAssertFalse(tips.netSlow)
    }

    func testNothingLeftToSuggest() {
        start()
        run(CastSettings(mode: .quality, maxHeight: 720), 60, stallEvery: 2, bad: true)
        XCTAssertEqual(tips.show, .none)
        XCTAssertTrue(tips.netSlow, "连接详情照样写网络较差")
    }

    func testWarmup() {
        start()
        XCTAssertGreaterThan(run(CastSettings(), 60, stallEvery: 1, until: .quality) ?? 0, 8)
        start()
        tips.netChanged(now, mode: true)
        XCTAssertGreaterThan(run(CastSettings(), 60, stallEvery: 1, until: .quality) ?? 0, 15)
    }

    func testEachAskedOnce() {
        start()
        XCTAssertNotNil(run(CastSettings(), 60, stallEvery: 2, until: .quality))
        XCTAssertEqual(tips.slowPopups, 1)
        XCTAssertFalse(tips.answerSlow(.res720, accept: true), "点的不是现在这条")
        XCTAssertTrue(tips.answerSlow(.quality, accept: true))
        XCTAssertEqual(tips.show, .none)
        XCTAssertFalse(tips.answerSlow(.quality, accept: true), "点晚了")
        // 换成观影以后还慢，才问 720p
        var s = CastSettings(mode: .quality)
        tips.netChanged(now, mode: true)
        XCTAssertNil(run(s, 15, stallEvery: 2, until: .res720))
        XCTAssertNotNil(run(s, 30, stallEvery: 2, until: .res720))
        XCTAssertEqual(tips.slowPopups, 2)
        XCTAssertTrue(tips.answerSlow(.res720, accept: true))
        s.maxHeight = 720
        tips.netChanged(now)
        run(s, 60, stallEvery: 2)
        XCTAssertEqual(tips.show, .none)
        // 又换回跟手，问过了，不再问
        tips.netChanged(now, mode: true)
        run(CastSettings(), 60, stallEvery: 2)
        XCTAssertEqual(tips.show, .none)
        XCTAssertEqual(tips.slowPopups, 2)
    }

    func testRefusedMeansNeither() {
        start()
        run(CastSettings(), 60, stallEvery: 2, until: .quality)
        XCTAssertTrue(tips.answerSlow(.quality, accept: false))
        tips.netChanged(now, mode: true)
        run(CastSettings(mode: .quality), 60, stallEvery: 2)
        XCTAssertEqual(tips.show, .none)
    }

    /// 电视遥控器或用户自己先换了模式：没用的建议马上收起，还慢再问另一条。
    func testChangedByHand() {
        start()
        run(CastSettings(), 60, stallEvery: 2, until: .quality)
        tips.netChanged(now, mode: true)
        run(CastSettings(mode: .quality), 1, stallEvery: 2)
        XCTAssertEqual(tips.show, .none)
        XCTAssertNotNil(run(CastSettings(mode: .quality), 60, stallEvery: 2, until: .res720))
    }

    /// 没人答、网络连着 30 秒不慢：自己收起，不算「不用」；满 60 秒又慢了再问一次，再收起就不问了。
    func testFadesWhenNetworkIsFine() {
        start()
        XCTAssertNotNil(run(CastSettings(), 60, stallEvery: 2, until: .quality))
        run(CastSettings(), 14)
        XCTAssertEqual(tips.show, .slow(.quality), "停顿还在最近 15 秒里")
        XCTAssertNotNil(run(CastSettings(), 32, untilGone: true))
        XCTAssertFalse(tips.answerSlow(.quality, accept: true), "已经收起")
        XCTAssertNil(run(CastSettings(), 55, stallEvery: 2, until: .quality), "离收起不到 60 秒")
        XCTAssertNotNil(run(CastSettings(), 10, stallEvery: 2, until: .quality))
        XCTAssertEqual(tips.slowPopups, 2)
        XCTAssertNotNil(run(CastSettings(), 60, untilGone: true))
        XCTAssertNil(run(CastSettings(), 200, stallEvery: 2, until: .quality), "最多再问一次")
        // 另一条不受影响
        tips.netChanged(now, mode: true)
        XCTAssertNotNil(run(CastSettings(mode: .quality), 60, stallEvery: 2, until: .res720))
    }

    /// 换电视途中取消、断线重连：没看的那段时间里停过几次都不算，重新等 8 秒。
    func testStallsWhileNotWatchingDoNotCount() {
        start()
        run(CastSettings(), 20)
        var away = input(CastSettings())
        away.steady = false
        for _ in 0..<30 {
            now += 1000
            stalls += 1
            tips.tick(now, away)
        }
        XCTAssertNil(run(CastSettings(), 60, until: .quality))
        XCTAssertFalse(tips.netSlow)
    }

    func testStallCounter() {
        var c = StallCounter()
        c.add(spentUs: 150_000, nowUs: 1_000_000)
        XCTAssertEqual(c.count, 0, "正好 150 毫秒不算")
        for k in 0..<30 { c.add(spentUs: 200_000, nowUs: 2_000_000 + Int64(k) * 100_000) }
        XCTAssertEqual(c.count, 1, "连着的算一次")
        c.add(spentUs: 200_000, nowUs: 5_900_000)
        XCTAssertEqual(c.count, 2)
    }

    /// 界面上点完：会话认了才说「已改用」，没认就什么都不说（卡片会放回来）。
    func testAnswerWaitsForSession() {
        func snap(_ s: CastSettings, _ tip: SlowTip?, _ phase: SessionPhase = .streaming) -> SessionSnapshot {
            SessionSnapshot(phase: phase, settings: s, slowAdvice: tip.map { SlowAdvice(tip: $0, popup: 1) })
        }
        let low = CastSettings(), high = CastSettings(mode: .quality), small = CastSettings(mode: .quality, maxHeight: 720)
        let yes = SlowAnswer(tip: .quality, accept: true)
        XCTAssertFalse(yes.settled(snap(low, .quality)), "指令还没送到")
        XCTAssertTrue(yes.settled(snap(high, nil)))
        XCTAssertEqual(yes.reply(snap(high, nil), saved: low), SlowTip.quality.accepted)
        XCTAssertNil(yes.reply(snap(low, nil), saved: low), "收起了但没换")
        XCTAssertNil(yes.reply(snap(high, nil), saved: high), "遥控器抢先换的")
        XCTAssertNil(yes.reply(snap(high, nil, .reconnecting), saved: low))
        let res = SlowAnswer(tip: .res720, accept: true)
        XCTAssertEqual(res.reply(snap(small, nil), saved: high), SlowTip.res720.accepted)
        XCTAssertNil(res.reply(snap(low, nil), saved: low), "正好被换成了跟手")
        XCTAssertEqual(SlowAnswer(tip: .quality, accept: false).reply(snap(low, nil), saved: low), SlowTip.refused)
    }

    func testOnlyChangedFieldsAreSaved() {
        let saved = CastSettings(mode: .lowLatency, maxHeight: 1080)
        let using = CastSettings(mode: .quality, maxHeight: 720)
        var picked = using
        picked.fit = .cover
        XCTAssertEqual(saved.taking(changesFrom: using, to: picked), CastSettings(mode: .lowLatency, fit: .cover, maxHeight: 1080))
    }

    /// 老版本写的快照里没有这一项：当没有建议。不认识的指令跳过。
    func testOldAndUnknownData() throws {
        var o = try XCTUnwrap(JSONSerialization.jsonObject(with: JSONEncoder().encode(SessionSnapshot(phase: .streaming))) as? [String: Any])
        o["slowAdvice"] = nil
        XCTAssertNil(try JSONDecoder().decode(SessionSnapshot.self, from: JSONSerialization.data(withJSONObject: o)).slowAdvice)
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("tips-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: dir) }
        let link = try CastLink(container: dir, group: "test.\(UUID().uuidString)")
        try Data("{\"dance\":{}}".utf8).write(to: dir.appendingPathComponent("CastLink/cmd-00000000000000000001.json"))
        try link.send(.answerSlow(.quality, accept: true))
        XCTAssertEqual(link.takeCommands(), [.answerSlow(.quality, accept: true)])
    }
}
