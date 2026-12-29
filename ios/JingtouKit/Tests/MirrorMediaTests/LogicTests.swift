#if canImport(ScreenCaptureKit)
import ScreenCaptureKit
#endif
import XCTest
@testable import MirrorMedia

final class LayoutTests: XCTestCase {
    private func size(_ w: Int, _ h: Int, _ fit: FitMode = .contain, crop: UnitRect = .full, box: (Int, Int) = (1920, 1080)) -> [Int] {
        let l = EncodeLayout.make(srcWidth: w, srcHeight: h, barCrop: crop, fit: fit, boxLong: box.0, boxShort: box.1)
        return [l.width, l.height]
    }

    func testFit() {
        XCTAssertEqual(size(2800, 1260), [1920, 864])
        XCTAssertEqual(size(1260, 2800), [480, 1072])
        XCTAssertEqual(size(1260, 2800, box: (1280, 720)), [320, 720])
        XCTAssertEqual(size(2800, 1260, .cover), [1920, 1080])
        XCTAssertEqual(size(2800, 1260, .stretch), [1920, 1080])
        XCTAssertEqual(size(2160, 1620, .cover), [1920, 1080]) // iPad 4:3
        XCTAssertEqual(size(2160, 1620), [1440, 1072])
        XCTAssertEqual(size(1920, 1080, box: (1280, 720)), [1280, 720])
    }

    func testPortraitAlwaysWhole() {
        for f in FitMode.allCases {
            let l = EncodeLayout.make(srcWidth: 1620, srcHeight: 2160, barCrop: .full, fit: f, boxLong: 1920, boxShort: 1080)
            XCTAssertEqual([l.width, l.height], [800, 1072])
            XCTAssertEqual(l.crop, .full)
        }
    }

    func testCoverCrop() {
        let l = EncodeLayout.make(srcWidth: 2160, srcHeight: 1620, barCrop: .full, fit: .cover, boxLong: 1920, boxShort: 1080)
        XCTAssertEqual(l.crop.y0, 0.125, accuracy: 1e-6)
        XCTAssertEqual(l.crop.y1, 0.875, accuracy: 1e-6)
        XCTAssertEqual(l.crop.width, 1, accuracy: 1e-6)
    }

    func testBarCropTo169() {
        XCTAssertEqual(size(2800, 1260, crop: UnitRect(x0: 0.1, y0: 0, x1: 0.9, y1: 1)), [1920, 1080])
    }

    func testLimitsAndBitrate() {
        let caps = TvCaps(maxBitrate: 20_000_000, maxFps: 60, maxWidth: 1920, maxHeight: 1080)
        func rate(_ m: CastMode, _ h: Int, _ c: TvCaps) -> Int {
            let s = CastSettings(mode: m, maxHeight: h)
            return EncodeLimits.defaultBitrate(mode: m, limits: .make(caps: c, settings: s), tvMaxBitrate: c.maxBitrate, audio: true)
        }
        XCTAssertEqual(rate(.lowLatency, 1080, caps), 12_000_000)
        XCTAssertEqual(rate(.quality, 1080, caps), 18_000_000)
        XCTAssertEqual(rate(.lowLatency, 720, caps), 7_500_000)
        XCTAssertEqual(rate(.quality, 720, caps), 11_000_000)
        var small = caps
        small.maxBitrate = 10_000_000
        XCTAssertEqual(rate(.quality, 1080, small), 10_000_000 - 1_548_800)
    }

    /// 以真机抓到的画面为准：6 的上边在右侧，8 的上边在左侧。
    func testTurnFromSystemOrientation() {
        XCTAssertEqual([nil, 1, 3, 6, 8].map { Turn(orientation: $0) }, [.none, .none, .half, .cw270, .cw90])
    }

