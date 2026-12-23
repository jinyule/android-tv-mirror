// 电脑上的命令行投屏工具：用真的会话引擎和编码器，发假画面和假声音，对着 tools/testreceiver（或真电视）跑全流程。
//
//   swift run jingtou-cast 127.0.0.1:27183 [--seconds N] [--mode quality] [--720] [--no-audio] [--black] [--store 目录]
//   swift run jingtou-cast --search
//   swift run jingtou-cast --scan 二维码内容 --store 目录      只记下电视和令牌，正在等确认的另一个进程会用上
//
// 运行中在标准输入键入：m 切模式、f 换填充、r 换清晰度、a 开关声音、b 黑屏 / 亮屏、s 地址 换电视、s 取消换电视、
// y / n 答「网络有点慢」、q 停止

import AVFAudio
import CoreMedia
import CoreVideo
import Foundation
import MirrorKit
import MirrorMedia

setvbuf(stdout, nil, _IOLBF, 0)
var args = Array(CommandLine.arguments.dropFirst())

func flag(_ name: String) -> Bool {
    guard let i = args.firstIndex(of: name) else { return false }
    args.remove(at: i)
    return true
}

func option(_ name: String) -> String? {
    guard let i = args.firstIndex(of: name), i + 1 < args.count else { return nil }
    defer { args.removeSubrange(i...(i + 1)) }
    return args[i + 1]
}

func fail(_ s: String) -> Never {
    FileHandle.standardError.write(Data((s + "\n").utf8))
    exit(2)
}

let t0 = Date()
@Sendable func say(_ s: String) { print(String(format: "%7.2f  ", Date().timeIntervalSince(t0)) + s) }

func record(_ text: String) -> TvRecord {
    guard case .success(let a) = AddressParser.parse(text) else { fail("地址不对：\(text)") }
    return TvRecord(id: "\(a.host):\(a.port)", name: a.host, host: a.host, port: a.port)
}

/// 60 帧的移动色块和 440Hz 正弦。
final class FakeScreen: @unchecked Sendable {
    private let out: CapturePipeline
    private let q = DispatchQueue(label: "假画面", qos: .userInteractive)
    private var timers: [DispatchSourceTimer] = []
    private var pool: CVPixelBufferPool?
    private var n = 0
    private var samples = 0
    var black = false

    init(_ out: CapturePipeline) {
        self.out = out
        CVPixelBufferPoolCreate(nil, nil, [kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA, kCVPixelBufferWidthKey: 1280,
                                           kCVPixelBufferHeightKey: 720, kCVPixelBufferIOSurfacePropertiesKey: [CFString: Any]()] as CFDictionary, &pool)
    }

    func start() {
        for (hz, f) in [(60, video), (100, audio)] as [(Int, () -> Void)] {
            let t = DispatchSource.makeTimerSource(queue: q)
            t.schedule(deadline: .now(), repeating: .nanoseconds(1_000_000_000 / hz), leeway: .milliseconds(1))
            t.setEventHandler(handler: f)
            t.resume()
            timers.append(t)
        }
    }

    func setBlack(_ on: Bool) { q.async { self.black = on } }

    private func video() {
        var b: CVPixelBuffer?
        guard let pool = pool, CVPixelBufferPoolCreatePixelBuffer(nil, pool, &b) == kCVReturnSuccess, let b = b else { return }
        CVPixelBufferLockBaseAddress(b, [])
        let base = CVPixelBufferGetBaseAddress(b)!, row = CVPixelBufferGetBytesPerRow(b)
        n += 1
        for y in 0..<720 {
            let p = (base + y * row).assumingMemoryBound(to: UInt32.self)
            for x in 0..<1280 {
                let bar = (x + n * 8) % 1280 < 160
                p[x] = black ? 0xFF000000 : bar ? 0xFFF0A020 : UInt32(0xFF000000) | UInt32((x &* 31 ^ y &* 17 ^ n) & 0x3F) << 8 | UInt32(y / 4)
            }
        }
        CVPixelBufferUnlockBaseAddress(b, [])
        var format: CMVideoFormatDescription?
        CMVideoFormatDescriptionCreateForImageBuffer(allocator: nil, imageBuffer: b, formatDescriptionOut: &format)
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()), decodeTimeStamp: .invalid)
        var s: CMSampleBuffer?
        CMSampleBufferCreateReadyWithImageBuffer(allocator: nil, imageBuffer: b, formatDescription: format!, sampleTiming: &timing, sampleBufferOut: &s)
        if let s = s { out.video(s, orientation: nil) }
    }

    private func audio() {
        let count = 480
        var pcm = [Int16](repeating: 0, count: count * 2)
        for i in 0..<count {
            let v = Int16(6000 * sin(Double(samples + i) * 2 * .pi * 440 / 48000))
            pcm[i * 2] = v
            pcm[i * 2 + 1] = v
        }
        samples += count
        var d = AudioStreamBasicDescription(mSampleRate: 48000, mFormatID: kAudioFormatLinearPCM,
                                            mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked, mBytesPerPacket: 4,
                                            mFramesPerPacket: 1, mBytesPerFrame: 4, mChannelsPerFrame: 2, mBitsPerChannel: 16, mReserved: 0)
        var format: CMAudioFormatDescription?
        CMAudioFormatDescriptionCreate(allocator: nil, asbd: &d, layoutSize: 0, layout: nil, magicCookieSize: 0, magicCookie: nil, extensions: nil,
                                       formatDescriptionOut: &format)
        var block: CMBlockBuffer?
        let bytes = count * 4
        CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: bytes, blockAllocator: nil, customBlockSource: nil,
                                           offsetToData: 0, dataLength: bytes, flags: kCMBlockBufferAssureMemoryNowFlag, blockBufferOut: &block)
        CMBlockBufferReplaceDataBytes(with: pcm, blockBuffer: block!, offsetIntoDestination: 0, dataLength: bytes)
        var s: CMSampleBuffer?
        CMAudioSampleBufferCreateReadyWithPacketDescriptions(allocator: nil, dataBuffer: block!, formatDescription: format!, sampleCount: count,
                                                             presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()),
                                                             packetDescriptions: nil, sampleBufferOut: &s)
        if let s = s { out.appAudio(s) }
    }
}

