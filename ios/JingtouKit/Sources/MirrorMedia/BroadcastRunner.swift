import Foundation

/// 直播扩展用到的会话操作，和 SessionEngine 的对外接口同名；单独列出来是为了测试时能换成假的。
public protocol BroadcastSession: AnyObject, Sendable {
    var snapshot: SessionSnapshot { get }
    func start()
    func stop(reason code: String)
    func update(_ settings: CastSettings)
    func switchTv(to record: TvRecord)
    /// 等「再见」发给电视、收完尾。
    func waitUntilEnded(timeout: TimeInterval) -> Bool
}

extension SessionEngine: BroadcastSession {}

/// 直播扩展的流程：读 App 写好的目标，开会话，把快照写回去（会话至少每秒报一次），收 App 的指令，结束时给出系统弹窗要说的话。
/// 和 ReplayKit 无关，能在 Mac 上测。
public final class BroadcastRunner: @unchecked Sendable {
    /// 第三个参数：会话的快照变了就叫它。
    public typealias MakeSession = (CastRequest, CapturePipeline, @escaping @Sendable (SessionSnapshot) -> Void) -> BroadcastSession

    public let pipeline = CapturePipeline()
    private let link: CastLink
    private let makeSession: MakeSession
    private let finish: @Sendable (String?) -> Void
    private let q = DispatchQueue(label: "镜投.直播扩展")
    private var session: BroadcastSession?
    private var observation: CastLink.Observation?
    private var over = false

    /// - Parameter finish: 会话自己结束时叫一次；参数是系统弹窗里的话，nil 表示悄悄结束。
    public init(link: CastLink, makeSession: @escaping MakeSession, finish: @escaping @Sendable (String?) -> Void) {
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
            let s = makeSession(request, pipeline) { [weak self] snap in self?.q.async { self?.write(snap) } }
            session = s
            observation = link.observe(.command, queue: q) { [weak self] in self?.takeCommands() }
            s.start()
            takeCommands() // 订阅之前就发来的
        }
    }

    private func takeCommands() {
        guard !over, let s = session else { return }
        for c in link.takeCommands() {
            switch c {
            case .stop: s.stop(reason: "stopped")
            case let .settings(v): s.update(v)
            case let .switchTv(tv): s.switchTv(to: tv)
            }
        }
    }

    private func write(_ snap: SessionSnapshot) {
        guard !over else { return }
        try? link.writeSnapshot(snap)
        switch snap.phase {
        case .ended, .denied:
            close()
            // 一收尾系统就会收走进程，先等「再见」发出去
            _ = session?.waitUntilEnded(timeout: 1)
            finish(BroadcastEndMessage.text(snap.endCode))
        case .idle, .connecting, .waitingConfirm, .streaming, .reconnecting: break
        }
    }

    private func close() {
        over = true
        observation = nil
        pipeline.stop()
    }

    /// 用户在系统界面里停了录屏。返回以后进程随时会被收走，所以在这里等会话跟电视说完再见，最多等 maxWait 秒。
    public func systemFinished(maxWait: TimeInterval = 1) {
        let s: BroadcastSession? = q.sync { over ? nil : session }
        guard let s else { return }
        s.stop(reason: "projection_stopped")
        _ = s.waitUntilEnded(timeout: maxWait)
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
