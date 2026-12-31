import XCTest
@testable import MirrorKit

final class SlimWP6ParityTests: XCTestCase {
    /// 固定旧格式，不让编码器和解码器同时改名时仍然通过。
    func testSharedSnapshotKeysAndInitializer() throws {
        let json = """
        {
          "phase":{"reconnecting":{}}, "scope":"singleWindow", "startedAt":1, "phaseSince":2,
          "tv":{"id":"row","tvId":"aa01","name":"客厅","customName":"家","host":"tv","port":42,"lastUsed":3,"online":true},
          "waitLeftMs":11,"retryAfterMs":12,"hint":"unreachable","switchingTo":{"id":"b","name":"B","host":"b","port":43},
          "endCode":"switch_trust_save_failed",
          "settings":{"mode":"quality","fit":"cover","maxHeight":720,"cropBlackBars":true,"sendAudio":false},
          "pipeline":"codec","videoWidth":1280,"videoHeight":720,"fps":30,"bitrateKbps":9000,
          "rttMs":41,"latencyMs":82,"dropped":7,"audioOn":true,"networkSlow":false,
          "slowAdvice":{"tip":"res720","popup":2},"blackScreen":true
        }
        """
        let tv = TvRecord(id: "row", tvId: "aa01", name: "客厅", customName: "家", host: "tv", port: 42,
                          lastUsed: Date(timeIntervalSinceReferenceDate: 3), online: true)
        let snap = SessionSnapshot(
            phase: .reconnecting, tv: tv, scope: .singleWindow, startedAt: Date(timeIntervalSinceReferenceDate: 1),
            phaseSince: Date(timeIntervalSinceReferenceDate: 2), waitLeftMs: 11, retryAfterMs: 12, hint: "unreachable",
            switchingTo: TvRecord(id: "b", name: "B", host: "b", port: 43), endCode: "switch_trust_save_failed",
            settings: CastSettings(mode: .quality, fit: .cover, maxHeight: 720, cropBlackBars: true, sendAudio: false),
            pipeline: "codec", videoWidth: 1280, videoHeight: 720, fps: 30, bitrateKbps: 9000,
            rttMs: 41, latencyMs: 82, dropped: 7, audioOn: true, networkSlow: false,
            slowAdvice: SlowAdvice(tip: .res720, popup: 2), blackScreen: true)
        let data = Data(json.utf8)
        XCTAssertEqual(try JSONDecoder().decode(SessionSnapshot.self, from: data), snap)
        XCTAssertEqual(try JSONSerialization.jsonObject(with: JSONEncoder().encode(snap)) as? NSDictionary,
                       try JSONSerialization.jsonObject(with: data) as? NSDictionary)
    }

    func testLegacyCardAndModes() throws {
        let json = #"{"phase":"casting","tv":"旧电视","mode":"low_latency"}"#
        let legacy = try JSONDecoder().decode(CastCardState.self, from: Data(json.utf8))
        XCTAssertNil(legacy.tvCode)
        XCTAssertEqual(legacy.title.text, "正在投到旧电视")
        for phase in [SessionPhase.streaming, .reconnecting] {
            for mode in [CastMode.lowLatency, .quality] {
                let snap = SessionSnapshot(phase: phase, settings: CastSettings(mode: mode))
                let card = try XCTUnwrap(CastCardState(snap))
                let note = CastNote.casting(snap)
                XCTAssertEqual(card.detail.text, mode == .lowLatency ? "跟手模式" : "观影模式")
                XCTAssertEqual(note.body, card.detail.text)
                XCTAssertEqual(card.switchTo, mode == .lowLatency ? .quality : .lowLatency)
                XCTAssertEqual(note.switchTo, card.switchTo)
            }
        }
    }

    func testTrustCapsAndNonconsecutiveUndo() throws {
        var book = TvBook()
        for i in 1...14 {
            let hosts = (1...8).map { "tv-\(i)-\($0)" }
            book.remember(name: nil, host: hosts[0], port: 27183, tvId: "tv-\(i)")
            book.scanned(hosts: hosts, port: 27183, tvId: "tv-\(i)", token: "ABCD2345", wallMs: 1)
        }
        XCTAssertEqual(book.history.count, 8)
        XCTAssertEqual(book.trust.count, 12)
        XCTAssertEqual(book.trust.first?.addrs, (1...6).map { "tv-14-\($0):27183" })
        let old = book
        let victims = [0, 3, 7].map { old.history[$0] }.map { TvBook.Victim(host: $0.host, port: $0.port, tvId: $0.tvId) }
        let undo = book.delete(victims)
        XCTAssertEqual(book.history.count, 5)
        XCTAssertEqual(book.trust.count, 9)
        book.restore(undo)
        XCTAssertEqual(book.history, old.history)
        XCTAssertEqual(book.trust, old.trust)
    }
}
