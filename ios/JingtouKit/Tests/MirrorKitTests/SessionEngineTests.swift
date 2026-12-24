@testable import MirrorKit
import XCTest

/// 真的 socket、假的电视和编码器，把会话的每条路走一遍。
final class SessionEngineTests: XCTestCase {
    private var dir: URL!
    private var store: TvStore!
    private var media: FakeMedia!
    private var engine: SessionEngine!
    private var tvs: [FakeTv] = []
    private let shots = Locked([SessionSnapshot]())

    override func setUp() {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("engine-\(UUID().uuidString)")
        store = TvStore(directory: dir, secrets: NoSecrets(), signal: "test.\(UUID().uuidString)")
        media = FakeMedia()
    }

    override func tearDown() {
        engine?.stop()
        engine?.waitUntilEnded(timeout: 3)
        tvs.forEach { $0.close() }
        try? FileManager.default.removeItem(at: dir)
    }

    private func tv(port: Int = 0, _ answer: @escaping (KeyValues, Int) -> [String: String] = { _, _ in [:] }) -> FakeTv {
        let t = FakeTv(port: port, answer)
        tvs.append(t)
        return t
    }

    private func cast(_ t: FakeTv, _ s: CastSettings = CastSettings(), as record: TvRecord? = nil) {
        engine = SessionEngine(media: media, store: store, tv: record ?? t.record(), settings: s) { [shots] x in shots.with { $0.append(x) } }
        engine.start()
    }

    private func wait(_ what: String, _ seconds: Double = 5, line: UInt = #line, _ ok: () -> Bool) {
        let end = Date(timeIntervalSinceNow: seconds)
        while !ok() {
            if Date() > end { return XCTFail("没等到：\(what)；现在 \(engine.snapshot)", line: line) }
            usleep(5_000)
        }
    }

    private func streaming(_ t: FakeTv, line: UInt = #line) {
        wait("开始投", line: line) { engine.snapshot.phase == .streaming && (t.links.last?.count(MsgType.videoData) ?? 0) > 5 }
    }

    func testStreamThenStop() {
        let t = tv { _, _ in ["tvId": "tv-1", "name": "镜投-客厅", "pipeline": "vo", "decoders": "avc,hevc"] }
        cast(t)
        streaming(t)
        let link = t.links[0]
        XCTAssertEqual(link.hello.get("mode"), "low_latency")
        XCTAssertEqual(link.hello.get("id"), store.phoneId)
        XCTAssertNotNil(link.hello.get("waitLeftMs"))
        // 格式、参数集、关键帧，然后才是普通帧
        let video = link.got.map(\.message).filter { $0.type == MsgType.videoFormat || $0.type == MsgType.videoData }
        XCTAssertEqual(video[0].type, MsgType.videoFormat)
        XCTAssertTrue(video[1].hasFlag(Proto.flagCodecConfig))
        XCTAssertTrue(video[2].hasFlag(Proto.flagKeyFrame))
        let s = engine.snapshot
        XCTAssertEqual(s.tv?.name, "客厅")
        XCTAssertEqual(s.pipeline, "vo")
        XCTAssertTrue(s.audioOn)
        XCTAssertEqual(media.now { $0.caps }, TvCaps(maxBitrate: 20_000_000, maxFps: 60, maxWidth: 1920, maxHeight: 1080, pipeline: "vo",
                                                     decoders: ["avc", "hevc"], tvTip: false))
        engine.stop()
        XCTAssertTrue(engine.waitUntilEnded(timeout: 3))
        wait("BYE") { link.last(MsgType.bye) != nil }
        XCTAssertEqual(link.last(MsgType.bye)?.get("reason"), "user")
        XCTAssertEqual(shots.with { $0.last?.phase }, .ended)
        XCTAssertEqual(shots.with { $0.last?.endCode }, "stopped")
        XCTAssertEqual(media.now { $0.stops }, 1)
        XCTAssertEqual(store.records().first?.tvId, "tv-1")
        XCTAssertEqual(store.records().first?.name, "客厅")
        XCTAssertNotNil(store.records().first?.lastUsed)
    }

