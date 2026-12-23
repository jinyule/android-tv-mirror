import XCTest
@testable import MirrorKit

final class ContractsTests: XCTestCase {
    /// 快照要经共享组在扩展和 App 之间传，编解码必须一致。
    func testSnapshotRoundTrip() throws {
        var s = SessionSnapshot()
        s.phase = .streaming
        s.tv = TvRecord(id: "a", tvId: "t", name: "客厅", host: "tv.local", port: 1)
        s.fps = 60
        let data = try JSONEncoder().encode(s)
        XCTAssertEqual(try JSONDecoder().decode(SessionSnapshot.self, from: data), s)
    }
}
