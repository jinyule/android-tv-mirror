import CoreText
@testable import MirrorKit
import XCTest

/// 电视在卡片、按钮、通知、列表里写成什么。
final class TvNameTests: XCTestCase {
    static let id = "7f3a41c8-0000-4000-8000-000000000001"
    static let long = "示例电视名字特别长一共二十四个字用来看放不放得下"

    private func tv(_ name: String, custom: String? = nil, id: String? = TvNameTests.id, port: Int = 27183) -> TvRecord {
        TvRecord(id: "a", tvId: id, name: name, customName: custom, host: "10.0.0.5", port: port)
    }
    private func snap(_ tv: TvRecord?, _ phase: SessionPhase = .streaming, code: String? = nil) -> SessionSnapshot {
        SessionSnapshot(phase: phase, tv: tv, endCode: code)
    }

    func testNameWithCode() {
        XCTAssertEqual(tv("示例电视").showName, "示例电视-7F3A")
        XCTAssertEqual(tv(" 示例电视 ").showName, "示例电视-7F3A")
        XCTAssertEqual(tv("示例电视-7F3A").showName, "示例电视-7F3A", "已经带了的不拼两遍")
        XCTAssertEqual(tv("示例电视-7F3A").shown, TvName(name: "示例电视", code: "-7F3A"))
        XCTAssertEqual(tv("示例电视", id: nil).showName, "示例电视", "老电视没有编号")
        XCTAssertEqual(tv("示例电视", custom: "").showName, "示例电视-7F3A")
    }

    func testOwnNameHasNoCode() {
        let t = tv("示例电视", custom: "客厅")
        XCTAssertEqual(t.shown, TvName(name: "客厅"))
        XCTAssertEqual(t.originalName, "示例电视-7F3A")
        XCTAssertTrue(t.renamed)
    }

    func testAddressHasNoCode() {
        XCTAssertEqual(tv("10.0.0.5").showName, "10.0.0.5")
        XCTAssertEqual(tv("").showName, "10.0.0.5")
        XCTAssertEqual(tv("10.0.0.5:27190", port: 27190).showName, "10.0.0.5:27190")
    }

    /// 截的是名字，短号留着；英文算半个字，拼出来的表情不拆开。
    func testFitted() {
        XCTAssertEqual(tv("示例电视").shown.fitted(7), "示例电视-7F3A", "正好放下的不截")
        XCTAssertEqual(tv(Self.long).shown.fitted(10), "示例电视名字…-7F3A")
        XCTAssertEqual(tv("Example TV in the living").shown.fitted(10), "Example TV i…-7F3A")
        XCTAssertEqual(tv("示例👨‍👩‍👧‍👦的大电视机").shown.fitted(8), "示例👨‍👩‍👧‍👦…-7F3A")
        XCTAssertEqual(tv("示例电视", custom: "一二三四五六七八九十").shown.fitted(6), "一二三四五…", "自己起的没有短号")
        for w in 1...30 { XCTAssertTrue(tv(Self.long).shown.fitted(w).hasSuffix("-7F3A")) }
    }

    /// 估的宽度不能比系统字体画出来的窄，也不能宽得离谱。
    func testWidthAgainstTheRealFont() {
        func real(_ s: String) -> Double {
            [12, 13, 15, 17].map { size -> Double in
                let font = CTFontCreateUIFontForLanguage(.system, size, "zh-Hans" as CFString)!
                func line(_ s: String) -> Double {
                    let t = NSAttributedString(string: s, attributes: [NSAttributedString.Key(kCTFontAttributeName as String): font])
                    return CTLineGetTypographicBounds(CTLineCreateWithAttributedString(t), nil, nil, nil)
                }
                return line(s) / (line("示例电视") / 4) * 100
            }.max()!
        }
        for c in (0x20...0x7E).map({ String(UnicodeScalar(UInt8($0))) }) + ["é", "Ж", "Щ", "あ", "한", "電", "·", "📺", "👨‍👩‍👧‍👦", "🇨🇳", "❤️"] {
            let ten = String(repeating: c, count: 10)
            XCTAssertGreaterThanOrEqual(Double(TvName.width(ten)) + 0.01, real(ten), c)
        }
        for name in ["示例电视", "SKYWORTH TV 55E6200", "55E6200", "WWMMWWMM", "Example TV in the living", "示例📺客厅👨‍👩‍👧‍👦大屏电视", Self.long] {
            for id in [Self.id, "dddd0000-1", "wwmm0000-1", "11110000-1"] {
                let n = tv(name, id: id).shown
                XCTAssertLessThan(Double(TvName.width(n.full)), real(n.full) * 1.1, n.full)
                for w in [7, 10, 14] { XCTAssertLessThanOrEqual(real(n.fitted(w)), Double(w * 100), n.fitted(w)) }
            }
        }
    }

    /// 卡片、按钮、通知和列表写的是同一个名字。
    func testSameNameEverywhere() {
        for t in [tv("示例电视"), tv("示例客厅大屏电视"), tv("示例📺电视"), tv("示例电视", custom: "客厅")] {
            let s = snap(t), n = t.showName
            XCTAssertEqual(CastCardState(s)?.title.text, "正在投到" + n)
            XCTAssertEqual(CastCardState(snap(t, .waitingConfirm))?.detail.text, "在\(n)上按「确认」")
            XCTAssertEqual(CastControlFace(s).text, t.shown.fitted(7))
            XCTAssertEqual(CastNote.casting(s).body, n + " · 跟手模式")
        }
        XCTAssertEqual(CastCardState(snap(nil))?.title.text, "正在投到电视")
        XCTAssertEqual(CastControlFace(snap(nil)).text, "正在投屏")
        XCTAssertEqual(CastNote.casting(snap(nil)).body, "跟手模式")
    }

    func testLongNameKeepsCode() throws {
        let t = tv(Self.long), s = snap(t), full = Self.long + "-7F3A"
        let card = try XCTUnwrap(CastCardState(s))
        XCTAssertEqual(card.title.tv, TvName(name: Self.long, code: "-7F3A"))
        XCTAssertEqual(card.title.text, "正在投到" + full, "旁白念完整的")
        let face = CastControlFace(s)
        XCTAssertEqual(face.text, "示例电…-7F3A")
        XCTAssertEqual(CastControlFace(s, bigText: true).text, "示例…-7F3A")
        let note = CastNote.casting(s)
        XCTAssertFalse(note.title.contains("示例"), "标题只有一行，字号大了会截掉短号")
        XCTAssertEqual(note.body, full + " · 跟手模式")
    }

    /// 装新版时上一版的卡片可能还在：它没有短号那一项。
    func testReadsCardFromOlderVersion() throws {
        let old = #"{"phase":"casting","tv":"客厅","mode":"quality"}"#
        XCTAssertEqual(try JSONDecoder().decode(CastCardState.self, from: Data(old.utf8)).title.text, "正在投到客厅")
    }
}