    func testFirstVisitWaitsThenConnects() {
        let t = tv { _, n in n < 2 ? ["accepted": "0", "reason": "need_confirm", "confirmFor": "first"] : [:] }
        cast(t)
        wait("等确认") { engine.snapshot.phase == .waitingConfirm }
        XCTAssertEqual(engine.snapshot.hint, "first_visit")
        XCTAssertGreaterThan(engine.snapshot.waitLeftMs ?? 0, 110_000)
        streaming(t)
        XCTAssertNil(engine.snapshot.hint)
    }

    func testStopWhileWaitingWithdrawsRequest() {
        let t = tv { _, _ in ["accepted": "0", "reason": "need_confirm"] }
        cast(t)
        wait("等确认") { engine.snapshot.hint == "need_confirm" }
        engine.stop()
        XCTAssertTrue(engine.waitUntilEnded(timeout: 3))
        wait("撤回") { !t.withdrawals.isEmpty }
        XCTAssertEqual(t.withdrawals.count, 1)
        XCTAssertEqual(t.withdrawals[0].get("id"), store.phoneId)
        XCTAssertEqual(media.now { $0.starts }, 0)
    }

    func testDenied() {
        for (fields, code, after) in [(["denyScope": "busy", "retryAfterMs": "42000"], "denied_busy", 42_000), (["denyScope": "idle"], "denied_idle", 0),
                                      ([:], "denied_busy", 60_000), (["confirmFor": "first", "retryAfterMs": "9000"], "first_visit", 9_000)] {
            let t = tv { _, _ in fields.merging(["accepted": "0", "reason": "denied"]) { $1 } }
            cast(t)
            wait("被拒") { engine.snapshot.phase == .denied }
            XCTAssertEqual(engine.snapshot.endCode, code)
            XCTAssertEqual(engine.snapshot.retryAfterMs, after)
        }
        for (fields, code) in [(["reason": "x", "rejectCode": "media_stuck"], "media_stuck"), (["reason": "别的"], "别的")] {
            cast(tv { _, _ in fields.merging(["accepted": "0"]) { $1 } })
            wait("被拒") { engine.snapshot.phase == .ended }
            XCTAssertEqual(engine.snapshot.endCode, code)
        }
        cast(tv { _, _ in ["proto": "2"] })
        wait("版本") { engine.snapshot.endCode == "version" }
    }

    func testReconnectAfterDrop() {
        let t = tv { _, _ in ["tvId": "tv-1"] }
        cast(t)
        streaming(t)
        let started = engine.snapshot.startedAt
        t.links[0].drop()
        wait("重连中") { engine.snapshot.phase == .reconnecting }
        XCTAssertLessThanOrEqual(engine.snapshot.waitLeftMs ?? .max, 30_000)
        wait("又接上") { t.links.count == 2 && t.links[1].count(MsgType.videoData) > 5 }
        XCTAssertEqual(engine.snapshot.startedAt, started)
        let video = t.links[1].got.map(\.message).filter { $0.type == MsgType.videoFormat || $0.type == MsgType.videoData }
        XCTAssertEqual(video[0].type, MsgType.videoFormat)
        XCTAssertTrue(video[2].hasFlag(Proto.flagKeyFrame))
    }

    /// 换 Wi-Fi：本机地址还在就不动，地址没了马上重连，不等超时。
    func testNetworkChange() {
        let t = tv { _, _ in ["tvId": "tv-1"] }
        let own = Locked(Set(["127.0.0.1"]))
        engine = SessionEngine(media: media, store: store, tv: t.record(), settings: CastSettings()) { _ in }
        engine.ownAddresses = { own.with { $0 } }
        engine.start()
        streaming(t)
        engine.networkChanged()
        usleep(300_000)
        XCTAssertEqual(t.links.count, 1)
        own.with { $0 = ["10.0.0.2"] }
        engine.networkChanged()
        wait("换网后接上", 3) { t.links.count == 2 && t.links[1].count(MsgType.videoData) > 5 }
        XCTAssertEqual(engine.snapshot.phase, .streaming)
    }

