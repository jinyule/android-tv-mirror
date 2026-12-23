import CoreMedia
import MirrorKit
import MirrorMedia
import ReplayKit

/// 系统直播扩展的入口（iOS 15～26，以及用户在 iOS 27 上选了这种方式时）。
/// 整个会话都在这个进程里跑，内存上限约 50 MB；流程在 BroadcastRunner。
/// runner 只在开播时写一次，之后各线程只读。
final class SampleHandler: RPBroadcastSampleHandler, @unchecked Sendable {
    private var runner: BroadcastRunner?

    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        let group = Bundle.main.object(forInfoDictionaryKey: "JingtouAppGroup") as? String ?? ""
        guard let link = CastLink(group: group) else {
            return finish("镜投的安装不完整，请重新安装镜投。")
        }
        let store = TvStore(appGroup: group)
        let r = BroadcastRunner(link: link, settings: { store.settings }, notifier: Announcer(),
                                makeSession: { request, pipeline, changed in
            SessionEngine(media: pipeline, store: store, tv: request.tv, settings: request.settings,
                          lowMemory: true, onChange: changed)
        }, finish: { [weak self] text in
            DispatchQueue.main.async { self?.finish(text) }
        })
        runner = r
        r.start()
    }

    // 系统暂停时不给新画面，管线会一直重复最后一张，电视不断流；恢复后新画面自己接上。
    override func broadcastPaused() {}
    override func broadcastResumed() {}

    override func broadcastFinished() { runner?.systemFinished() }

    override func processSampleBuffer(_ b: CMSampleBuffer, with type: RPSampleBufferType) {
        guard let pipeline = runner?.pipeline else { return }
        switch type {
        case .video:
            let o = CMGetAttachment(b, key: RPVideoSampleOrientationKey as CFString, attachmentModeOut: nil) as? NSNumber
            pipeline.video(b, orientation: o?.uint32Value)
        case .audioApp: pipeline.appAudio(b)
        case .audioMic: break // 不要麦克风
        @unknown default: break
        }
    }

    /// 结束直播。有话要说时系统会弹窗显示；没有时悄悄结束：
    /// 接口声明成必须给错误，但传空才不会弹「因为……停止了」，只能绕过 Swift 的检查。
    private func finish(_ text: String?) {
        if let text {
            finishBroadcastWithError(NSError(domain: "com.jinyule.mirror", code: 1, userInfo: [NSLocalizedDescriptionKey: text]))
        } else {
            perform(#selector(RPBroadcastSampleHandler.finishBroadcastWithError(_:)), with: nil)
        }
    }
}

/// 会话的状态往外说：通知，还有控制中心的按钮。
private final class Announcer: BroadcastNotifier {
    private let notes = CastNotifier()
    private let control = CastControlRefresher()

    func update(_ snapshot: SessionSnapshot) {
        notes.update(snapshot)
        control.update(snapshot)
    }

    func flush(timeout: TimeInterval) { notes.flush(timeout: timeout) }
}