    func testTurnMapsBack() {
        let r = UnitRect(x0: 0.1, y0: 0.2, x1: 0.5, y1: 0.9)
        XCTAssertTrue(r.beforeTurn(.half).close(to: UnitRect(x0: 0.5, y0: 0.1, x1: 0.9, y1: 0.8)))
        XCTAssertTrue(r.beforeTurn(.cw90).close(to: UnitRect(x0: 0.2, y0: 0.5, x1: 0.9, y1: 0.9)))
        XCTAssertTrue(r.beforeTurn(.cw270).close(to: UnitRect(x0: 0.1, y0: 0.1, x1: 0.8, y1: 0.5)))
    }

    func testContentArea() {
        XCTAssertEqual(CapturePipeline.contentArea(CGRect(x: 0, y: 0, width: 500, height: 400), scale: 2, width: 1000, height: 800), .full)
        XCTAssertEqual(CapturePipeline.contentArea(CGRect(x: 0, y: 0, width: 250, height: 400), scale: 2, width: 1000, height: 800),
                       UnitRect(x0: 0, y0: 0, x1: 0.5, y1: 1))
        XCTAssertEqual(CapturePipeline.contentArea(CGRect(x: 0, y: 0, width: 5000, height: 400), scale: 2, width: 1000, height: 800), .full)
        XCTAssertEqual(CapturePipeline.within(UnitRect(x0: 0, y0: 0, x1: 0.5, y1: 1), .full), UnitRect(x0: 0, y0: 0, x1: 0.5, y1: 1))
    }
}

final class BlackTests: XCTestCase {
    private let s: Int64 = 1_000_000_000

    /// 四边黑、中间亮的剖面。
    private func profile(_ l: Int, _ t: Int, _ r: Int, _ b: Int, bright: Int = 200, w: Int = 1000, h: Int = 500) -> LumaProfile {
        var p = LumaProfile(colMax: .init(repeating: 0, count: w), colMin: .init(repeating: 0, count: w),
                            rowMax: .init(repeating: 0, count: h), rowMin: .init(repeating: 0, count: h))
        for x in l..<(w - r) { p.colMax[x] = bright }
        for y in t..<(h - b) { p.rowMax[y] = bright }
        return p
    }

    func testAnalyze() {
        XCTAssertEqual(BlackBarDetector.analyze(profile(100, 0, 100, 0)), UnitRect(x0: 0.1, y0: 0, x1: 0.9, y1: 1))
        XCTAssertEqual(BlackBarDetector.analyze(profile(20, 0, 20, 0)), .full) // 不到 3%
        XCTAssertEqual(BlackBarDetector.analyze(profile(80, 0, 0, 0)), .full) // 单侧不到 10%
        XCTAssertNil(BlackBarDetector.analyze(profile(0, 0, 0, 0, bright: 0)))
        XCTAssertNil(BlackBarDetector.analyze(profile(100, 0, 100, 0, bright: 40)))
        var withStrip = profile(150, 0, 150, 0)
        for x in 0..<30 { withStrip.colMax[x] = 255 } // 贴边的状态栏
        XCTAssertEqual(BlackBarDetector.analyze(withStrip)?.x0, 0.15)
    }

    func testHysteresis() {
        var d = BlackBarDetector()
        let bars = UnitRect(x0: 0.1, y0: 0, x1: 0.9, y1: 1)
        XCTAssertFalse(d.update(bars, nowNs: 0))
        XCTAssertFalse(d.update(bars, nowNs: s / 2))
        XCTAssertTrue(d.update(bars, nowNs: s))
        XCTAssertTrue(d.update(.full, nowNs: 2 * s)) // 放大立即
        XCTAssertEqual(d.current, .full)
        XCTAssertFalse(d.update(bars, nowNs: 3 * s))
        XCTAssertFalse(d.update(bars, nowNs: 7 * s)) // 冷却已经加倍到 6 秒
        XCTAssertTrue(d.update(bars, nowNs: 9 * s))
        XCTAssertFalse(d.update(nil, nowNs: 10 * s))
        XCTAssertEqual(d.current, bars)
    }

    func testPureBlack() {
        var p = profile(0, 0, 0, 0, bright: 0)
        for x in 0..<50 { p.colMax[x] = 255 } // 状态栏在四边 7% 以内
        XCTAssertTrue(BlackBarDetector.pureBlack(p))
        p.colMax[500] = 5
        XCTAssertFalse(BlackBarDetector.pureBlack(p))
    }

