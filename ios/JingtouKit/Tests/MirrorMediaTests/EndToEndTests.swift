import CoreMedia
import XCTest
@testable import MirrorMedia

/// 管线接真的会话引擎，投到电脑上的假电视。默认跳过；先开 tools/testreceiver，再带上
/// JINGTOU_RECEIVER_PORT=27183 跑 `swift test --filter EndToEnd`。
final class EndToEndTests: XCTestCase {
    func testCastToFakeTv() throws {
        guard let port = ProcessInfo.processInfo.environment["JINGTOU_RECEIVER_PORT"].flatMap(Int.init) else {
            throw XCTSkip("没有开假电视")
        }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("e2e-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: dir) }
        let pipe = CapturePipeline()
        let tv = TvRecord(id: "fake", name: "假电视", host: "127.0.0.1", port: port)
        let engine = SessionEngine(media: pipe, store: TvStore(directory: dir, secrets: NoSecrets()), tv: tv,
                                   settings: CastSettings(cropBlackBars: true), lowMemory: true) { _ in }
        engine.start()

        let pics = (0..<8).map { n in Pic.make(888, 1920) { x, y in UInt8(truncatingIfNeeded: (x + n * 16) ^ (y + n * 8)) } }
        let format = AudioStreamBasicDescription(mSampleRate: 44100, mFormatID: kAudioFormatLinearPCM,
                                                 mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked | kAudioFormatFlagIsBigEndian,
                                                 mBytesPerPacket: 4, mFramesPerPacket: 1, mBytesPerFrame: 4, mChannelsPerFrame: 2, mBitsPerChannel: 16, mReserved: 0)
        let start = HostClock.nowNs()
        var frame = 0, sound = 0
        func run(until s: Double, orientation: UInt32, moving: Bool) {
            while Double(HostClock.nowNs() - start) / 1e9 < s {
                let now = HostClock.nowNs(), t = Double(now - start) / 1e9
                if moving, t * 60 >= Double(frame) { pipe.video(Pic.sample(pics[frame % 8], now), orientation: orientation); frame = Int(t * 60) + 1 }
                while Double(sound) * 1024 / 44100 < t {
                    pipe.appAudio(Tone.sample(format, first: sound * 1024, frames: 1024, ns: start + Int64(Double(sound) * 1024 / 44100 * 1e9)))
                    sound += 1
                }
                usleep(500)
            }
        }
        run(until: 5, orientation: 1, moving: true)
        XCTAssertEqual(engine.snapshot.phase, .streaming)
        run(until: 9, orientation: 6, moving: true)
        run(until: 12, orientation: 6, moving: false)
        let snap = engine.snapshot
        print("快照 \(snap.videoWidth ?? 0)x\(snap.videoHeight ?? 0) \(snap.fps ?? 0) 帧 \(snap.bitrateKbps ?? 0)k 延迟 \(snap.latencyMs ?? -1)ms 丢 \(snap.dropped ?? -1) 声 \(snap.audioOn)")
        print("管线 \(pipe.stats)")
        XCTAssertEqual(snap.phase, .streaming)
        XCTAssertGreaterThan(snap.videoWidth ?? 0, snap.videoHeight ?? 0)
        engine.stop()
        XCTAssertTrue(engine.waitUntilEnded(timeout: 2))
    }
}
