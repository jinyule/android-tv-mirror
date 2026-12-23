import XCTest
@testable import MirrorMedia

final class MirrorMediaSmokeTests: XCTestCase {
    func testContractsVisible() {
        XCTAssertEqual(CastMode.lowLatency.rawValue, "low_latency")
    }
}
