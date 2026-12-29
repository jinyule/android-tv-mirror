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
    /// 按编号去找时谁答了，和找过几次。
    private let home = Locked((answers: [FoundTv](), looks: 0, hosts: [String](), sweeps: [Bool]()))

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
        engine.look = { [home] hosts, _, sweep, _ in home.with { $0.looks += 1; $0.hosts = hosts; $0.sweeps.append(sweep); return $0.answers } }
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

    private final class DelayedSecrets: SecretStore, @unchecked Sendable {
        let saving = DispatchSemaphore(value: 0), resume = DispatchSemaphore(value: 0)
        func set(_ account: String, _ value: String) -> Bool {
            saving.signal()
            _ = resume.wait(timeout: .now() + 3)
            return false // 走文件回退路径
        }
        func get(_ account: String) -> String? { nil }
        func remove(_ account: String) {}
    }

    func testTrustCommittedBeforePong() {
        let secrets = DelayedSecrets()
        store = TvStore(directory: dir, secrets: secrets)
        func target(_ id: String) -> FakeTv {
            tv { _, _ in ["tvId": id, "trustV": "1", "trustKey": String(repeating: "a", count: 32)] }
        }
        func pending(_ t: FakeTv, cancel: Bool = false) throws {
            XCTAssertEqual(secrets.saving.wait(timeout: .now() + 3), .success)
            let link = try XCTUnwrap(t.links.last)
            link.send(MsgType.ping)
            usleep(100_000)
            XCTAssertTrue(link.types().isEmpty, "存完前连 PONG 也不能回")
            if cancel { engine.switchTv(to: try XCTUnwrap(engine.snapshot.tv)) }
            secrets.resume.signal()
            if cancel {
                wait("取消的候选关闭") { link.closed }
                XCTAssertTrue(link.types().isEmpty)
            } else {
                wait("回 PONG") { link.count(MsgType.pong) == 1 }
                let disk = TvStore(directory: dir, secrets: NoSecrets()).book()
                XCTAssertTrue(disk.trust.contains { $0.hasKey && $0.addrs.contains(TvBook.key("127.0.0.1", t.port)) })
                streaming(t)
            }
        }
        let a = target("tv-a"), b = target("tv-b"), c = target("tv-c")
        cast(a)
        XCTAssertNoThrow(try pending(a))
        a.links.first?.drop()
        XCTAssertNoThrow(try pending(a))
        engine.switchTv(to: b.record())
        XCTAssertNoThrow(try pending(b))
        engine.switchTv(to: c.record())
        XCTAssertNoThrow(try pending(c, cancel: true))
        XCTAssertEqual(engine.snapshot.tv?.tvId, "tv-b")
        XCTAssertFalse(b.links[0].closed)
        XCTAssertFalse(store.records().contains { $0.tvId == "tv-c" })
    }

    private func unwritableTv(beforeAck: @escaping () -> Void = {}) -> FakeTv {
        let file = dir.appendingPathComponent("tvs.json")
        return tv { _, _ in
            beforeAck()
            // HELLO 已发出后让文件不可写，模拟拿不到共享组文件。
            try? FileManager.default.removeItem(at: file)
            try? FileManager.default.createDirectory(at: file, withIntermediateDirectories: false)
            return ["tvId": "tv-a", "trustV": "1", "trustKey": String(repeating: "b", count: 32)]
        }
    }

    private func assertLocalFailure(_ t: FakeTv, _ code: String) {
        XCTAssertTrue(engine.waitUntilEnded(timeout: 1))
        let s = engine.snapshot
        XCTAssertEqual(s.phase, .ended)
        XCTAssertEqual(s.endCode, code)
        XCTAssertNil(s.hint)
        XCTAssertNil(s.retryAfterMs)
        XCTAssertNil(s.waitLeftMs)
        XCTAssertEqual(shots.with { $0.last?.endCode }, code)
        XCTAssertEqual(t.links.count, 1)
        XCTAssertTrue(t.withdrawals.isEmpty)
        wait("连接关闭或错误地开始发送", 1) { t.links.first.map { $0.closed || !$0.types().isEmpty } == true }
        XCTAssertTrue(t.links.first?.closed == true)
        XCTAssertTrue(t.links.first?.types().isEmpty == true)
        XCTAssertEqual(media.now { $0.starts }, 0)
    }

    func testFailedTrustWriteClosesWithoutAcknowledging() {
        let t = unwritableTv()
        cast(t)
        assertLocalFailure(t, "trust_save_failed")
        XCTAssertTrue(store.book().trust.isEmpty)
        XCTAssertEqual(CastNote.ended(engine.snapshot)?.body, "本机没能保存投屏授权，请检查可用存储空间后重试")
    }

    func testDeletionDuringHelloStopsWithoutRetry() {
        let t = tv { [store] _, _ in
            if let record = store?.records().first {
                _ = store?.delete([.init(host: record.host, port: record.port, tvId: record.tvId)])
            }
            return ["tvId": "tv-a", "trustKey": String(repeating: "a", count: 32)]
        }
        store.remember(t.record())
        cast(t)
        assertLocalFailure(t, "record_deleted")
        XCTAssertTrue(store.records().isEmpty && store.book().trust.isEmpty)
        XCTAssertEqual(CastNote.ended(engine.snapshot)?.body, "电视记录已删除，请重新选择电视")
    }

    func testCancellationWhileSavingWins() {
        let secrets = DelayedSecrets()
        store = TvStore(directory: dir, secrets: secrets)
        let t = unwritableTv()
        cast(t)
        XCTAssertEqual(secrets.saving.wait(timeout: .now() + 2), .success)
        engine.stop("cancelled")
        secrets.resume.signal()
        assertLocalFailure(t, "cancelled")
        XCTAssertNil(CastNote.ended(engine.snapshot))
    }

    func testFailedTrustWriteOnSwitchKeepsOld() {
        let x = tv(), y = unwritableTv()
        cast(x)
        streaming(x)
        engine.switchTv(to: y.record())
        wait("切换因本地存储失败而结束", 1) { engine.snapshot.endCode == "switch_trust_save_failed" }
        wait("候选连接关闭") { y.links.first?.closed == true }
        XCTAssertTrue(y.links.first?.types().isEmpty == true)
        XCTAssertEqual(y.links.count, 1)
        XCTAssertEqual(engine.snapshot.phase, .streaming)
        XCTAssertNil(engine.snapshot.switchingTo)
        XCTAssertNil(engine.snapshot.hint)
        XCTAssertEqual(engine.snapshot.tv?.port, x.port)
        XCTAssertFalse(x.links[0].closed)
        // 反过来，Y 已经失败才收到 X 的 BYE，结束原因仍属于 X。
        x.links[0].send(MsgType.bye, ["reason": "tv_exit"])
        XCTAssertTrue(engine.waitUntilEnded(timeout: 2))
        XCTAssertEqual(engine.snapshot.endCode, "tv_exit")
    }

    /// Y 收到 HELLO 后挂起 ACK，让 X 先退出或掉线。
    private func waitingForCandidate(_ y: FakeTv, drop: Bool = false) throws -> FakeTv.Link {
        let x = tv()
        cast(x)
        streaming(x)
        engine.switchTv(to: y.record())
        wait("Y 收到 HELLO") { !y.links.isEmpty }
        let old = try XCTUnwrap(x.links.first)
        if drop { old.drop() } else { old.send(MsgType.bye, ["reason": "tv_exit"]) }
        wait("X 已离开，Y 仍在握手") {
            shots.with { $0.last?.phase == .reconnecting && $0.last?.switchingTo?.port == y.port }
        }
        return try XCTUnwrap(y.links.first)
    }

    func testOnlyCandidateSaveFailureAfterTvExit() throws {
        let gate = DispatchSemaphore(value: 0)
        let y = unwritableTv { _ = gate.wait(timeout: .now() + 5) }
        let link = try waitingForCandidate(y)
        gate.signal()
        XCTAssertTrue(engine.waitUntilEnded(timeout: 2))
        wait("Y 关闭") { link.closed }
        XCTAssertTrue(link.types().isEmpty)
        XCTAssertEqual(y.links.count, 1)
        XCTAssertTrue(y.withdrawals.isEmpty)
        XCTAssertEqual(media.now { $0.starts }, 1)
        XCTAssertEqual(media.now { $0.stops }, 1)
        engine.stop() // 迟到的重复停止不能覆盖已发布的结果
        let result = engine.snapshot
        XCTAssertEqual(result.phase, .ended)
        XCTAssertEqual(result.endCode, "trust_save_failed")
        XCTAssertNil(result.switchingTo)
        XCTAssertNil(result.waitLeftMs)
        XCTAssertNil(result.retryAfterMs)
        XCTAssertNil(result.hint)
        XCTAssertEqual(shots.with { $0.filter { $0.phase == .ended }.map(\.endCode) }, ["trust_save_failed"])
        XCTAssertEqual(CastNote.ended(result)?.body, "本机没能保存投屏授权，请检查可用存储空间后重试")
    }

    func testOnlyCandidateRejectionOrDeletionKeepsTvExit() throws {
        for reason in ["denied", "trust_save_failed", "delete"] {
            let gate = DispatchSemaphore(value: 0)
            let y = tv { _, _ in
                _ = gate.wait(timeout: .now() + 5)
                // 对端返回同名 reason 不能冒充本机保存错误。
                return reason == "delete" ? ["tvId": "tv-y"] : ["accepted": "0", "reason": reason]
            }
            store.remember(y.record())
            let link = try waitingForCandidate(y)
            if reason == "delete" {
                _ = store.delete([.init(host: "127.0.0.1", port: y.port, tvId: nil)])
            }
            gate.signal()
            XCTAssertTrue(engine.waitUntilEnded(timeout: 2), reason)
            wait("候选关闭") { link.closed }
            XCTAssertEqual(engine.snapshot.endCode, "tv_exit", reason)
            XCTAssertTrue(link.types().isEmpty)
            XCTAssertEqual(y.links.count, 1)
        }
    }

    func testStopDuringOnlyCandidateSaveKeepsTvExit() throws {
        let secrets = DelayedSecrets()
        store = TvStore(directory: dir, secrets: secrets)
        let gate = DispatchSemaphore(value: 0)
        let y = unwritableTv { _ = gate.wait(timeout: .now() + 5) }
        let link = try waitingForCandidate(y)
        gate.signal()
        XCTAssertEqual(secrets.saving.wait(timeout: .now() + 2), .success)
        engine.stop()
        engine.stop("cancelled")
        secrets.resume.signal()
        XCTAssertTrue(engine.waitUntilEnded(timeout: 2))
        wait("取消时不确认新授权") { link.closed }
        XCTAssertTrue(link.types().isEmpty)
        XCTAssertEqual(engine.snapshot.endCode, "tv_exit")
        XCTAssertEqual(shots.with { $0.filter { $0.phase == .ended }.count }, 1)
    }

    func testCandidateSaveFailureDuringReconnectKeepsRetryingX() throws {
        let gate = DispatchSemaphore(value: 0)
        let y = unwritableTv { _ = gate.wait(timeout: .now() + 5) }
        let link = try waitingForCandidate(y, drop: true)
        gate.signal()
        wait("只结束切换") { engine.snapshot.endCode == "switch_trust_save_failed" }
        wait("X 重新接通") { engine.snapshot.phase == .streaming }
        XCTAssertNotEqual(engine.snapshot.tv?.port, y.port)
        XCTAssertTrue(link.closed && link.types().isEmpty)
        XCTAssertEqual(y.links.count, 1)
    }

    func testExistingTrustSurvivesStorageOutage() {
        let file = dir.appendingPathComponent("tvs.json")
        let t = tv { _, n in
            if n == 0 { return ["tvId": "tv-a", "trustV": "1", "trustKey": String(repeating: "c", count: 32)] }
            try? FileManager.default.removeItem(at: file)
            try? FileManager.default.createDirectory(at: file, withIntermediateDirectories: false)
            return ["tvId": "tv-a", "trustV": "1"]
        }
        cast(t)
        streaming(t)
        t.links[0].drop()
        wait("已保存的授权重连") { t.links.count == 2 }
        streaming(t)
        XCTAssertNotNil(t.links.last?.hello.get("trustMac"))
    }

    func testNetworkRetryLimitsAndLocalFailures() {
        XCTAssertNil(ConnectFailure.classify(TvStore.AcceptanceFailure.deleted))
        XCTAssertNil(ConnectFailure.classify(TvStore.AcceptanceFailure.saveFailed))
        for failure in [ConnectFailure.handshake, .unreachable, .refused] {
            let retry = RetryPolicy(0)
            XCTAssertEqual(retry.onFailure(119_999, failure), 1)
            XCTAssertNil(retry.onFailure(120_000, failure))
            retry.onConnected()
            XCTAssertEqual(retry.onLost(130_000), 1_000)
            XCTAssertEqual(retry.onFailure(159_999, failure), 1)
            XCTAssertNil(retry.onFailure(160_000, failure))
        }
    }

    func testMissingTrustIdentityRetriesAsHandshake() {
        let t = tv { _, n in n == 0 ? ["trustKey": String(repeating: "a", count: 32)] : [:] }
        cast(t)
        wait("无编号的授权属于握手错误") { engine.snapshot.hint == "handshake" }
        XCTAssertEqual(engine.snapshot.phase, .connecting)
        XCTAssertNil(engine.snapshot.endCode)
        XCTAssertTrue(t.links.first?.types().isEmpty == true)
        streaming(t)
        XCTAssertEqual(t.links.count, 2)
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

    private func waitId(_ kv: KeyValues) throws -> String {
        let value = try XCTUnwrap(kv.get("waitId"))
        XCTAssertEqual(value.utf8.count, 32)
        XCTAssertTrue(value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) })
        return value
    }

    func testOversizeSenderStillFitsLegacyHandshakeLimit() throws {
        var info = SenderInfo(name: String(repeating: "镜投📱", count: 1000))
        info.model = String(repeating: "设备", count: 1000)
        let t = tv() // 老电视不回 waitId
        engine = SessionEngine(media: media, store: store, tv: t.record(), settings: CastSettings(), info: info) { _ in }
        engine.start()
        streaming(t)
        let hello = try XCTUnwrap(t.links.first?.hello)
        XCTAssertEqual(hello.get("proto"), "1")
        XCTAssertLessThanOrEqual(hello.encode().count, 4096)
        XCTAssertGreaterThan(hello.encode().count, 4092)
        XCTAssertTrue(info.name.hasPrefix(try XCTUnwrap(hello.get("name"))))
        XCTAssertTrue(info.model.hasPrefix(try XCTUnwrap(hello.get("model"))))
        let round = try waitId(hello)
        XCTAssertFalse(TrustProof.redact(hello).contains(round))
    }

    func testBusyStopAndRepeatedCandidateCancellation() throws {
        let y = tv { _, _ in ["accepted": "0", "reason": "busy"] }
        cast(y)
        wait("首连排队") { engine.snapshot.hint == "busy" }
        engine.stop("cancelled")
        XCTAssertTrue(engine.waitUntilEnded(timeout: 2))
        XCTAssertEqual(engine.snapshot.endCode, "cancelled")
        wait("纯 busy 也撤回", 1) { y.withdrawals.count == 1 }
        let x = tv()
        cast(x)
        streaming(x)
        for n in 2...3 {
            engine.switchTv(to: y.record())
            wait("候选排队") { engine.snapshot.hint == "busy" }
            engine.switchTv(to: x.record())
            wait("取消且原连接还在") { engine.snapshot.switchingTo == nil && engine.snapshot.phase == .streaming }
            wait("每轮一次撤回", 1) { y.withdrawals.count == n }
        }
        XCTAssertEqual(y.links.count, 3)
        XCTAssertEqual(y.withdrawals.count, 3)
        let rounds = try y.links.map { try waitId($0.hello) }
        XCTAssertEqual(Set(rounds).count, 3)
        XCTAssertEqual(try y.withdrawals.map(waitId), rounds)
        XCTAssertTrue(y.withdrawals.allSatisfy { $0.encode().count <= 4096 })
        XCTAssertTrue(y.withdrawals.allSatisfy { $0.get("id") == store.phoneId && $0.get("reason") == "user" })
        XCTAssertFalse(x.links[0].closed)
    }

    func testBusyThenConfirmReusesWaitIdOnReconnect() throws {
        let t = tv { _, n in
            n == 0 ? [:] : ["accepted": "0", "reason": n == 1 ? "busy" : "need_confirm"]
        }
        cast(t)
        streaming(t)
        try XCTUnwrap(t.links.first).drop()
        wait("重连排队") { engine.snapshot.hint == "busy" }
        wait("轮到确认") { engine.snapshot.hint == "need_confirm" }
        engine.stop()
        XCTAssertTrue(engine.waitUntilEnded(timeout: 2))
        wait("撤回") { t.withdrawals.count == 1 }
        let rounds = try t.links.map { try waitId($0.hello) }
        XCTAssertEqual(rounds.count, 3)
        XCTAssertNotEqual(rounds.first, rounds.last)
        XCTAssertEqual(Set(rounds.dropFirst()).count, 1)
        XCTAssertEqual(try t.withdrawals.map(waitId), Array(rounds.suffix(1)))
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

    func testCancelledCandidateCannotInterruptLaterReconnect() throws {
        let ready = DispatchSemaphore(value: 0), resume = DispatchSemaphore(value: 0), reply = DispatchSemaphore(value: 0)
        defer { resume.signal(); reply.signal() }
        let x = tv { _, n in
            if n == 1 { _ = reply.wait(timeout: .now() + 5) }
            return [:]
        }
        let y = tv()
        cast(x)
        streaming(x)
        engine.beforeCandidateCommit = {
            ready.signal()
            _ = resume.wait(timeout: .now() + 5)
        }
        engine.switchTv(to: y.record())
        XCTAssertEqual(ready.wait(timeout: .now() + 2), .success)
        engine.switchTv(to: x.record())
        wait("取消已完成") { self.engine.snapshot.endCode == "switch_cancelled" }
        try XCTUnwrap(x.links.first).drop()
        wait("旧电视的重连握手阻塞") { x.links.count >= 2 }
        resume.signal()
        wait("候选已关闭") { y.links.first?.closed == true }
        reply.signal()
        streaming(x)
        XCTAssertEqual(x.links.count, 2, "作废的候选不能让已发出的第二次 HELLO 失效")
        XCTAssertFalse(try XCTUnwrap(x.links.dropFirst().first).closed)
    }

    func testLiveCandidateInterruptsBlockedReconnect() throws {
        let reply = DispatchSemaphore(value: 0), approve = Locked(false)
        defer { reply.signal() }
        let x = tv { _, n in
            if n == 1 { _ = reply.wait(timeout: .now() + 5) }
            return [:]
        }
        let y = tv { _, _ in approve.with { $0 } ? [:] : ["accepted": "0", "reason": "busy"] }
        cast(x)
        streaming(x)
        engine.switchTv(to: y.record())
        wait("等候选") { engine.snapshot.hint == "busy" }
        try XCTUnwrap(x.links.first).drop()
        wait("X 重连中") { x.links.count == 2 }
        approve.with { $0 = true }
        wait("不等 X 回包就接上 Y", 2) { engine.snapshot.tv?.port == y.port && engine.snapshot.phase == .streaming }
        XCTAssertEqual(x.links.count, 2)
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

    // MARK: 不投错

    private func used(_ id: String, _ port: Int) -> TvRecord {
        let r = TvRecord(id: id, tvId: id, name: "示例\(id)", host: "127.0.0.1", port: port)
        store.remember(r, used: false)
        return r
    }
    private func said(_ id: String, _ port: Int) -> FoundTv { FoundTv(name: "示例\(id)", host: "127.0.0.1", port: port, tvId: id) }
    private var ports: [String: Int] { Dictionary(uniqueKeysWithValues: store.records().map { ($0.tvId ?? "无", $0.port) }) }
    private func video(_ t: FakeTv) -> Int { t.links.reduce(0) { $0 + $1.count(MsgType.videoFormat) + $1.count(MsgType.videoData) } }

    /// 记录还没来得及改、搜索包也被挡了：连上才发现是另一台。不投，不再去连；要投的那台从别处出现了就投它。
    func testAnotherTvAnswersAtTheAddress() {
        let a = tv { _, _ in ["tvId": "aa01"] }, b = tv { _, _ in ["tvId": "bb02"] }
        _ = used("aa01", 9)
        let want = used("bb02", a.port)
        cast(a, as: want)
        wait("当作连不上") { engine.snapshot.hint == "unreachable" }
        wait("又试一次", 6) { home.with { $0.looks } > 0 }
        XCTAssertEqual(ports, ["aa01": a.port, "bb02": a.port])
        XCTAssertEqual(engine.snapshot.phase, .connecting)
        home.with { $0.answers = [said("aa01", a.port), said("bb02", b.port)] }
        streaming(b)
        XCTAssertEqual(a.links.count, 1)
        XCTAssertEqual(video(a), 0)
        wait("和它断开") { a.links[0].closed }
        XCTAssertEqual(a.links[0].last(MsgType.bye)?.get("reason"), Proto.byeUser)
        XCTAssertEqual(ports, ["aa01": a.port, "bb02": b.port])
        XCTAssertEqual(engine.snapshot.tv?.port, b.port)
        XCTAssertEqual(media.now { $0.starts }, 1)
    }

    /// 刚扫过 bb02 的码，那个地址上接的却是记录里的 aa01：aa01 新发的密钥记在它自己名下，别的凭证一样不动。
    /// 之后找到 bb02，令牌还在；aa01 也能直接投。
    func testAnotherTvLeavesTheTrustAlone() {
        let old = "00112233445566778899aabbccddeeff", new = "ffeeddccbbaa99887766554433221100"
        let says: [(String, [String: String])] = [
            ("接受了", ["tvId": "aa01", "trustV": "1", "trustKey": new]),
            ("回绝了", ["tvId": "aa01", "trustV": "1", "accepted": "0", "reason": "need_confirm", TrustProof.keyConfirmFor: TrustProof.confirmFirst]),
        ]
        for (what, ack) in says {
            for known in [true, false] {
                store = TvStore(directory: dir.appendingPathComponent("\(what)\(known)"), secrets: NoSecrets(), signal: "test.\(UUID().uuidString)")
                let a = tv { _, _ in ack }, b = tv { _, _ in ["tvId": "bb02", "trustV": "1", "trustKey": new] }
                home.with { $0.answers = [] }
                func trusted(_ id: String, _ port: Int) {
                    var kv = KeyValues()
                    for (k, v) in ["tvId": id, "trustV": "1", "trustKey": old] { kv.put(k, v) }
                    store.accepted(host: "127.0.0.1", port: port, ack: kv, since: 0)
                    store.scanned(DiscoveryQr.Info(hosts: ["127.0.0.1"], port: port, tvId: id, name: nil, token: id == "aa01" ? "WXYZ2345" : "ABCD2345"))
                }
                if known { trusted("aa01", 9) }
                trusted("bb02", a.port)
                _ = used("aa01", 9)
                var want = store.book().trust
                cast(a, as: used("bb02", a.port))
                wait("当作连不上") { engine.snapshot.hint == "unreachable" }
                if what == "接受了" {
                    if known { want[1].key = new } else {
                        var t = TvBook.Trust()
                        (t.tvId, t.key, t.hasKey) = ("aa01", new, true)
                        want.insert(t, at: 0)
                    }
                }
                let plain = { (t: TvBook.Trust) in var t = t; t.ctr = 0; return t }
                XCTAssertEqual(store.book().trust.map(plain), want.map(plain), "\(what) \(known)")
                home.with { $0.answers = [said("aa01", a.port), said("bb02", b.port)] }
                streaming(b)
                XCTAssertEqual(b.links[0].hello.get("qrToken"), "ABCD2345", "\(what) \(known)")
                engine.stop()
                wait("结束") { engine.snapshot.phase == .ended }
                var kv = KeyValues()
                kv.put("id", store.phoneId)
                _ = store.sign(&kv, host: "127.0.0.1", port: a.port, tvId: "aa01")
                let key = what == "接受了" ? new : known ? old : nil
                if let key { XCTAssertTrue(TrustProof.verify(TrustProof.read(kv), key: key, tvId: "aa01", phoneId: store.phoneId), "\(what) \(known)") }
            }
        }
    }

    /// 搜过了，知道那个地址上是另一台：一次都不连它，等到最后也是连不上。
    func testKnownToBeAnotherTv() {
        let a = tv { _, _ in ["tvId": "aa01"] }
        _ = used("aa01", a.port)
        for (id, host) in [("cc03", "192.0.2.7"), ("dd04", "tv.example")] {
            store.remember(TvRecord(id: id, tvId: id, name: "示例\(id)", host: host, port: 27183), used: false)
        }
        home.with { $0.answers = [said("aa01", a.port)] }
        cast(a, as: used("bb02", a.port))
        store.accepted(host: "192.0.2.9", port: 9, ack: { var a = KeyValues(); a.put("tvId", "aa01"); return a }(), since: 0)
        wait("试了四次", 9) { home.with { $0.looks } > 3 }
        XCTAssertEqual(home.with { $0.sweeps.prefix(4) }, [true, false, false, true], "整个网段隔几次才问一遍")
        XCTAssertEqual(home.with { Set($0.hosts) }, ["127.0.0.1", "192.0.2.7", "192.0.2.9"], "记着的、以前连上过的都问，主机名不问")
        XCTAssertEqual(engine.snapshot.hint, "unreachable")
        XCTAssertTrue(a.links.isEmpty)
        engine.stop()
        wait("结束") { engine.snapshot.phase == .ended }
        XCTAssertTrue(a.withdrawals.isEmpty)
    }

    /// 等着连的时候，名单那边搜到它换了地址：下一次直接连新地址，不用找。停的时候也去新地址撤回。
    func testFollowsTheRecordWhileWaiting() {
        let b = tv { _, _ in ["tvId": "bb02"] }
        cast(b, as: used("bb02", 9))
        wait("连不上") { engine.snapshot.hint != nil }
        store.applyFound([said("bb02", b.port)])
        streaming(b)
        XCTAssertEqual(home.with { $0.looks }, 0)
        engine.stop()
        wait("结束") { engine.snapshot.phase == .ended }

        let old = tv { _, _ in ["tvId": "bb02", "accepted": "0", "reason": "need_confirm"] }, now = tv()
        cast(old, as: used("bb02", old.port))
        wait("等确认") { engine.snapshot.hint == "need_confirm" }
        store.applyFound([said("bb02", now.port)])
        engine.stop()
        wait("撤回") { now.withdrawals.count == 1 }
        XCTAssertTrue(old.withdrawals.isEmpty)
    }

    /// 连上过一次就重新数：下次断了，第一次找就问整个网段。
    func testSweepsAgainAfterConnecting() {
        let a = tv { _, _ in ["tvId": "aa01"] }
        _ = used("bb02", a.port)
        cast(a, as: used("aa01", a.port))
        streaming(a)
        a.links[0].drop()
        wait("又接上") { a.links.count == 2 }
        XCTAssertEqual(home.with { $0.sweeps }, [true, true])
    }

    /// 同一个地址记着两台，投真在那里的那台：照常，搜索包被挡也一样。
    func testSharedAddressStillCasts() {
        for heard in [true, false] {
            let a = tv { _, _ in ["tvId": "aa01"] }
            _ = used("bb02", a.port)
            home.with { $0.answers = heard ? [said("aa01", a.port)] : [] }
            cast(a, as: used("aa01", a.port))
            streaming(a)
            engine.stop()
            wait("结束") { engine.snapshot.phase == .ended }
        }
    }

    /// 另一台说要在电视上确认：不等它，让它把提示收起来。
    func testAnotherTvAsksToConfirm() {
        let a = tv { _, _ in ["tvId": "aa01", "accepted": "0", "reason": "need_confirm"] }
        _ = used("aa01", 9)
        cast(a, as: used("bb02", a.port))
        wait("撤回") { a.withdrawals.count == 1 }
        wait("当作连不上") { engine.snapshot.hint == "unreachable" }
        XCTAssertEqual(engine.snapshot.phase, .connecting)
        XCTAssertFalse(shots.with { $0.contains { $0.phase == .waitingConfirm } })
    }

    /// 断线重连时地址已经换给了另一台：不接到那台上，找到原来那台接着投。
    func testReconnectFollowsTheTv() {
        let a = tv { _, n in ["tvId": n == 0 ? "bb02" : "aa01"] }, b = tv { _, _ in ["tvId": "bb02"] }
        _ = used("aa01", 9)
        cast(a, as: used("bb02", a.port))
        streaming(a)
        home.with { $0.answers = [said("bb02", b.port)] }
        a.links[0].drop()
        wait("换到新地址", 8) { (b.links.last?.count(MsgType.videoData) ?? 0) > 5 }
        XCTAssertEqual(a.links.dropFirst().reduce(0) { $0 + $1.count(MsgType.videoData) }, 0)
        XCTAssertEqual(ports, ["aa01": a.port, "bb02": b.port])
    }

    /// 投着一台时换到另一台，那个地址上却是第三台：不换过去，原来的接着投。
    func testSwitchDoesNotReachAnotherTv() {
        let c = tv { _, _ in ["tvId": "cc03"] }, a = tv { _, _ in ["tvId": "aa01"] }
        _ = used("aa01", 9)
        let want = used("bb02", a.port)
        cast(c, as: used("cc03", c.port))
        streaming(c)
        engine.switchTv(to: want)
        wait("连过一次") { a.links.count == 1 }
        wait("又试一次", 6) { home.with { $0.looks } > 0 }
        XCTAssertEqual(engine.snapshot.tv?.tvId, "cc03")
        XCTAssertEqual(engine.snapshot.phase, .streaming)
        XCTAssertEqual(a.links.count, 1)
        XCTAssertEqual(video(a), 0)
        XCTAssertFalse(c.links[0].closed)
    }

    /// 报了个没见过的编号：是这台重装过，照投，还是那条记录。
    func testTvWithNewIdStillCasts() {
        let t = tv { _, _ in ["tvId": "dd04"] }
        cast(t, as: used("bb02", t.port))
        streaming(t)
        wait("记录更新") { ports == ["dd04": t.port] }
        XCTAssertEqual(store.records()[0].id, "bb02")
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