let search = flag("--search")
var settings = CastSettings(mode: option("--mode").flatMap(CastMode.init) ?? .lowLatency)
if flag("--720") { settings.maxHeight = 720 }
if flag("--no-audio") { settings.sendAudio = false }
let black = flag("--black")
let quiet = flag("--quiet")
let seconds = option("--seconds").flatMap(Double.init)
let dir = option("--store").map { URL(fileURLWithPath: $0) } ?? FileManager.default.temporaryDirectory.appendingPathComponent("jingtou-cast")
let store = TvStore(directory: dir, secrets: NoSecrets())
if !quiet { CoreLog.forward { say($0) } }

if search {
    say("本地网络：\(LocalNetworkAccess.check())")
    for tv in DeviceDiscovery.scan() { print("\(tv.host):\(tv.port)  \(tv.name ?? "（没有名字）")  \(tv.tvId ?? "")") }
    exit(0)
}
if let text = option("--scan") {
    do {
        let tv = try MainActor.assumeIsolated { try TvDirectory(store: store).add(scanned: text) }
        say("记下了 \(tv.host):\(tv.port)")
        exit(0)
    } catch { fail("扫码不成：\(error)") }
}
guard let address = args.first else { fail("用法：jingtou-cast 地址[:端口] [选项]，或 --search") }

let pipeline = CapturePipeline()
let screen = FakeScreen(pipeline)
let done = DispatchSemaphore(value: 0)
final class Shown: @unchecked Sendable { var line = "" }
let shown = Shown()
let engine = SessionEngine(media: pipeline, store: store, tv: record(address), settings: settings, info: SenderInfo(name: "命令行")) { s in
    var line = "\(s.phase) \(s.tv?.name ?? "-") \(s.settings.mode.rawValue)/\(s.settings.fit.rawValue)/\(s.settings.maxHeight)"
    if let h = s.hint { line += " hint=\(h)" }
    if let c = s.endCode { line += " end=\(c)" }
    if let r = s.retryAfterMs { line += " retryAfter=\(r)" }
    if let to = s.switchingTo { line += " 正在换到=\(to.host):\(to.port)" }
    if s.audioOn { line += " 有声" }
    if s.blackScreen { line += " 黑屏提示" }
    if s.networkSlow { line += " 网络慢" }
    if let a = s.slowAdvice { line += " 建议\(a.tip.accept)（第 \(a.popup) 次）" }
    if let w = s.videoWidth, let h = s.videoHeight { line += " \(w)x\(h)" }
    let numbers = " fps=\(s.fps ?? 0) kbps=\(s.bitrateKbps ?? 0) rtt=\(s.rttMs ?? -1) latency=\(s.latencyMs ?? -1) dropped=\(s.dropped ?? 0) waitLeft=\(s.waitLeftMs ?? -1)"
    if line != shown.line || Int(Date().timeIntervalSince(t0)) % 5 == 0 { say("◆ " + line + numbers) }
    shown.line = line
    if s.phase == .ended || s.phase == .denied { done.signal() }
}
screen.setBlack(black)
screen.start()
engine.start()

Thread {
    while let line = readLine() {
        let p = line.split(separator: " ", maxSplits: 1).map(String.init)
        var s = engine.snapshot.settings
        switch p.first {
        case "m": s.mode = s.mode == .lowLatency ? .quality : .lowLatency
        case "f": s.fit = FitMode.allCases[(FitMode.allCases.firstIndex(of: s.fit)! + 1) % 3]
        case "r": s.maxHeight = s.maxHeight == 1080 ? 720 : 1080
        case "a": s.sendAudio.toggle()
        case "b": screen.setBlack(!screen.black)
        case "s":
            if p.count > 1 { engine.switchTv(to: record(p[1])) } else if let tv = engine.snapshot.tv { engine.switchTv(to: tv) }
        case "y", "n": if let a = engine.snapshot.slowAdvice { engine.answerSlow(a.tip, accept: p[0] == "y") }
        case "q": engine.stop()
        default: break
        }
        if s != engine.snapshot.settings { engine.update(settings: s) }
    }
}.start()
if let n = seconds { DispatchQueue.global().asyncAfter(deadline: .now() + n) { engine.stop() } }
done.wait()
_ = engine.waitUntilEnded(timeout: 3)
