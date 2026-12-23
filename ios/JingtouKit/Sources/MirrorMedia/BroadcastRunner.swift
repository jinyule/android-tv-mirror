import Foundation

/// 直播扩展用到的会话操作，和 SessionEngine 的对外接口同名；单独列出来是为了测试时能换成假的。
public protocol BroadcastSession: AnyObject, Sendable {
    var snapshot: SessionSnapshot { get }
    func start()
    func stop(_ code: String)
    func update(settings: CastSettings)
    func switchTv(to record: TvRecord)
    func answerSlow(_ tip: SlowTip, accept: Bool)
    /// 等「再见」发给电视、收完尾。
    func waitUntilEnded(timeout: TimeInterval) -> Bool
}

extension SessionEngine: BroadcastSession {}

/// 扩展发通知用到的操作，和 CastNotifier 同名，也是为了测试时能换。
public protocol BroadcastNotifier: Sendable {
    func update(_ snapshot: SessionSnapshot)
    /// 等发出去的都交到系统手里。
    func flush(timeout: TimeInterval)
}

extension CastNotifier: BroadcastNotifier {}

/// 直播扩展的流程：读 App 写好的目标，开会话，把快照写回去（会话至少每秒报一次），收 App 的指令，结束时给出系统弹窗要说的话。
/// 和 ReplayKit 无关，能在 Mac 上测。
public final class BroadcastRunner: @unchecked Sendable {
    /// 第三个参数：会话的快照变了就叫它。
    public typealias MakeSession = (CastRequest, CapturePipeline, @escaping @Sendable (SessionSnapshot) -> Void) -> BroadcastSession

    public let pipeline = CapturePipeline()
    private let link: CastLink
    private let settings: @Sendable () -> CastSettings
    private let notifier: BroadcastNotifier
    private let makeSession: MakeSession
    private let finish: @Sendable (String?) -> Void
    private let q = DispatchQueue(label: "镜投.直播扩展")
    private var session: BroadcastSession?
    private var observation: CastLink.Observation?
    private var over = false

    /// - Parameters:
    ///   - settings: 现在存着的设置。用户可以不经 App、直接从控制中心开始，那时 App 写的目标里还是上一次的设置。
    ///   - finish: 会话自己结束时叫一次；参数是系统弹窗里的话，nil 表示悄悄结束。
    public init(link: CastLink, settings: @escaping @Sendable () -> CastSettings, notifier: BroadcastNotifier,
                makeSession: @escaping MakeSession, finish: @escaping @Sendable (String?) -> Void) {
        self.link = link
        self.settings = settings
        self.notifier = notifier
        self.makeSession = makeSession
        self.finish = finish
    }

    /// - Parameter inAppGrace: App 里正在投时最多等这么久：系统开了直播可能会停掉 App 的采集，那样就接着投；还在投就不投第二路。
    public func start(inAppGrace: TimeInterval = 1.5) {
        q.async { [self] in
            // 上一次投屏没来得及取走的指令不能算到这一次头上，不然一开始就被旧的「停止」停掉
            _ = link.takeCommands()
            begin(giveUpAt: Date(timeIntervalSinceNow: inAppGrace))
        }
    }

    private func begin(giveUpAt: Date) {
        guard !over else { return }
        guard var request = link.readRequest() else { return refuse("no_target") }
        if link.isInAppCasting() {
            guard Date() < giveUpAt else { return refuse("in_app") }
            q.asyncAfter(deadline: .now() + 0.1) { [weak self] in self?.begin(giveUpAt: giveUpAt) }
            return
        }
        request.settings = settings()
        let s = makeSession(request, pipeline) { [weak self] snap in self?.q.async { self?.write(snap) } }
        session = s
        observation = link.observe(.command, queue: q) { [weak self] in self?.takeCommands() }
        s.start()
        takeCommands() // 订阅之前就发来的
    }

    /// 没开会话就结束。不写快照也不发通知：App 里那一路可能正投着。
    private func refuse(_ code: String) {
        over = true
        finish(BroadcastEndMessage.text(code))
    }

    private func takeCommands() {
        guard !over, let s = session else { return }
        for c in link.takeCommands() {
            switch c {
            case .stop: s.stop("stopped")
            case let .settings(v): s.update(settings: v)
            case let .switchTv(tv): s.switchTv(to: tv)
            case let .answerSlow(t, accept): s.answerSlow(t, accept: accept)
            }
        }
    }

    private func write(_ snap: SessionSnapshot) {
        guard !over else { return }
        try? link.writeSnapshot(snap)
        notifier.update(snap)
        switch snap.phase {
        case .ended, .denied:
            close()
            // 一收尾系统就会收走进程，先等「再见」发出去
            _ = session?.waitUntilEnded(timeout: 1)
            notifier.flush(timeout: 0.5)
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
        let s: BroadcastSession? = q.sync {
            if session == nil { over = true } // 还在等 App 那一路，别等到以后又开起来
            return over ? nil : session
        }
        guard let s else { return }
        s.stop("projection_stopped")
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
            notifier.update(snap)
            notifier.flush(timeout: 0.3)
        }
    }
}