    func testSamplerRhythm() {
        var b = BlackSampler()
        b.onNewFrame(0)
        XCTAssertTrue(b.due(0))
        b.onSample(black: true, nowNs: 0)
        XCTAssertFalse(b.due(10 * s)) // 画面停住不再读，结论一直有效
        XCTAssertTrue(b.isBlack(10 * s))
        b.onNewFrame(10 * s)
        XCTAssertTrue(b.due(10 * s))
        XCTAssertFalse(b.isBlack(13 * s)) // 新画面两秒没读到，说不准
    }
}

final class ClockTests: XCTestCase {
    private let ms: Int64 = 1_000_000

    /// 每毫秒看一次，返回出帧时刻（毫秒）和时间戳（毫秒）。
    private func run(_ fps: Int, to end: Int64, frames: [Int64]) -> (at: [Int64], pts: [Int64]) {
        var c = FrameClock()
        c.configure(fps: fps, nowNs: 0)
        var at: [Int64] = [], pts: [Int64] = [], last: Int64 = 0
        let due = Set(frames)
        for t in 0...end {
            if due.contains(t) { c.arrived(t * ms); last = t * ms }
            if c.shouldDraw(t * ms) { at.append(t); pts.append(c.drawn(t * ms, sourcePtsNs: last) / ms) }
        }
        return (at, pts)
    }

    func testFutureFrameDoesNotShiftTheStream() {
        for delta in [-201, -200, 10, 200, 201, 10_000] {
            var c = FrameClock()
            let now = 1000 * ms
            c.configure(fps: 60, nowNs: now)
            c.arrived(now)
            let pts = c.drawn(now, sourcePtsNs: now + Int64(delta) * ms)
            XCTAssertEqual(pts, abs(delta) <= 200 ? now + Int64(delta) * ms : now)
            c.arrived(now + 17 * ms)
            let next = c.drawn(now + 17 * ms, sourcePtsNs: now + 17 * ms)
            XCTAssertGreaterThan(next, pts)
            XCTAssertLessThanOrEqual(next, now + 217 * ms)
        }
    }

    func testFollowsSource() {
        let src = (0..<30).map { Int64($0) * 33 }
        XCTAssertEqual(run(60, to: 1000, frames: src).at.filter { $0 < 990 }, src)
    }

    func testStaticScreenKeepsFlowing() {
        let r = run(60, to: 1000, frames: [0])
        XCTAssertEqual(r.at[1], 66, accuracy: 2)
        XCTAssertEqual(Double(r.at.count), 57, accuracy: 3)
        XCTAssertEqual(r.pts, r.pts.sorted())
    }

    func testLimitsFastSource() {
        let src = (0..<240).map { Int64($0) * 50 / 3 }
        let n = run(30, to: 4000, frames: src).at.filter { $0 >= 1000 && $0 < 4000 }.count
        XCTAssertEqual(Double(n), 90, accuracy: 3)
    }

    /// 画面不动时才接上电视（等确认、断线重连）：第一帧的时间戳要贴着现在，不能是最后一张画面到的时候。
    func testFirstFrameAfterLongWaitIsStampedNow() {
        let ms: Int64 = 1_000_000, t0: Int64 = 100_000 * ms
        for drawnBefore in [false, true] {
            var c = FrameClock()
            c.configure(fps: 60, nowNs: t0)
            c.arrived(t0)
            if drawnBefore { XCTAssertEqual(c.drawn(t0 + ms, sourcePtsNs: t0), t0) }
            let now = t0 + 20_000 * ms
            c.configure(fps: 60, nowNs: now)
            c.drawSoon()
            XCTAssertTrue(c.shouldDraw(now))
            XCTAssertEqual(c.drawn(now, sourcePtsNs: t0), now)
            // 接着的真画面照旧用采集时刻
            c.arrived(now + 30 * ms)
            XCTAssertEqual(c.drawn(now + 31 * ms, sourcePtsNs: now + 30 * ms), now + 30 * ms)
        }
    }