    func testTvEnds() {
        for (reason, code) in [("replaced", "replaced"), ("user", "user"), ("tv_exit", "tv_exit")] {
            let t = tv()
            cast(t)
            streaming(t)
            t.links[0].send(MsgType.bye, ["reason": reason])
            wait("结束") { engine.snapshot.phase == .ended }
            XCTAssertEqual(engine.snapshot.endCode, code)
            XCTAssertEqual(t.links.count, 1)
        }
    }

    func testSettingsFromBothSides() {
        let t = tv { _, _ in ["maxFps.quality": "30", "maxSize.quality": "1280x720"] }
        cast(t)
        streaming(t)
        let link = t.links[0]
        var s = engine.snapshot.settings
        s.mode = .quality
        engine.update(settings: s)
        wait("MODE") { link.last(MsgType.mode)?.get("mode") == "quality" }
        wait("重建") { media.now { $0.caps?.maxFps } == 30 }
        XCTAssertEqual(media.now { $0.caps?.maxHeight }, 720)
        // MODE 赶在新格式前面
        let types = link.types()
        wait("新格式") { link.count(MsgType.videoFormat) == 2 }
        XCTAssertFalse(types.isEmpty)
        let after = link.types()
        XCTAssertLessThan(after.firstIndex(of: MsgType.mode)!, after.lastIndex(of: MsgType.videoFormat)!)
        // 遥控器改：本端照做、确认、存下来；请求和现在一样也要确认
        link.send(MsgType.mode, ["mode": "low_latency"])
        wait("确认") { link.last(MsgType.mode)?.get("mode") == "low_latency" }
        XCTAssertEqual(engine.snapshot.settings.mode, .lowLatency)
        link.send(MsgType.view, ["fit": "cover"])
        wait("填充") { link.last(MsgType.view)?.get("fit") == "cover" }
        link.send(MsgType.view, ["fit": "cover"])
        wait("再确认") { link.count(MsgType.view) == 2 }
        link.send(MsgType.view, ["fit": "乱写"])
        XCTAssertEqual(store.settings.fit, .cover)
        XCTAssertEqual(store.settings.mode, .lowLatency)
        // 清晰度和声音
        s = engine.snapshot.settings
        s.maxHeight = 720
        s.sendAudio = false
        engine.update(settings: s)
        wait("720") { media.now { $0.caps?.maxHeight } == 720 && media.now { $0.settings?.sendAudio } == false }
        XCTAssertFalse(engine.snapshot.audioOn)
        // CAPS：兼容播放只有 30 帧
        let before = media.now { $0.updates }
        link.send(MsgType.caps, ["maxFps": "30", "maxSize": "1280x720", "pipeline": "codec"])
        wait("CAPS") { media.now { $0.updates } == before + 1 }
        XCTAssertEqual(media.now { $0.caps?.maxFps }, 30)
        XCTAssertEqual(media.now { $0.caps?.maxBitrate }, 20_000_000)
        XCTAssertEqual(engine.snapshot.pipeline, "codec")
        let keys = media.now { $0.keys }
        link.send(MsgType.keyframeRequest)
        wait("关键帧") { media.now { $0.keys } == keys + 1 }
    }

