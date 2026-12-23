import Foundation

/// 直播扩展需要会话做到的事。
public protocol BroadcastSession: AnyObject, Sendable {
    var snapshot: SessionSnapshot { get }
    func start()
    /// reason 是 SessionSnapshot.endCode 的取值；会话要告诉电视「结束了」再断开。
    func stop(reason: String)
    func update(_ settings: CastSettings)
    func switchTv(to tv: TvRecord)
}

/// 直播扩展的流程：读 App 写好的目标，开会话，每秒写一次快照，收 App 的指令，结束时给出系统弹窗要说的话。
/// 和 ReplayKit 无关，能在 Mac 上测。
public final class BroadcastRunner: @unchecked Sendable {
    public let pipeline = CapturePipeline()
    private let link: CastLink
    private let makeSession: (CastRequest, CapturePipeline) -> BroadcastSession
    private let finish: @Sendable (String?) -> Void
    private let q = DispatchQueue(label: "镜投.直播扩展")
    private var session: BroadcastSession?
    private var observation: CastLink.Observation?
    private var timer: DispatchSourceTimer?
    private var over = false

    /// - Parameter finish: 会话自己结束时叫一次；参数是系统弹窗里的话，nil 表示悄悄结束。
    public init(link: CastLink, makeSession: @escaping (CastRequest, CapturePipeline) -> BroadcastSession,
                finish: @escaping @Sendable (String?) -> Void) {
        self.link = link
        self.makeSession = makeSession
        self.finish = finish
    }

    public func start() {
        q.async { [self] in
            guard let request = link.readRequest() else {
                over = true
                return finish(BroadcastEndMessage.text("no_target"))
            }
            let s = makeSession(request, pipeline)
            session = s
            observation = link.observe(.command, queue: q) { [weak self] in self?.takeCommands() }
            s.start()
            let t = DispatchSource.makeTimerSource(queue: q)
            t.setEventHandler { [weak self] in self?.beat() }
            t.schedule(deadline: .now(), repeating: 1, leeway: .milliseconds(50))
            t.resume()
            timer = t
            takeCommands() // 订阅之前就发来的
        }
    }

    /// 会话的快照变了就叫一下，不用等下一秒。
    public func snapshotChanged() { q.async { [self] in beat() } }

    private func takeCommands() {
        guard !over, let s = session else { return }
        for c in link.takeCommands() {
            switch c {
            case .stop: s.stop(reason: "stopped")
            case let .settings(v): s.update(v)
            case let .switchTv(tv): s.switchTv(to: tv)
            }
        }
        beat()
    }

    private func beat() {
        guard !over, let s = session else { return }
        let snap = s.snapshot
        try? link.writeSnapshot(snap)
        switch snap.phase {
        case .ended, .denied:
            close()
            finish(BroadcastEndMessage.text(snap.endCode))
        case .idle, .connecting, .waitingConfirm, .streaming, .reconnecting: break
        }
    }

    private func close() {
        over = true
        timer?.cancel()
        timer = nil
        observation = nil
        pipeline.stop()
    }

    /// 用户在系统界面里停了录屏。返回以后进程随时会被收走，所以在这里等会话跟电视说完再见，最多等 maxWait 秒。
    public func systemFinished(maxWait: TimeInterval = 1) {
        let s: BroadcastSession? = q.sync { over ? nil : session }
        guard let s else { return }
        s.stop(reason: "projection_stopped")
        let deadline = Date().addingTimeInterval(maxWait)
        while Date() < deadline, s.snapshot.phase != .ended { usleep(10_000) }
        q.sync {
            guard !over else { return }
            var snap = s.snapshot
            if snap.phase != .ended {
                snap.phase = .ended
                snap.phaseSince = Date()
                snap.endCode = "projection_stopped"
            }
            close()
            try? link.writeSnapshot(snap)
        }
    }
}