    func testGovernor() {
        var g = LoadGovernor()
        let s: Int64 = 1_000_000_000
        g.rebuilt(0)
        XCTAssertFalse(g.tick(nowNs: s, encoded: 30, skipped: 30, short: 0, busy: 1, freeMemory: nil, hot: false))
        var steps: [Int64] = []
        for t in Int64(4)...24 where g.tick(nowNs: t * s, encoded: 35, skipped: 25, short: 0, busy: 0.5, freeMemory: nil, hot: false) { steps.append(t) }
        XCTAssertEqual(steps, [12, 20])
        XCTAssertEqual(g.apply(EncodeLimits(boxLong: 1920, boxShort: 1080, fps: 60)), EncodeLimits(boxLong: 1280, boxShort: 720, fps: 30))
        var m = LoadGovernor()
        XCTAssertTrue(m.tick(nowNs: 0, encoded: 60, skipped: 0, short: 0, busy: 0.1, freeMemory: 3 << 20, hot: false))
        XCTAssertEqual(m.step, .small)
        // 还能跑 40 多帧就不减到 30；切 App 时乱几秒、过后恢复的也不减
        var fine = LoadGovernor()
        for t in Int64(0)...30 { XCTAssertFalse(fine.tick(nowNs: t * s, encoded: 45, skipped: 16, short: 0, busy: 0.3, freeMemory: nil, hot: false)) }
        var blip = LoadGovernor()
        blip.rebuilt(0)
        for t in Int64(1)...30 {
            let bad = t < 12
            XCTAssertFalse(blip.tick(nowNs: t * s, encoded: bad ? 12 : 58, skipped: bad ? 30 : 0, short: 0, busy: 0.3, freeMemory: nil, hot: false))
        }
        var idle = LoadGovernor()
        for t in Int64(0)...10 { XCTAssertFalse(idle.tick(nowNs: t * s, encoded: 60, skipped: 1, short: 0, busy: 0.3, freeMemory: 30 << 20, hot: false)) }
    }

    /// 画面基本不动、芯片降频：单帧处理慢，但来几张就出了几张，不降。
    func testSlowButNothingLostStaysFull() {
        var g = LoadGovernor()
        for t in Int64(0)...60 {
            XCTAssertFalse(g.tick(nowNs: t * 1_000_000_000, encoded: 48, skipped: 0, short: 0, busy: 1.0, freeMemory: nil, hot: false))
        }
        XCTAssertEqual(g.step, .full)
    }

    /// 处理太慢，画面还没取走就被盖掉：编码器没跳帧，但确实少出了，照样要降。
    func testSlowShapingThatLosesPicturesStepsDown() {
        var g = LoadGovernor()
        let steps = (Int64(0)...10).filter { g.tick(nowNs: $0 * 1_000_000_000, encoded: 35, skipped: 0, short: 25, busy: 1.5, freeMemory: nil, hot: false) }
        XCTAssertEqual(steps, [7])
        XCTAssertEqual(g.step, .half)
        // 少出了，但单帧不慢：是片源自己给得不匀，不怪处理
        var uneven = LoadGovernor()
        for t in Int64(0)...30 {
            XCTAssertFalse(uneven.tick(nowNs: t * 1_000_000_000, encoded: 35, skipped: 0, short: 25, busy: 0.3, freeMemory: nil, hot: false))
        }
    }
}

/// 降档对照表：每种「每秒的情况」喂 120 秒，看第几秒降。重建后静默 5 秒，所以一直跟不上时第 12 秒降。
final class GovernorTableTests: XCTestCase {
    private typealias Second = (encoded: Int, skipped: Int, short: Int, busy: Double, hot: Bool)