    /// 网络慢：跟手 → 改用观影 → 还慢 → 改用 720p。不断开，走换模式、换清晰度的同一条路，而且都不存。
    func testSlowAdviceIsOnlyForThisCast() {
        let t = tv()
        engine = SessionEngine(media: media, store: store, tv: t.record(), settings: CastSettings()) { [shots] x in shots.with { $0.append(x) } }
        // 钟每看一次走 10 秒，每次都多停一下
        let clock = Locked<Int64>(1_000_000), stalls = Locked<Int64>(0)
        engine.tipClock = { clock.with { $0 += 10_000; return $0 } }
        engine.stallsSeen = { _ in stalls.with { $0 += 3; return $0 } }
        engine.start()
        streaming(t)
        wait("问要不要改用观影", 15) { engine.snapshot.slowAdvice?.tip == .quality }
        engine.answerSlow(.res720, accept: true)
        engine.answerSlow(.quality, accept: true)
        wait("换成观影") { engine.snapshot.settings.mode == .quality && t.links[0].last(MsgType.mode)?.get("mode") == "quality" }
        XCTAssertEqual(engine.snapshot.settings.maxHeight, 1080, "点的不是当时那条，不算数")
        XCTAssertNil(engine.snapshot.slowAdvice)
        wait("还慢，问要不要 720p", 15) { engine.snapshot.slowAdvice?.tip == .res720 }
        XCTAssertEqual(engine.snapshot.slowAdvice?.popup, 2)
        engine.answerSlow(.res720, accept: true)
        wait("换成 720p") { media.now { $0.settings?.maxHeight } == 720 }
        XCTAssertEqual(store.settings, CastSettings(), "只管这次，不存")
        // 用户自己改的照旧存，但不能把上面两样也带进去
        var s = engine.snapshot.settings
        s.fit = .cover
        engine.update(settings: s)
        wait("存下填充") { store.settings.fit == .cover }
        XCTAssertEqual(store.settings, CastSettings(fit: .cover))
        XCTAssertEqual(t.links.count, 1, "没有断开过")
    }

    /// 问着要不要 720p，刚自己换成了跟手，提示还没来得及收就点了「改用 720p」：只收起，不换。
    func testLateAnswerToOutdatedAdvice() {
        let t = tv()
        engine = SessionEngine(media: media, store: store, tv: t.record(), settings: CastSettings(mode: .quality)) { [shots] x in shots.with { $0.append(x) } }
        let clock = Locked<Int64>(1_000_000), stalls = Locked<Int64>(0)
        engine.tipClock = { clock.with { $0 += 10_000; return $0 } }
        engine.stallsSeen = { _ in stalls.with { $0 += 3; return $0 } }
        engine.start()
        streaming(t)
        wait("问要不要 720p", 15) { engine.snapshot.slowAdvice?.tip == .res720 }
        var s = engine.snapshot.settings
        s.mode = .lowLatency
        engine.update(settings: s)
        engine.answerSlow(.res720, accept: true)
        wait("跟手") { t.links[0].last(MsgType.mode)?.get("mode") == "low_latency" }
        wait("接着按跟手问") { engine.snapshot.slowAdvice?.tip == .quality }
        XCTAssertEqual(engine.snapshot.settings.maxHeight, 1080)
        XCTAssertEqual(media.now { $0.settings?.maxHeight }, 1080)
    }

    /// 系统给不给声音样本，变了才写一行日志。
    func testLogsWhenSoundStopsComing() {
        let lines = Locked<[String]>([])
        Log.tap = { l in if l.contains("声音样本") { lines.with { $0.append(l) } } }
        defer { Log.tap = nil }
        let t = tv()
        cast(t)
        streaming(t)
        wait("有声音") { lines.with { $0 } == ["系统在给声音样本"] }
        media.noSound = true
        wait("没声音") { lines.with { $0 }.count == 2 }
        XCTAssertEqual(lines.with { $0 }.last, "系统没有给声音样本")
    }

    func testSwitchKeepsOldUntilNewIsReady() {
        let a = tv { _, _ in ["tvId": "tv-a", "name": "A"] }
        let b = tv { _, n in n < 1 ? ["accepted": "0", "reason": "need_confirm"] : ["tvId": "tv-b", "name": "B"] }
        cast(a)
        streaming(a)
        engine.switchTv(to: b.record())
        wait("等 B") { engine.snapshot.switchingTo != nil && engine.snapshot.hint == "need_confirm" }
        XCTAssertEqual(engine.snapshot.phase, .streaming)
        let n = a.links[0].count(MsgType.videoData)
        wait("A 还在播") { a.links[0].count(MsgType.videoData) > n + 5 }
        wait("B 接上") { engine.snapshot.tv?.name == "B" && (b.links.last?.count(MsgType.videoData) ?? 0) > 5 }
        XCTAssertNil(engine.snapshot.switchingTo)
        XCTAssertNil(engine.snapshot.endCode)
        wait("A 收到 BYE") { a.links[0].last(MsgType.bye) != nil }
        XCTAssertEqual(a.links[0].last(MsgType.bye)?.get("reason"), "switched")
        XCTAssertEqual(store.records().map(\.name), ["B", "A"])
        XCTAssertEqual(media.now { $0.starts }, 2)
    }

