import CoreMedia
import CoreVideo
import ScreenCaptureKit
import VideoToolbox
import XCTest
@testable import MirrorMedia

/// 记下会话会收到的东西。
final class RecordingSink: MediaSink, @unchecked Sendable {
    let lock = NSLock()
    var events: [String] = []
    var formats: [[Int]] = []
    var configs: [Data] = []
    var frames: [(data: Data, key: Bool, pts: Int64)] = []
    var audio: [(Data, Int64)] = []
    var black: [Bool] = []
    var stopped: [String] = []
    func videoFormat(codec: String, width: Int, height: Int, fps: Int, bitrate: Int, rotation: Int) {
        lock.withLock { events.append("format"); formats.append([width, height, fps, bitrate]) }
    }
    func videoConfig(_ d: Data) { lock.withLock { events.append("config"); configs.append(d) } }
    func videoFrame(_ d: Data, key: Bool, ptsUs: Int64) { lock.withLock { events.append(key ? "key" : "delta"); frames.append((d, key, ptsUs)) } }
    func audioFormat(rate: Int, channels: Int) { lock.withLock { events.append("audio \(rate) \(channels)") } }
    func audio(_ d: Data, ptsUs: Int64) { lock.withLock { audio.append((d, ptsUs)) } }
    func blackScreenChanged(_ b: Bool) { lock.withLock { black.append(b) } }
    func captureStopped(reason: String) { lock.withLock { stopped.append(reason) } }
}

enum Pic {
    static func make(_ w: Int, _ h: Int, _ type: OSType = kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, luma: (Int, Int) -> UInt8) -> CVPixelBuffer {
        var b: CVPixelBuffer?
        CVPixelBufferCreate(nil, w, h, type, [kCVPixelBufferIOSurfacePropertiesKey: [CFString: Any]()] as CFDictionary, &b)
        let p = b!
        CVPixelBufferLockBaseAddress(p, [])
        let y = CVPixelBufferGetBaseAddressOfPlane(p, 0)!.assumingMemoryBound(to: UInt8.self), s = CVPixelBufferGetBytesPerRowOfPlane(p, 0)
        for j in 0..<h { for i in 0..<w { y[j * s + i] = luma(i, j) } }
        memset(CVPixelBufferGetBaseAddressOfPlane(p, 1)!, 128, CVPixelBufferGetBytesPerRowOfPlane(p, 1) * CVPixelBufferGetHeightOfPlane(p, 1))
        CVPixelBufferUnlockBaseAddress(p, [])
        CVBufferSetAttachment(p, kCVImageBufferYCbCrMatrixKey, kCVImageBufferYCbCrMatrix_ITU_R_709_2, .shouldPropagate)
        return p
    }

    static func at(_ p: CVPixelBuffer, _ u: Double, _ v: Double) -> Int {
        CVPixelBufferLockBaseAddress(p, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(p, .readOnly) }
        let x = Int(u * Double(CVPixelBufferGetWidth(p))), y = Int(v * Double(CVPixelBufferGetHeight(p)))
        return Int(CVPixelBufferGetBaseAddressOfPlane(p, 0)!.load(fromByteOffset: y * CVPixelBufferGetBytesPerRowOfPlane(p, 0) + x, as: UInt8.self))
    }

    static func sample(_ p: CVPixelBuffer, _ ns: Int64) -> CMSampleBuffer {
        var f: CMVideoFormatDescription?
        CMVideoFormatDescriptionCreateForImageBuffer(allocator: nil, imageBuffer: p, formatDescriptionOut: &f)
        var t = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMTime(value: ns, timescale: 1_000_000_000), decodeTimeStamp: .invalid)
        var s: CMSampleBuffer?
        CMSampleBufferCreateReadyWithImageBuffer(allocator: nil, imageBuffer: p, formatDescription: f!, sampleTiming: &t, sampleBufferOut: &s)
        return s!
    }
}

final class ShaperTests: XCTestCase {
    /// 四个角亮度不同，转完看角落对不对。
    private let corners = Pic.make(400, 800) { x, y in y < 400 ? (x < 200 ? 0 : 80) : (x < 200 ? 160 : 255) }

