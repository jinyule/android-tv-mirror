@testable import MirrorKit
import XCTest

final class InvariantTests: XCTestCase {
    func testClockNeverWraps() {
        var c = ClockSync()
        XCTAssertEqual(c.addSample(0, .max, .max, 0), 0)
        XCTAssertEqual(c.offsetUs, .max)
        XCTAssertEqual(c.localToRemote(1), .max)
        XCTAssertEqual(c.remoteToLocal(-2), .min)
        var huge = ClockSync()
        XCTAssertEqual(huge.addSample(0, 0, 0, .max - 1), .max - 1)
        XCTAssertEqual(huge.addSample(0, 0, 0, .max), .max)
        var invalid = ClockSync()
        XCTAssertEqual(invalid.addSample(.max, 0, 0, .min), -1)
        XCTAssertFalse(invalid.hasEstimate)
    }

    func testFreshConfirmationAfterLoss() {
        let r = RetryPolicy(0)
        r.onConnected()
        XCTAssertFalse(r.withdrawConfirmationRequest())
        XCTAssertEqual(r.onLost(20), 1000)
        XCTAssertFalse(r.withdrawConfirmationRequest(firstOnly: true))
        XCTAssertFalse(r.sawConfirmationRequest())
        XCTAssertFalse(r.withdrawConfirmationRequest(firstOnly: true))
        XCTAssertTrue(r.withdrawConfirmationRequest())
        XCTAssertFalse(r.withdrawConfirmationRequest())
    }

    func testLargeReportDoesNotOverflowRate() {
        let cc = CongestionController(actions: nil, mode: .lowLatency, maxBitrate: .max,
                                      audioOn: true, initialSentBytes: 0, nowUs: 0)
        cc.onSent(.max, startUs: 0)
        cc.onReport(bytes: 0, nowUs: 0)
        cc.onReport(bytes: .max / 2, nowUs: 300_000)
        XCTAssertEqual(cc.snapshot().inflightBytes, .max - .max / 2)
        cc.onSent(1, startUs: 310_000)
        cc.onReport(bytes: .max, nowUs: .max)
        XCTAssertEqual(cc.snapshot().sentBytes, .max)
        XCTAssertEqual(cc.snapshot().inflightBytes, 0)
    }

    func testSendBufferBounds() {
        XCTAssertEqual(Connection.sendBufferBytes(videoBps: .max, rttUs: .max), 1 << 20)
        XCTAssertEqual(CongestionController.bitsPerSecond(.max, .max), 8_000_000)
        XCTAssertEqual(CongestionController.bitsPerSecond(.max, 1), .max)
        XCTAssertEqual(Connection.sendBufferBytes(videoBps: 8_000_000, rttUs: .max), 1 << 20)
        XCTAssertEqual(Connection.sendBufferBytes(videoBps: 8_000_000, rttUs: .min), 238_720)
    }
}
