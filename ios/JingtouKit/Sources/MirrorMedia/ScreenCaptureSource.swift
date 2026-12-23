#if os(iOS) && canImport(ScreenCaptureKit)
import AVFoundation
import CoreMedia
import Foundation
import os
import ScreenCaptureKit
import UIKit

/// iOS 27 起的采集（方式 A）：弹系统的共享选择器，用户选完就在 App 自己的进程里拿到画面和声音，不经过直播扩展。
/// 需要 Info.plist 里的后台模式 screen-capture，退到后台才不会被停。
@available(iOS 27.0, *)
@MainActor
public final class ScreenCaptureSource: NSObject {
    public enum Event: Sendable {
        /// 用户选好、已经开始采集。
        case started
        /// 用户关掉了选择器。
        case cancelled
        /// 没能开始，参数是给日志看的原因。
        case failed(String)
        /// 开始以后停了；reason 是 SessionSnapshot.endCode 的取值。
        case stopped(reason: String)
    }

    /// 这台设备现在让不让录屏（家长控制、公司管理的设备可能不让）。
    public static var isAvailable: Bool { SCContentSharingPicker.shared.isAvailable }

    private static let log = Logger(subsystem: "com.jinyule.mirror.ios", category: "capture")
    private let ingest: SampleIngest
    private let onEvent: @MainActor (Event) -> Void
    private let keeper = BackgroundKeeper()
    private var output: Output?
    private var stream: SCStream?
    private var picking = false
    private var generation = 0
    private var locked = false
    private var observers: [NSObjectProtocol] = []

    public init(ingest: SampleIngest, onEvent: @escaping @MainActor (Event) -> Void) {
        self.ingest = ingest
        self.onEvent = onEvent
        super.init()
        let c = NotificationCenter.default
        // 是不是锁屏停的，靠这个通知佐证（见 CaptureStop）
        observers.append(c.addObserver(forName: UIApplication.protectedDataWillBecomeUnavailableNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.locked = true }
        })
        observers.append(c.addObserver(forName: UIApplication.protectedDataDidBecomeAvailableNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.locked = false }
        })
    }

    deinit { observers.forEach(NotificationCenter.default.removeObserver) }

    /// 弹出系统选择器。整屏和「只投一个 App」是选择器里的两种样式，用户在里面还能改主意。
    public func present(scope: CaptureScope) {
        let picker = SCContentSharingPicker.shared
        var config = SCContentSharingPickerConfiguration()
        config.showsMicrophoneControl = false
        config.showsCameraControl = false
        picker.defaultConfiguration = config
        picker.remove(self)
        picker.add(self)
        picker.isActive = true
        picking = true
        picker.present(using: scope == .singleWindow ? .window : .display)
    }

    public func stop() {
        generation += 1
        endPicking()
        keeper.stop()
        let s = stream
        stream = nil
        output = nil
        if let s { Task { try? await s.stopCapture() } }
    }

    private func endPicking() {
        picking = false
        let picker = SCContentSharingPicker.shared
        picker.remove(self)
        picker.isActive = false
    }

    private func begin(_ filter: SCContentFilter) {
        generation += 1
        let gen = generation
        let old = stream
        stream = nil
        let config = SCStreamConfiguration()
        config.capturesAudio = true
        config.sampleRate = AudioBlocker.rate
        config.channelCount = 2
        config.excludesCurrentProcessAudio = true
        let out = Output(ingest: ingest) { [weak self] error in
            Task { @MainActor in self?.ended(error, gen: gen) }
        }
        let s = SCStream(filter: filter, configuration: config, delegate: out)
        let r = filter.contentRect
        Self.log.info("选了 \(filter.style == .window ? "一个窗口" : "整个屏幕") \(Int(r.width))x\(Int(r.height)) 倍率 \(filter.pointPixelScale)")
        keeper.start()
        Task {
            if let old { try? await old.stopCapture() }
            do {
                try s.addStreamOutput(out, type: .screen, sampleHandlerQueue: out.screenQueue)
                try s.addStreamOutput(out, type: .audio, sampleHandlerQueue: out.audioQueue)
                try await s.startCapture()
                guard gen == generation else { try? await s.stopCapture(); return }
                stream = s
                output = out
                onEvent(.started)
            } catch {
                guard gen == generation else { return }
                keeper.stop()
                Self.log.error("采集没能开始：\(String(describing: error), privacy: .public)")
                onEvent(.failed(String(describing: error)))
            }
        }
    }

    private func ended(_ error: Error, gen: Int) {
        guard gen == generation else { return }
        generation += 1
        stream = nil
        output = nil
        keeper.stop()
        let e = error as NSError
        let reason = CaptureStop.reason(code: e.code, locked: locked || !UIApplication.shared.isProtectedDataAvailable)
        Self.log.notice("采集停了：\(e.domain, privacy: .public) \(e.code) \(e.localizedDescription, privacy: .public)，算作 \(reason, privacy: .public)；\(StopWitness.scene(), privacy: .public) 收过锁屏通知 \(self.locked)")
        if e.code != CaptureStop.userStopped { StopWitness.watch() }
        onEvent(.stopped(reason: reason))
    }

    /// 流的回调在系统的队列上来，和主线程上的状态分开放。
    private final class Output: NSObject, SCStreamOutput, SCStreamDelegate, @unchecked Sendable {
        let screenQueue = DispatchQueue(label: "镜投.采集画面", qos: .userInteractive)
        let audioQueue = DispatchQueue(label: "镜投.采集声音", qos: .userInteractive)
        private let ingest: SampleIngest
        private let onStop: @Sendable (Error) -> Void

        init(ingest: SampleIngest, onStop: @escaping @Sendable (Error) -> Void) {
            self.ingest = ingest
            self.onStop = onStop
        }

        func stream(_ stream: SCStream, didOutputSampleBuffer b: CMSampleBuffer, of type: SCStreamOutputType) {
            switch type {
            case .screen: ingest.video(b, orientation: nil)
            case .audio: ingest.appAudio(b)
            default: break
            }
        }

        func stream(_ stream: SCStream, didStopWithError error: Error) { onStop(error) }
    }
}