    private func check(_ out: CVPixelBuffer, _ want: [Int], line: UInt = #line) {
        let got = [Pic.at(out, 0.25, 0.25), Pic.at(out, 0.75, 0.25), Pic.at(out, 0.25, 0.75), Pic.at(out, 0.75, 0.75)]
        for (g, w) in zip(got, want) { XCTAssertEqual(Double(g), 16 + Double(w) * 219 / 255, accuracy: 3, "\(got)", line: line) }
    }

    func testTurnAndRange() throws {
        let s = PictureShaper()
        func out(_ w: Int, _ h: Int) -> CVPixelBuffer { Pic.make(w, h, PictureShaper.outputFormat) { _, _ in 0 } }
        for (turn, w, h, want) in [(Turn.none, 208, 400, [0, 80, 160, 255]), (.cw90, 400, 208, [160, 0, 255, 80]),
                                   (.cw270, 400, 208, [80, 255, 0, 160]), (.half, 208, 400, [255, 160, 80, 0])] {
            let o = out(w, h)
            try s.shape(corners, crop: .full, turn: turn, into: o)
            check(o, want)
            if turn != .none {
                let mid = turn.swapsSides ? out(h, w) : out(w, h), cpu = out(w, h)
                try PictureShaper.scaleOnCPU(corners, crop: .full, into: mid)
                try PictureShaper.rotateOnCPU(mid, turn, into: cpu)
                check(cpu, want)
            }
        }
    }

    func testCropPicksRightArea() throws {
        let want = [160, 160, 160, 160]
        let crop = UnitRect(x0: 0, y0: 0.55, x1: 0.45, y1: 1)
        let a = Pic.make(160, 320, PictureShaper.outputFormat) { _, _ in 0 }
        try PictureShaper().shape(corners, crop: crop, turn: .none, into: a)
        check(a, want)
        let b = Pic.make(160, 320, PictureShaper.outputFormat) { _, _ in 0 }
        try PictureShaper.scaleOnCPU(corners, crop: crop, into: b)
        check(b, want)
        // 转正以后的左上角 = 没转之前的左下角
        let c = Pic.make(320, 160, PictureShaper.outputFormat) { _, _ in 0 }
        try PictureShaper().shape(corners, crop: UnitRect(x0: 0, y0: 0, x1: 0.45, y1: 0.45).beforeTurn(.cw90), turn: .cw90, into: c)
        check(c, want)
    }

    func testProfileFindsBars() throws {
        // 竖着的缓冲，内容上下各有 10% 黑边；转正（顺时针 90°）以后黑边在左右
        let p = Pic.make(540, 960) { x, y in y < 96 || y >= 864 ? 0 : UInt8(100 + (x + y) % 100) }
        let raw = try XCTUnwrap(PictureShaper().profile(p, area: .full, turn: .cw90))
        XCTAssertEqual(raw.colMax.count, 960)
        let r = try XCTUnwrap(BlackBarDetector.analyze(raw))
        XCTAssertTrue(r.close(to: UnitRect(x0: 0.1, y0: 0, x1: 0.9, y1: 1)), "\(r)")
    }
}

final class PipelineTests: XCTestCase {
    private let caps = TvCaps(maxBitrate: 20_000_000, maxFps: 60, maxWidth: 1920, maxHeight: 1080)

    private func pictures(_ w: Int, _ h: Int) -> [CVPixelBuffer] {
        (0..<8).map { n in Pic.make(w, h) { x, y in UInt8(truncatingIfNeeded: (x + n * 16) ^ (y + n * 8)) } }
    }

    private func feed(_ p: CapturePipeline, _ pics: [CVPixelBuffer], seconds: Double, fps: Double = 60, orientation: UInt32? = nil) {
        let start = HostClock.nowNs()
        for i in 0..<Int(seconds * fps) {
            let at = start + Int64(Double(i) * 1e9 / fps)
            let wait = at - HostClock.nowNs()
            if wait > 0 { usleep(UInt32(wait / 1000)) }
            p.video(Pic.sample(pics[i % pics.count], HostClock.nowNs()), orientation: orientation)
        }
    }

