@testable import MirrorKit
import XCTest

/// 从图标进来等电视在线的那 2.5 秒。
final class LaunchWaitTests: XCTestCase {
    private var w = LaunchWait(tvId: "a")

    private func tick(_ selected: String? = "a", panel: Bool = false, online: Bool = false) -> LaunchWait.Step {
        w.tick(selected: selected, panelOpen: panel, online: online)
    }

    func testStartsOnceOnline() {
        XCTAssertEqual(tick(), .wait)
        XCTAssertEqual(tick(online: true), .start)
    }

    func testNotFoundAfterTwoAndAHalfSeconds() {
        for _ in 1..<25 { XCTAssertEqual(tick(), .wait) }
        XCTAssertEqual(tick(), .notFound)
        XCTAssertEqual(25 * LaunchWait.tickMs, 2_500)
    }

    /// 改了主意的，电视在线了也不开始；换回来、关掉面板也不接着等。
    func testPickingAnotherTvDropsIt() {
        XCTAssertEqual(tick(), .wait)
        XCTAssertEqual(tick("b", online: true), .dropped)
        XCTAssertEqual(tick(online: true), .dropped)
    }

    func testOpeningAPanelDropsIt() {
        XCTAssertEqual(tick(), .wait)
        XCTAssertEqual(tick(panel: true, online: true), .dropped)
        XCTAssertEqual(tick(online: true), .dropped)
    }

    func testGoingToBackgroundDropsIt() {
        XCTAssertEqual(tick(), .wait)
        w.drop()
        XCTAssertEqual(tick(online: true), .dropped)
        XCTAssertEqual(tick(), .dropped)
    }
}