    private func check(_ name: String, _ expected: [Int64], line: UInt = #line, _ feed: (Int64) -> Second) {
        var g = LoadGovernor()
        g.rebuilt(0)
        let at = (Int64(1)...120).filter { t in
            let f = feed(t)
            return g.tick(nowNs: t * 1_000_000_000, encoded: f.encoded, skipped: f.skipped, short: f.short, busy: f.busy, freeMemory: nil, hot: f.hot)
        }
        XCTAssertEqual(at, expected, name, line: line)
    }

    func testAlwaysBehind() {
        check("编码器慢，出 30 跳 30", [12, 20]) { _ in (30, 30, 0, 0.4, false) }
        check("编码器慢，出 39 跳 21", [12, 20]) { _ in (39, 21, 0, 0.4, false) }
        check("缩放慢，来 60 出 30", [12, 20]) { _ in (30, 0, 30, 1.2, false) }
        check("编码器几乎不出", [12, 20]) { _ in (2, 50, 0, 0.4, false) }
        check("过热但帧数正常", [12, 20]) { _ in (60, 0, 0, 0.3, true) }
    }

    func testBehindInBursts() {
        check("一秒坏一秒好", [34, 64]) { t in t % 2 == 0 ? (20, 40, 0, 0.4, false) : (60, 0, 0, 0.4, false) }
        check("坏 7 秒好 1 秒", [14, 25]) { t in t % 8 != 0 ? (12, 30, 0, 0.4, false) : (58, 0, 0, 0.4, false) }
    }

    func testStaysFull() {
        check("画面不动，单帧慢", []) { _ in (30, 0, 0, 2.0, false) }
        check("还有 41 帧", []) { _ in (41, 19, 0, 0.4, false) }
        check("还有 45 帧", []) { _ in (45, 15, 0, 0.4, false) }
        check("缩放慢但还有 45 帧", []) { _ in (45, 0, 15, 0.95, false) }
        check("来得少，看不出跟不上", []) { _ in (6, 3, 0, 0.4, false) }
        check("片源给得不匀，处理不慢", []) { _ in (30, 0, 30, 0.85, false) }
        check("每 10 秒乱 3 秒", []) { t in t % 10 < 3 ? (20, 40, 0, 0.4, false) : (60, 0, 0, 0.4, false) }
    }
}

final class StuckTests: XCTestCase {
    func testNewEncoderGetsMoreTime() {
        let ms: Int64 = 1_000_000
        XCTAssertFalse(CapturePipeline.stuck(inFlight: 3, sinceOutput: 900 * ms, sinceEncode: 5 * ms, fresh: true))
        XCTAssertTrue(CapturePipeline.stuck(inFlight: 3, sinceOutput: 1600 * ms, sinceEncode: 5 * ms, fresh: true))
        XCTAssertTrue(CapturePipeline.stuck(inFlight: 3, sinceOutput: 900 * ms, sinceEncode: 5 * ms, fresh: false))
        XCTAssertTrue(CapturePipeline.stuck(inFlight: 1, sinceOutput: 900 * ms, sinceEncode: 900 * ms, fresh: false))
        XCTAssertFalse(CapturePipeline.stuck(inFlight: 1, sinceOutput: 900 * ms, sinceEncode: 5 * ms, fresh: false)) // 刚送进去，还没到该出的时候
        XCTAssertFalse(CapturePipeline.stuck(inFlight: 0, sinceOutput: 9000 * ms, sinceEncode: 9000 * ms, fresh: false))
    }
}

final class AudioBlockerTests: XCTestCase {
    private func pcm(_ frames: Int, _ v: UInt8 = 1) -> Data { Data(repeating: v, count: frames * 4) }

    private func assertSteady(_ b: [AudioBlocker.Block], file: StaticString = #filePath, line: UInt = #line) {
        for (x, y) in zip(b, b.dropFirst()) { XCTAssertEqual(Double(y.ptsUs - x.ptsUs), 10_000, accuracy: 600, file: file, line: line) }
        XCTAssertTrue(b.allSatisfy { $0.pcm.count == 1920 }, file: file, line: line)
    }