    /// 拿参数集和帧真的解一遍。
    private func decode(_ config: Data, _ frames: [Data]) throws -> [CVPixelBuffer] {
        func nals(_ d: Data) -> [[UInt8]] {
            var out: [[UInt8]] = [], cur: [UInt8] = [], i = 0
            let b = [UInt8](d)
            while i < b.count {
                if i + 4 <= b.count, b[i] == 0, b[i + 1] == 0, b[i + 2] == 0, b[i + 3] == 1 {
                    if !cur.isEmpty { out.append(cur) }
                    cur = []
                    i += 4
                } else { cur.append(b[i]); i += 1 }
            }
            return out + [cur]
        }
        let sets = nals(config)
        XCTAssertEqual(sets.map { $0[0] & 31 }, [7, 8])
        var f: CMFormatDescription?
        let made = sets[0].withUnsafeBufferPointer { a in
            sets[1].withUnsafeBufferPointer { b in
                CMVideoFormatDescriptionCreateFromH264ParameterSets(
                    allocator: nil, parameterSetCount: 2, parameterSetPointers: [a.baseAddress!, b.baseAddress!],
                    parameterSetSizes: [a.count, b.count], nalUnitHeaderLength: 4, formatDescriptionOut: &f)
            }
        }
        XCTAssertEqual(made, noErr)
        var s: VTDecompressionSession?
        VTDecompressionSessionCreate(allocator: nil, formatDescription: f!, decoderSpecification: nil,
                                     imageBufferAttributes: [kCVPixelBufferPixelFormatTypeKey: PictureShaper.outputFormat] as CFDictionary,
                                     outputCallback: nil, decompressionSessionOut: &s)
        var out: [CVPixelBuffer] = []
        for d in frames {
            var avcc = Data()
            for n in nals(d) { withUnsafeBytes(of: UInt32(n.count).bigEndian) { avcc.append(contentsOf: $0) }; avcc.append(contentsOf: n) }
            var block: CMBlockBuffer?, sample: CMSampleBuffer?
            CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: avcc.count, blockAllocator: nil, customBlockSource: nil,
                                               offsetToData: 0, dataLength: avcc.count, flags: 0, blockBufferOut: &block)
            _ = avcc.withUnsafeBytes { CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block!, offsetIntoDestination: 0, dataLength: avcc.count) }
            var size = avcc.count
            CMSampleBufferCreateReady(allocator: nil, dataBuffer: block, formatDescription: f, sampleCount: 1, sampleTimingEntryCount: 0, sampleTimingArray: nil,
                                      sampleSizeEntryCount: 1, sampleSizeArray: &size, sampleBufferOut: &sample)
            VTDecompressionSessionDecodeFrame(s!, sampleBuffer: sample!, flags: [], infoFlagsOut: nil) { st, _, img, _, _ in
                XCTAssertEqual(st, noErr)
                if let img { out.append(img) }
            }
        }
        VTDecompressionSessionWaitForAsynchronousFrames(s!)
        return out
    }

    func testLowLatencyStream() throws { try stream(.lowLatency) }
    func testQualityStream() throws { try stream(.quality) }

    /// 动的时候一帧不少，停住以后不断流，静止时换电视马上有画面，码流真能解。
    /// 整机很忙时系统的编码服务自己会卡（不经过这里的代码、直接调编码器也一样），那时数帧数说明不了问题：
    /// 有帧在编码器里待了超过 50 ms 就重测，三次都这样记「跳过」。其余检查每次都做，不受影响。
    private func stream(_ mode: CastMode) throws {
        var slowest = 0.0
        for _ in 0..<3 {
            let r = try streamOnce(mode)
            if r.encoderMaxMs <= 50 {
                XCTAssertGreaterThan(r.moving, 84) // 90 帧里最多少几帧
                XCTAssertGreaterThan(r.still, 50)
                XCTAssertLessThan(r.lastAgeUs, 200_000)
                for gap in r.keyGaps { XCTAssertEqual(gap, mode == .lowLatency ? 1e6 : 2e6, accuracy: 120_000) }
                return
            }
            slowest = max(slowest, r.encoderMaxMs)
        }
        throw XCTSkip("系统编码器太忙（最慢一帧 \(Int(slowest)) ms），帧数没法判断")
    }

    /// 做 body 的这段时间里，编码器里待得最久的一帧用了多少毫秒。
    private func slowestFrame(_ p: CapturePipeline, _ body: () -> Void) -> Double {
        let done = DispatchSemaphore(value: 0), watched = DispatchSemaphore(value: 0)
        var slow = 0.0
        DispatchQueue.global(qos: .userInteractive).async {
            while done.wait(timeout: .now() + 0.2) == .timedOut { slow = max(slow, p.stats.encodeMaxMs) } // 统计每秒换一次
            watched.signal()
        }
        body()
        usleep(1_100_000) // 等最后那一秒的统计出来
        done.signal()
        watched.wait()
        return slow
    }

    private struct Round { var moving = 0, still = 0, lastAgeUs: Int64 = 0, keyGaps: [Double] = [], encoderMaxMs = 0.0 }

    private func streamOnce(_ mode: CastMode) throws -> Round {
        var r = Round()
        let p = CapturePipeline(), a = RecordingSink()
        defer { p.stop() }
        p.attach(a)
        p.start(caps: caps, settings: CastSettings(mode: mode, sendAudio: false))
        let pics = pictures(1920, 1080)
        feed(p, pics, seconds: 1.2) // 头一次建编码器要零点几秒，第一秒的统计不算
        let warm = a.lock.withLock { a.frames.count }
        r.encoderMaxMs = slowestFrame(p) {
            feed(p, pics, seconds: 1.5)
            let moving = a.lock.withLock { a.frames.count }
            usleep(1_200_000) // 画面不动，要继续有帧
            a.lock.withLock {
                r.moving = moving - warm
                r.still = a.frames.count - moving
                r.lastAgeUs = abs(a.frames.last!.pts - HostClock.nowUs())
            }
        }
        a.lock.withLock {
            XCTAssertEqual(Array(a.events.prefix(3)), ["format", "config", "key"])
            XCTAssertEqual(Array(a.formats[0].prefix(3)), [1920, 1080, 60])
            XCTAssertEqual(a.frames.map(\.pts), a.frames.map(\.pts).sorted())
            let keys = a.frames.filter(\.key).map(\.pts)
            r.keyGaps = zip(keys, keys.dropFirst()).map { Double($1 - $0) }
            XCTAssertGreaterThanOrEqual(keys.count, 2)
        }
        print("[\(mode)] 动 \(r.moving) 停 \(r.still) 编码最慢 \(r.encoderMaxMs) ms \(p.stats)")
        let head = a.lock.withLock { a.frames.prefix(60).map(\.data) }
        XCTAssertEqual(try decode(a.configs[0], head).count, head.count)

        // 静止时换一台电视：立刻有格式、参数集、关键帧
        let b = RecordingSink()
        p.attach(b)
        let t = HostClock.nowNs()
        p.start(caps: caps, settings: CastSettings(mode: mode, sendAudio: false))
        while b.lock.withLock({ b.frames.isEmpty }), HostClock.nowNs() - t < 1_000_000_000 { usleep(1000) }
        print("新连接首帧 \(Double(HostClock.nowNs() - t) / 1e6) ms")
        b.lock.withLock { XCTAssertEqual(Array(b.events.prefix(3)), ["format", "config", "key"]) }
        return r
    }

    func testRotationSettingsAndPause() throws {
        let p = CapturePipeline(), a = RecordingSink()
        p.attach(a)
        var s = CastSettings(sendAudio: false)
        p.start(caps: caps, settings: s)
        let pics = pictures(888, 1920)
        feed(p, pics, seconds: 0.4)
        feed(p, pics, seconds: 0.4, orientation: 6)
        s.fit = .stretch
        p.update(caps: caps, settings: s)
        usleep(200_000)
        s.maxHeight = 720
        p.update(caps: caps, settings: s)
        usleep(300_000)
        p.setVideoPaused(true)
        usleep(50_000)
        let n = a.lock.withLock { a.frames.count }
        usleep(200_000)
        XCTAssertEqual(a.lock.withLock { a.frames.count }, n)
        p.setVideoPaused(false)
        usleep(200_000)
        a.lock.withLock {
            XCTAssertTrue(a.frames[n].key)
            XCTAssertEqual(a.formats.map { Array($0.prefix(2)) }, [[496, 1072], [1920, 880], [1920, 1080], [1280, 720]])
            // 每次换格式后都先给参数集再给关键帧；还没出帧就又换了格式的，只看后一次
            for (i, e) in a.events.enumerated() where e == "format" && a.events.dropFirst(i + 1).first != "format" {
                XCTAssertEqual(Array(a.events[i...].prefix(3)), ["format", "config", "key"])
            }
        }
        p.stop()
    }

    func testCropsBars() throws {
        let p = CapturePipeline(), a = RecordingSink()
        p.attach(a)
        p.start(caps: caps, settings: CastSettings(cropBlackBars: true, sendAudio: true))
        let bars = (0..<4).map { n in Pic.make(1920, 888) { x, y in x < 171 || x >= 1749 ? 0 : UInt8(60 + (x + y + n * 9) % 180) } }
        feed(p, bars, seconds: 2.2, fps: 30)
        let last = a.lock.withLock { a.formats.last! }
        XCTAssertEqual(Double(last[0]) / Double(last[1]), 16.0 / 9, accuracy: 0.03)
        p.stop()
    }

    /// 刚出过关键帧又来要：不挨着再出一个，隔满 250 毫秒就补；隔久了再要就马上给。编码器自己卡住时重测，同上。
    func testKeyFrameRequestsDoNotPileUp() throws {
        let p = CapturePipeline(), a = RecordingSink(), settings = CastSettings(mode: .quality, sendAudio: false)
        defer { p.stop() }
        p.attach(a)
        p.start(caps: caps, settings: settings)
        feed(p, [pictures(1920, 1080)[0]], seconds: 0.02)
        usleep(1_300_000) // 建编码器的那一秒不算
        func keys(since n: Int) -> [Int64] { a.lock.withLock { a.frames.dropFirst(n).filter(\.key).map(\.pts) } }
        var slowest = 0.0
        for _ in 0..<3 {
            var early: [Int64] = [], late: [Int64] = [], asked: Int64 = 0
            let slow = slowestFrame(p) {
                let n = a.lock.withLock { a.frames.count }
                p.start(caps: caps, settings: settings) // 和重连一样，先来一个关键帧
                usleep(100_000)
                p.requestKeyFrame()
                usleep(1_400_000)
                early = keys(since: n)
                let m = a.lock.withLock { a.frames.count }
                asked = HostClock.nowUs()
                p.requestKeyFrame()
                usleep(300_000)
                late = keys(since: m)
            }
            print("要关键帧：先 \(early.map { $0 - early[0] }) 再 \(late.map { $0 - asked }) 编码最慢 \(slow) ms")
            slowest = max(slowest, slow)
            if slow > 50 { continue }
            XCTAssertEqual(early.count, 2)
            if early.count == 2 { XCTAssertEqual(Double(early[1] - early[0]), 250_000, accuracy: 60_000) }
            XCTAssertEqual(late.count, 1)
            XCTAssertLessThan(abs((late.first ?? 0) - asked), 100_000)
            return
        }
        throw XCTSkip("系统编码器太忙（最慢一帧 \(Int(slowest)) ms），关键帧间隔没法判断")
    }

    /// 屏幕共享（方式 A）的方向挂在整个采样上：横过来要跟着重建成横的。
    func testReadsOrientationFromSample() throws {
        guard #available(macOS 27.0, *) else { throw XCTSkip("系统低于 macOS 27") }
        let p = CapturePipeline(), a = RecordingSink()
        defer { p.stop() }
        p.attach(a)
        p.start(caps: caps, settings: CastSettings(sendAudio: false))
        let pic = pictures(888, 1920)[0]
        for o in [1, 6, 8] {
            for _ in 0..<12 {
                let s = Pic.sample(pic, HostClock.nowNs())
                CMSetAttachment(s, key: SCStreamFrameInfo.videoOrientation.rawValue as CFString, value: NSNumber(value: o), attachmentMode: kCMAttachmentMode_ShouldNotPropagate)
                p.video(s, orientation: nil)
                usleep(16_000)
            }
            usleep(150_000)
        }
        // 6 和 8 一样大，不用重建
        a.lock.withLock { XCTAssertEqual(a.formats.map { Array($0.prefix(2)) }, [[496, 1072], [1920, 880]]) }
    }

    /// 转回来以后，旋转用的中间缓冲不留着。
    func testMiddleBufferReleased() throws {
        let s = PictureShaper(), src = pictures(888, 1920)[0]
        try s.shape(src, crop: .full, turn: .cw90, into: Pic.make(1920, 880) { _, _ in 0 })
        XCTAssertNotNil(s.middlePool)
        try s.shape(src, crop: .full, turn: .none, into: Pic.make(496, 1072) { _, _ in 0 })
        XCTAssertNil(s.middlePool)
    }

    /// 整条管线也一样：先收到画面、过一阵才开始投；停一阵再恢复。
    func testStartsLongAfterLastPicture() throws {
        let p = CapturePipeline(), a = RecordingSink()
        defer { p.stop() }
        p.attach(a)
        feed(p, [pictures(1920, 1080)[0]], seconds: 0.02)
        usleep(1_500_000)
        let t = HostClock.nowUs()
        p.start(caps: caps, settings: CastSettings(sendAudio: false))
        usleep(700_000)
        p.setVideoPaused(true)
        usleep(1_000_000)
        let n = a.lock.withLock { a.frames.count }, t2 = HostClock.nowUs()
        p.setVideoPaused(false)
        usleep(500_000)
        a.lock.withLock {
            XCTAssertGreaterThan(n, 0)
            XCTAssertGreaterThan(a.frames.count, n)
            XCTAssertGreaterThanOrEqual(a.frames.first?.pts ?? 0, t)
            if a.frames.count > n { XCTAssertGreaterThanOrEqual(a.frames[n].pts, t2) }
        }
    }

    /// 状态栏还在、中间全黑也算黑；亮了马上报。
    func testReportsBlack() throws {
        for crop in [true, false] {
            let p = CapturePipeline(), a = RecordingSink()
            p.attach(a)
            p.start(caps: caps, settings: CastSettings(cropBlackBars: crop, sendAudio: false))
            feed(p, [Pic.make(888, 1920) { _, y in y < 80 ? 200 : 0 }], seconds: 0.1)
            usleep(1_300_000)
            XCTAssertEqual(a.lock.withLock { a.black }, [true])
            feed(p, [Pic.make(888, 1920) { x, _ in UInt8(x % 200) }], seconds: 0.1)
            usleep(1_300_000)
            XCTAssertEqual(a.lock.withLock { a.black }, [true, false])
            p.stop()
        }
    }

    func testAudioFormats() throws {
        // ReplayKit 给 44.1k 大端交织，ScreenCaptureKit 给 48k 浮点分声道；都要变成 48k s16le、10 ms 一块
        let be = AudioStreamBasicDescription(mSampleRate: 44100, mFormatID: kAudioFormatLinearPCM,
                                             mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked | kAudioFormatFlagIsBigEndian,
                                             mBytesPerPacket: 4, mFramesPerPacket: 1, mBytesPerFrame: 4, mChannelsPerFrame: 2, mBitsPerChannel: 16, mReserved: 0)
        let fl = AudioStreamBasicDescription(mSampleRate: 48000, mFormatID: kAudioFormatLinearPCM,
                                             mFormatFlags: kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked | kAudioFormatFlagIsNonInterleaved,
                                             mBytesPerPacket: 4, mFramesPerPacket: 1, mBytesPerFrame: 4, mChannelsPerFrame: 2, mBitsPerChannel: 32, mReserved: 0)
        let mono = AudioStreamBasicDescription(mSampleRate: 44100, mFormatID: kAudioFormatLinearPCM,
                                               mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked,
                                               mBytesPerPacket: 2, mFramesPerPacket: 1, mBytesPerFrame: 2, mChannelsPerFrame: 1, mBitsPerChannel: 16, mReserved: 0)
        for (name, d) in [("44.1k 大端", be), ("48k 浮点分声道", fl), ("单声道", mono)] {
            let p = CapturePipeline(), a = RecordingSink()
            p.attach(a)
            // 先把声音全造好，再定起点：Mac 上头一次造声音采样，系统的音频组件服务要现起，会卡住一秒多，
            // 起点定早了，送进去时头几块已经晚了一秒以上，会被当成时刻离谱
            let n = 1024
            let tones = (0..<43).map { Tone.sample(d, first: $0 * n, frames: n, ns: 0) }
            p.start(caps: caps, settings: CastSettings())
            let t0 = HostClock.nowNs()
            for (k, tone) in tones.enumerated() {
                p.appAudio(Tone.at(tone, ns: t0 + Int64(Double(k * n) / d.mSampleRate * 1e9)))
            }
            usleep(100_000)
            a.lock.withLock {
                XCTAssertEqual(a.events.first, "audio 48000 2")
                let secs = Double(43 * n) / d.mSampleRate
                XCTAssertEqual(Double(a.audio.count), secs * 100, accuracy: 3, name)
                XCTAssertTrue(a.audio.allSatisfy { $0.0.count == 1920 })
                for (x, y) in zip(a.audio, a.audio.dropFirst()) { XCTAssertEqual(Double(y.1 - x.1), 10_000, accuracy: 700, name) }
                // 左声道 1 kHz、右声道（单声道时同左）：数过零点，看幅度
                let all = a.audio[10..<60].reduce(Data()) { $0 + $1.0 }
                let v = all.withUnsafeBytes { Array($0.bindMemory(to: Int16.self)) }
                let left = stride(from: 0, to: v.count, by: 2).map { Int(v[$0]) }, right = stride(from: 1, to: v.count, by: 2).map { Int(v[$0]) }
                func hz(_ c: [Int]) -> Double { Double(zip(c, c.dropFirst()).filter { $0 < 0 && $1 >= 0 }.count) * 2 }
                XCTAssertEqual(hz(left), 1000, accuracy: 6, name)
                XCTAssertEqual(hz(right), d.mChannelsPerFrame == 1 ? 1000 : 500, accuracy: 6, name)
                XCTAssertEqual(Double(left.max()!), 16384, accuracy: 700, name)
                XCTAssertEqual(Double(right.max()!), 16384, accuracy: 700, name)
            }
            p.stop()
        }
    }
}