    func testSwitchRefusedOrCancelledKeepsOld() {
        let a = tv(), denied = tv { _, _ in ["accepted": "0", "reason": "denied"] }
        let asking = tv { _, _ in ["accepted": "0", "reason": "need_confirm"] }
        cast(a)
        streaming(a)
        engine.switchTv(to: denied.record())
        wait("被拒") { engine.snapshot.endCode == "switch_denied" }
        XCTAssertEqual(engine.snapshot.phase, .streaming)
        engine.switchTv(to: asking.record())
        wait("等确认") { engine.snapshot.hint == "need_confirm" }
        XCTAssertNil(engine.snapshot.endCode)
        engine.switchTv(to: engine.snapshot.tv!)
        wait("取消") { engine.snapshot.endCode == "switch_cancelled" }
        wait("撤回") { asking.withdrawals.count == 1 }
        XCTAssertNil(engine.snapshot.switchingTo)
        XCTAssertEqual(a.links.count, 1)
        XCTAssertFalse(a.links[0].closed)
    }

    func testOldTvLeavesDuringSwitch() {
        let ok = Locked(false)
        let a = tv(), b = tv { _, _ in ok.with { $0 } ? [:] : ["accepted": "0", "reason": "busy"] }
        cast(a)
        streaming(a)
        engine.switchTv(to: b.record())
        wait("B 在忙") { engine.snapshot.hint == "busy" }
        a.links[0].send(MsgType.bye, ["reason": "tv_exit"])
        wait("A 走了") { engine.snapshot.phase != .streaming }
        XCTAssertNotEqual(engine.snapshot.phase, .ended)
        ok.with { $0 = true }
        streaming(b)
        // 再来一次，这回新的也不接：按旧电视的原因结束
        let c = tv { _, _ in ["accepted": "0", "reason": "busy"] }
        engine.switchTv(to: c.record())
        wait("C 在忙") { engine.snapshot.hint == "busy" }
        b.links.last!.send(MsgType.bye, ["reason": "replaced"])
        wait("B 走了") { engine.snapshot.phase != .streaming }
        engine.stop()
        wait("结束") { engine.snapshot.phase == .ended }
        XCTAssertEqual(engine.snapshot.endCode, "replaced")
    }

    func testRetargetBeforeFirstConnection() {
        let a = tv { _, _ in ["accepted": "0", "reason": "need_confirm"] }, b = tv()
        cast(a)
        wait("等 A") { engine.snapshot.phase == .waitingConfirm }
        engine.switchTv(to: b.record())
        streaming(b)
        XCTAssertNil(engine.snapshot.switchingTo)
        wait("撤回 A") { a.withdrawals.count == 1 }
    }

    /// 回环地址正好只有默认网络连得上，绑在局域网接口上连不到：手填加得上，也真的投得上。投屏连接不许绑在局域网接口上。
    @MainActor
    func testTypedTvOffTheLanCanBeCast() async throws {
        let a = tv()
        XCTAssertFalse(TvProbe().connects("127.0.0.1", a.port, LanInterface.current(), 500))
        var probe = TvProbe()
        probe.ask = { _, _, _, _, _ in DeviceDiscovery.Outcome(found: [], nothingSent: false) }
        let list = TvDirectory(store: store, probe: probe)
        let added = try await list.add(host: "127.0.0.1", port: a.port)
        XCTAssertNil(added.online)
        cast(a)
        streaming(a)
    }

