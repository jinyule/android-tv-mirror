import PropertySupport
import XCTest
@testable import MirrorMedia

final class MediaPropertyTests: XCTestCase {
    // 去掉双份码率计算后，按原采集端公式独立核对正常能力范围。
    func testCaptureBitrate() throws {
        try forAll(draw: { ($0.int(16...1920), $0.int(16...1080), $0.int(1...60), $0.int(0...60_000_000), $0.int(0...1)) }) { values in
            for (w, h, fps, cap, audio) in values {
                let limits = EncodeLimits(boxLong: w, boxShort: h, fps: fps)
                let ratio = Double(w * h) / (1920 * 1080) * Double(fps) / 30
                for low in [true, false] {
                    let base = low ? 8_000_000.0 : 12_000_000.0
                    let rate = Int((base * pow(ratio, 0.6) / 500_000).rounded()) * 500_000
                    let upper = cap > 0 ? cap - audio * 1_548_800 : Int.max
                    let got = EncodeLimits.defaultBitrate(mode: low ? .lowLatency : .quality, limits: limits, tvMaxBitrate: cap, audio: audio == 1)
                    if got != max(1_000_000, min(upper, rate)) { return "默认码率或声音预留变化" }
                }
            }
            return nil
        }
    }

    // ea048799：6、8 的方向按采集端约定，转回原坐标再逆转不丢裁剪区域。
    func testEncodeLayoutAndOrientation() throws {
        try forAll(draw: { ($0.int(320...4096), $0.int(320...4096), $0.int(0...20), $0.int(0...20), $0.int(0...1)) }) { events in
            guard Turn(orientation: 6) == .cw270, Turn(orientation: 8) == .cw90 else { return "横屏方向反了" }
            for (w, h, dx, dy, box) in events {
                let x = Double(dx) / 100, y = Double(dy) / 100
                let crop = UnitRect(x0: x, y0: y, x1: 1 - x / 2, y1: 1 - y / 2)
                let (long, short) = box == 0 ? (1920, 1080) : (1280, 720)
                for fit in FitMode.allCases {
                    let l = EncodeLayout.make(srcWidth: w, srcHeight: h, barCrop: crop, fit: fit, boxLong: long, boxShort: short)
                    guard (16...long).contains(l.width), (16...short).contains(l.height),
                          l.width == long && l.height == short || l.width % 16 == 0 && l.height % 16 == 0 else { return "编码框越界或未对齐" }
                    let c = l.crop
                    guard c.width > 0, c.height > 0, c.x0 >= crop.x0, c.y0 >= crop.y0, c.x1 <= crop.x1, c.y1 <= crop.y1,
                          c.beforeTurn(.cw90).beforeTurn(.cw270).close(to: c, tolerance: 1e-12) else { return "裁剪越界或转向丢失" }
                    if fit != .cover || Double(w) * crop.width <= Double(h) * crop.height {
                        if c != crop { return "非横屏铺满场景额外裁剪" }
                    } else if abs(Double(w) * c.width / (Double(h) * c.height) * 9 / 16 - 1) > 0.010001 {
                        return "横屏铺满偏离 16 比 9"
                    }
                }
            }
            return nil
        }
    }

    func testReplayKitAllowsUpTo200msSkew() {
        let now: Int64 = 1_000_000_000
        for delta: Int64 in [-200_000_001, -200_000_000, 100_000_001, 200_000_000, 200_000_001] {
            var clock = FrameClock()
            clock.configure(fps: 30, nowNs: now)
            clock.arrived(now)
            XCTAssertTrue(clock.shouldDraw(now))
            XCTAssertEqual(clock.drawn(now, sourcePtsNs: now + delta), abs(delta) <= 200_000_000 ? now + delta : now)
        }
    }

    // 56c9c209：重连前滞留、静止补帧、采集时钟在合理范围内领先或落后。
    func testFrameTiming() throws {
        try forAll(2...60, draw: { ($0.pick([24, 30, 60]), $0.int(0...3), $0.pick([Int64.min, -201_000_000, -20_000_000, 0, 10_000_000, 201_000_000, .max])) }) { trace in
            var c = FrameClock(), now: Int64 = 1_000_000_000, last: Int64 = 0
            for (fps, kind, delta) in trace {
                c.configure(fps: fps, nowNs: now)
                now += kind == 0 ? 100_000_000 : c.intervalNs
                let real = kind != 0 || !c.haveFrame
                if real { c.arrived(now) }
                guard c.shouldDraw(now) else { return "到期帧未画" }
                let source = delta == .min || delta == .max ? delta : now + delta
                let pts = c.drawn(now, sourcePtsNs: source)
                let gap = c.intervalNs - c.toleranceNs
                let wanted = real && (-200_000_000...200_000_000).contains(delta) ? source : now
                guard pts == max(wanted, last + gap), pts <= now + 200_000_000 else { return "采集时间丢失、倒退或漂移" }
                last = pts
            }
            return nil
        }
    }

    // a35427e3：重建后丢旧帧，换去向时补最新格式和参数集，再等关键帧。
    func testSinkGateTransitions() throws {
        enum Step: CaseIterable { case begin, config, key, delta, replay, attach, invalidate }
        try forAll(8...64, draw: { $0.pick(Step.allCases) }) { trace in
            let gate = SinkGate()
            var sink = RecordingSink(), format: Int?, config: Data?, decoding = false
            gate.attach(sink)
            for (n, event) in trace.enumerated() {
                let data = Data([UInt8(n)])
                var expected: [String] = []
                sink.events.removeAll()
                switch event {
                case .begin:
                    gate.begin(.init(width: n + 320, height: 240, fps: 30, bitrate: 2_000_000))
                    format = n + 320; config = nil; decoding = false
                    expected = ["format"]
                case .attach:
                    sink = RecordingSink(); gate.attach(sink); decoding = false
                case .invalidate:
                    gate.invalidate(); format = nil; config = nil; decoding = false
                case .replay:
                    gate.replay(bitrate: 3_000_000)
                    decoding = false
                    if let format {
                        expected = config == nil ? ["format"] : ["format", "config"]
                        if sink.formats.last != [format, 240, 30, 3_000_000] { return "补发了旧格式" }
                        if let config, sink.configs.last != config { return "参数集不是最新" }
                    }
                case .config, .key, .delta:
                    let key = event == .key
                    gate.frame(data, parameterSets: event == .config ? data : nil, key: key, ptsUs: Int64(n))
                    if format != nil {
                        if event == .config { expected.append("config"); config = data }
                        if key { decoding = true }
                        if decoding {
                            expected.append(key ? "key" : "delta")
                            if sink.frames.last?.data != data || sink.frames.last?.pts != Int64(n) { return "帧或时间戳改变" }
                        }
                    }
                }
                if sink.events != expected { return "格式、参数集和关键帧顺序错误" }
            }
            return nil
        }
    }
}