/// 造一段声音：左声道 1 kHz，右声道 500 Hz。
enum Tone {
    static func sample(_ d: AudioStreamBasicDescription, first: Int, frames: Int, ns: Int64, level: Double = 0.5) -> CMSampleBuffer {
        func v(_ i: Int, _ ch: Int) -> Double { sin(Double(first + i) / d.mSampleRate * 2 * .pi * (ch == 0 ? 1000 : 500)) * level }
        var data = Data()
        let ch = Int(d.mChannelsPerFrame)
        if d.mFormatFlags & kAudioFormatFlagIsNonInterleaved != 0 {
            for c in 0..<ch { for i in 0..<frames { withUnsafeBytes(of: Float32(v(i, c))) { data.append(contentsOf: $0) } } }
        } else {
            for i in 0..<frames { for c in 0..<ch {
                let s = Int16(v(i, c) * 32767)
                withUnsafeBytes(of: d.mFormatFlags & kAudioFormatFlagIsBigEndian != 0 ? s.bigEndian : s) { data.append(contentsOf: $0) }
            } }
        }
        var asbd = d, f: CMAudioFormatDescription?, block: CMBlockBuffer?, s: CMSampleBuffer?
        CMAudioFormatDescriptionCreate(allocator: nil, asbd: &asbd, layoutSize: 0, layout: nil, magicCookieSize: 0, magicCookie: nil, extensions: nil, formatDescriptionOut: &f)
        CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: data.count, blockAllocator: nil, customBlockSource: nil,
                                           offsetToData: 0, dataLength: data.count, flags: 0, blockBufferOut: &block)
        _ = data.withUnsafeBytes { CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block!, offsetIntoDestination: 0, dataLength: data.count) }
        CMAudioSampleBufferCreateReadyWithPacketDescriptions(allocator: nil, dataBuffer: block!, formatDescription: f!, sampleCount: frames,
                                                             presentationTimeStamp: CMTime(value: ns, timescale: 1_000_000_000), packetDescriptions: nil, sampleBufferOut: &s)
        return s!
    }

    /// 同一段声音换个时刻。
    static func at(_ tone: CMSampleBuffer, ns: Int64) -> CMSampleBuffer {
        var timing = CMSampleTimingInfo(), s: CMSampleBuffer?
        CMSampleBufferGetSampleTimingInfo(tone, at: 0, timingInfoOut: &timing)
        timing.presentationTimeStamp = CMTime(value: ns, timescale: 1_000_000_000)
        CMSampleBufferCreateCopyWithNewTiming(allocator: nil, sampleBuffer: tone, sampleTimingEntryCount: 1, sampleTimingArray: &timing,
                                              sampleBufferOut: &s)
        return s!
    }
}