    func testCutsTenMs() {
        var b = AudioBlocker()
        var out: [AudioBlocker.Block] = []
        for i in 0..<47 { out += b.feed(pcm(1024), ptsUs: 1_000_000 + Int64(i) * 21_333 + (i % 2 == 0 ? 0 : 3000)) }
        XCTAssertEqual(out.count, 47 * 1024 / 480)
        XCTAssertEqual(out[0].ptsUs, 1_000_000)
        assertSteady(out)
    }

    func testFillsGapThenTrimsLate() {
        var b = AudioBlocker()
        var out = b.feed(pcm(4800), ptsUs: 0)
        XCTAssertTrue(b.fill(nowUs: 350_000).isEmpty)
        for t in stride(from: Int64(450_000), through: 1_000_000, by: 50_000) { out += b.fill(nowUs: t) }
        XCTAssertEqual(out.last!.ptsUs, 840_000)
        out += b.feed(pcm(9600, 2), ptsUs: 800_000) // 晚到、和补的静音重叠 50 ms
        XCTAssertEqual(out.last!.ptsUs, 990_000)
        assertSteady(out)
        out += b.feed(pcm(4800), ptsUs: 1_200_000) // 缺 200 ms
        XCTAssertEqual(out.last!.ptsUs, 1_290_000)
        assertSteady(out)
        XCTAssertEqual(b.feed(pcm(480), ptsUs: 5_000_000).first?.ptsUs, 5_000_000) // 断太久就接着新的走
    }
}

final class BroadcastEndMessageTests: XCTestCase {
    func testQuietWhenUserStops() {
        for c in [nil, "stopped", "cancelled", "projection_stopped"] { XCTAssertNil(BroadcastEndMessage.text(c)) }
    }

    func testLocalFailuresTellUserWhatToDo() {
        XCTAssertEqual(BroadcastEndMessage.text("trust_save_failed"), "本机没能保存投屏授权。请解锁设备，检查可用存储空间，然后回到「镜投」重试。")
        XCTAssertEqual(BroadcastEndMessage.text("record_deleted"), "电视记录已删除。请回到「镜投」重新选择电视，再开始投屏。")
    }

    func testEveryCodeHasPlainChinese() {
        let codes = ["no_target", "user", "tv_exit", "replaced", "denied_busy", "denied_idle", "first_visit", "version", "media_stuck",
                     "reconnect_failed", "screen_off", "system_stopped", "encoder_error"]
            + ["unreachable", "refused", "handshake", "need_confirm", "busy", "first_visit", "first_busy", "first_scan"].map { "timeout_" + $0 }
        for c in codes {
            let t = BroadcastEndMessage.text(c)
            XCTAssertNotNil(t, c)
            XCTAssertFalse(t!.contains("_"), c)
            XCTAssertFalse(t!.contains("手机"), c) // iPad 上也是这几句
        }
        let odd = BroadcastEndMessage.text("some_new_code")
        XCTAssertEqual(odd?.hasPrefix("投屏已结束。"), true)
        XCTAssertFalse(odd!.contains("some_new_code"))
    }
}

final class CaptureStopTests: XCTestCase {
    func testLockScreenIsToldApartFromUserStop() {
        XCTAssertEqual(CaptureStop.reason(code: -3821, locked: false), "system_stopped") // 没有佐证就不说是锁屏
        XCTAssertEqual(CaptureStop.reason(code: -3821, locked: true), "screen_off")
        XCTAssertEqual(CaptureStop.reason(code: -3817, locked: false), "projection_stopped")
        XCTAssertEqual(CaptureStop.reason(code: -3817, locked: true), "screen_off")
        for c in [-3811, 0] { XCTAssertEqual(CaptureStop.reason(code: c, locked: false), "system_stopped", "认不出的不算用户停的") }
    }

    #if canImport(ScreenCaptureKit)
    func testCodesMatchSystemHeader() {
        XCTAssertEqual(CaptureStop.userStopped, SCStreamError.Code.userStopped.rawValue)
        if #available(macOS 15.0, iOS 27.0, *) { XCTAssertEqual(CaptureStop.systemStopped, SCStreamError.Code.systemStoppedStream.rawValue) }
    }
    #endif
}