    /// 界面的默认选中跟着投到的那台走：改投、切换接上了才跟，取消和被拒不动。
    @MainActor
    func testDefaultTvFollowsTheCast() {
        let a = tv { _, _ in ["accepted": "0", "reason": "need_confirm"] }, b = tv(), c = tv()
        let denied = tv { _, _ in ["accepted": "0", "reason": "denied"] }
        for (t, name) in [(a, "A"), (b, "B"), (c, "C"), (denied, "D")] { store.remember(t.record(name), used: false) }
        let list = TvDirectory(store: store)
        var seen = 0
        /// 和 AppModel.castChanged 一样，一份份快照看过去
        func follow() -> String? {
            let all = shots.with { $0 }
            for i in max(seen, 1)..<max(all.count, 1) where i < all.count {
                if let id = all[i].moved(from: all[i - 1])?.id, list.tvs.contains(where: { $0.id == id }) { list.selectedId = id }
            }
            seen = all.count
            return list.tvs.first { $0.id == list.selectedId }?.name
        }
        list.selectedId = a.record().id
        cast(a)
        wait("等 A") { engine.snapshot.phase == .waitingConfirm }
        XCTAssertEqual(follow(), "A")
        engine.switchTv(to: b.record("B"))
        streaming(b)
        XCTAssertEqual(follow(), "B", "还没画面就改投")
        engine.switchTv(to: denied.record("D"))
        wait("被拒") { engine.snapshot.endCode == "switch_denied" }
        XCTAssertEqual(follow(), "B", "没换成")
        engine.switchTv(to: c.record("C"))
        streaming(c)
        wait("换完") { engine.snapshot.switchingTo == nil }
        XCTAssertEqual(follow(), "C", "切换接上了")
        engine.stop()
        wait("结束") { engine.snapshot.phase == .ended }
        XCTAssertEqual(follow(), "C")
    }

    /// 连上时电视报了新名字：正在投的这份和记录都换成新的，用户起的名字还在。
    func testNewNameIsTakenOnConnect() {
        let t = tv { _, _ in ["tvId": "aa01-1", "name": "示例新名"] }
        for own in [nil, "客厅"] {
            store.remember(TvRecord(id: "a", tvId: "aa01-1", name: "示例电视", host: "127.0.0.1", port: t.port), used: false)
            if let own { store.rename(store.records()[0], to: own) }
            XCTAssertEqual(store.records()[0].originalName, "示例电视-AA01")
            cast(t, as: store.records()[0])
            streaming(t)
            XCTAssertEqual(engine.snapshot.tv?.showName, own ?? "示例新名-AA01")
            wait("记录更新") { store.records()[0].originalName == "示例新名-AA01" }
            XCTAssertEqual(store.records()[0].showName, own ?? "示例新名-AA01")
            engine.stop()
            wait("结束") { engine.snapshot.phase == .ended }
        }
    }

    func testTrustIsLearnedAndProven() throws {
        let key = "00112233445566778899aabbccddeeff"
        let t = tv { _, n in n == 0 ? ["tvId": "tv-1", "trustV": "1", "trustKey": key] : ["tvId": "tv-1", "trustV": "1"] }
        cast(t)
        streaming(t)
        XCTAssertNil(t.links[0].hello.get("trustMac"))
        t.links[0].drop()
        wait("重连") { t.links.count == 2 }
        t.links[1].drop()
        wait("再重连", 8) { t.links.count == 3 }
        let proofs = t.links.dropFirst().map { TrustProof.read($0.hello) }
        for p in proofs { XCTAssertTrue(TrustProof.verify(p, key: key, tvId: "tv-1", phoneId: store.phoneId)) }
        XCTAssertLessThan(proofs[0].ctr, proofs[1].ctr)
    }

    func testCaptureStopped() {
        for (reason, bye) in [("screen_off", "projection_stopped"), ("projection_stopped", "projection_stopped"), ("encoder_error", "encoder_error"), ("cancelled", "user")] {
            let t = tv()
            cast(t)
            streaming(t)
            engine.captureStopped(reason: reason)
            wait("结束") { engine.snapshot.phase == .ended && t.links[0].last(MsgType.bye) != nil }
            XCTAssertEqual(engine.snapshot.endCode, reason)
            XCTAssertEqual(t.links[0].last(MsgType.bye)?.get("reason"), bye)
        }
    }

    func testUnreachablePortRetries() {
        let t = tv()
        let port = t.port
        t.close()
        usleep(50_000)
        cast(t)
        wait("被拒绝连接") { engine.snapshot.hint == "refused" }
        XCTAssertEqual(engine.snapshot.phase, .connecting)
        let back = tv(port: port)
        streaming(back)
    }
}
