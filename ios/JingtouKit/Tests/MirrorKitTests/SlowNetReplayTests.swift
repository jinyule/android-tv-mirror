@testable import MirrorKit
import XCTest

/// 「网络慢」的门槛用每秒数据回放，和安卓读同一份（sender/src/test/resources/slownet.tsv）。
final class SlowNetReplayTests: XCTestCase {
    func testReplay() throws {
        let root = URL(fileURLWithPath: #filePath).pathComponents.dropLast(5).joined(separator: "/").dropFirst()
        let text = try String(contentsOfFile: root + "/sender/src/test/resources/slownet.tsv", encoding: .utf8)
        var name = "", want: Int?, got: Int?, second = 0, judge = SlowNetJudge(), checked = 0
        func close() {
            guard !name.isEmpty else { return }
            XCTAssertEqual(got, want, name)
            checked += 1
        }
        for line in text.split(separator: "\n") where !line.hasPrefix("#") {
            let f = line.split(separator: "\t").map(String.init)
            if f[0] == "seg" {
                close()
                (name, want, got, second, judge) = (f[1], Int(f[3]), nil, 0, SlowNetJudge())
                if let quiet = Int64(f[2]), quiet > 0 { judge.reset(0, quietMs: quiet) }
                continue
            }
            let n = f.dropFirst(2).map { Int64($0)! }
            second += 1
            judge.tick(Int64(second - 1) * 1000, .init(mode: f[1] == "quality" ? .quality : .lowLatency, bitrate: Int(n[0]), maxBitrate: Int(n[1]),
                                                       sendBps: n[2], audio: n[3] == 1, delayMs: n[4], rttMs: n[5], congested: n[6] == 1,
                                                       congestionEvents: n[7], stalls: n[8]))
            if got == nil, judge.slow { got = second }
        }
        close()
        XCTAssertGreaterThan(checked, 20)
    }
}