@available(iOS 27.0, *)
extension ScreenCaptureSource: SCContentSharingPickerObserver {
    nonisolated public func contentSharingPicker(_ picker: SCContentSharingPicker, didCancelFor stream: SCStream?) {
        Task { @MainActor in
            guard picking else { return }
            endPicking()
            onEvent(.cancelled)
        }
    }

    nonisolated public func contentSharingPicker(_ picker: SCContentSharingPicker, didUpdateWith filter: SCContentFilter, for stream: SCStream?) {
        Task { @MainActor in
            guard picking else { return }
            picking = false
            begin(filter)
        }
    }

    nonisolated public func contentSharingPickerStartDidFailWithError(_ error: Error) {
        Task { @MainActor in
            guard picking else { return }
            endPicking()
            onEvent(.failed(String(describing: error)))
        }
    }
}

/// 采集被系统停掉以后再看一会儿，把之后才出现的锁屏佐证也记进日志。只记日志，不改已经给出的说法。
@MainActor
private enum StopWitness {
    private static let log = Logger(subsystem: "com.jinyule.mirror.ios", category: "capture")
    private static var observers: [NSObjectProtocol] = []
    private static var task = UIBackgroundTaskIdentifier.invalid

    static func scene() -> String {
        let app = UIApplication.shared
        let scenes = app.connectedScenes.map { "\($0.activationState.rawValue)" }.joined(separator: ",")
        return "受保护数据可用 \(app.isProtectedDataAvailable) App 状态 \(app.applicationState.rawValue) 场景 [\(scenes)] 亮度 \(UIScreen.main.brightness)"
    }

    static func watch() {
        end()
        let from = Date()
        func note(_ what: String) {
            log.notice("采集停后 \(String(format: "%.1f", Date().timeIntervalSince(from)), privacy: .public) 秒 \(what, privacy: .public)：\(scene(), privacy: .public)")
        }
        // 锁屏通知要晚好几秒才来，不申请这段时间，App 早就被挂起了
        task = UIApplication.shared.beginBackgroundTask(withName: "看是不是锁屏") { MainActor.assumeIsolated { endTask() } }
        let id = task
        Task {
            for _ in 0..<4 {
                try? await Task.sleep(nanoseconds: 5_000_000_000)
                guard task == id, id != .invalid else { return }
                note("再看一次")
            }
            endTask()
        }
        for (name, what) in [(UIApplication.protectedDataWillBecomeUnavailableNotification, "收到锁屏通知"),
                             (UIApplication.protectedDataDidBecomeAvailableNotification, "收到解锁通知"),
                             (UIApplication.didEnterBackgroundNotification, "进后台"),
                             (UIApplication.didBecomeActiveNotification, "回到前台")] {
            observers.append(NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { _ in
                MainActor.assumeIsolated {
                    note(what)
                    if name == UIApplication.didBecomeActiveNotification { end() }
                }
            })
        }
    }

    private static func endTask() {
        guard task != .invalid else { return }
        UIApplication.shared.endBackgroundTask(task)
        task = .invalid
    }

    private static func end() {
        observers.forEach(NotificationCenter.default.removeObserver)
        observers = []
        endTask()
    }
}

/// 采集期间放一段听不见的静音，和别的 App 的声音混着放。
/// 只有 screen-capture 后台模式时，退到后台的线程会被压到最低优先级，时不时卡一秒以上；有活动的音频会话就不会。
@MainActor
final class BackgroundKeeper {
    private var engine: AVAudioEngine?
    private var observer: NSObjectProtocol?

    func start() {
        stop()
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, options: .mixWithOthers)
        try? session.setActive(true)
        let e = AVAudioEngine(), player = AVAudioPlayerNode()
        guard let format = AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 1),
              let silence = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 48_000) else { return }
        silence.frameLength = 48_000 // 新建的缓冲本来就全是 0
        e.attach(player)
        e.connect(player, to: e.mainMixerNode, format: format)
        guard (try? e.start()) != nil else { return }
        player.scheduleBuffer(silence, at: nil, options: .loops)
        player.play()
        engine = e
        // 来电、Siri 打断以后接着放
        observer = NotificationCenter.default.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] n in
            guard n.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt == AVAudioSession.InterruptionType.ended.rawValue else { return }
            MainActor.assumeIsolated { if self?.engine != nil { self?.start() } }
        }
    }

    func stop() {
        if let observer { NotificationCenter.default.removeObserver(observer) }
        observer = nil
        guard engine != nil else { return }
        engine?.stop()
        engine = nil
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }
}
#endif
