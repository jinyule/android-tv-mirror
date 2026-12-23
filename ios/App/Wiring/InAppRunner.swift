#if canImport(ScreenCaptureKit)
import Foundation
import MirrorKit
import MirrorMedia

/// 会话在 App 里：系统选择器选好、开始出画面以后再去连电视。
@available(iOS 27, *)
@MainActor
final class InAppRunner: CastRunner {
    private struct Plan {
        var tv: TvRecord
        var settings: CastSettings
        var scope: CaptureScope
    }

    var onSnapshot: ((SessionSnapshot) -> Void)?
    private let store: TvStore
    private let signs: CastSigns
    private var plan: Plan?
    private var source: ScreenCaptureSource?
    private var pipeline: CapturePipeline?
    private var engine: SessionEngine?
    /// 每次投屏一个号，上一次迟到的回调不算数。
    private var run = 0

    init(store: TvStore, link: CastLink?) {
        self.store = store
        signs = CastSigns(card: CastCardKeeper(board: CastCardPresenter()), notes: CastNotifier(link: link))
    }

    func start(tv: TvRecord, settings: CastSettings, scope: CaptureScope) {
        guard engine == nil else { return }
        source?.stop()
        run += 1
        let id = run
        plan = Plan(tv: tv, settings: settings, scope: scope)
        let pipeline = CapturePipeline()
        let source = ScreenCaptureSource(ingest: pipeline) { [weak self] event in
            guard let self, self.run == id else { return }
            self.handle(event)
        }
        self.pipeline = pipeline
        self.source = source
        source.present(scope: scope)
    }

    private func handle(_ event: ScreenCaptureSource.Event) {
        switch event {
        case .started: connect()
        case .cancelled: finishEarly("cancelled")
        case .failed: finishEarly("system_stopped") // 不是用户停的
        case .stopped(let reason):
            if engine != nil { pipeline?.captureEnded(reason: reason) } else { finishEarly(reason) }
        }
    }

    private func connect() {
        // 用户在选择器里又换了要投的内容时会再来一次，会话不用动
        guard engine == nil, let plan, let pipeline else { return }
        let id = run
        let engine = SessionEngine(media: pipeline, store: store, tv: plan.tv, settings: plan.settings, scope: plan.scope) { [weak self] snap in
            Task { @MainActor in self?.changed(snap, run: id) }
        }
        self.engine = engine
        engine.start()
    }

    private func changed(_ snap: SessionSnapshot, run id: Int) {
        guard id == run else { return }
        if snap.phase == .ended || snap.phase == .denied { cleanUp() }
        report(snap)
    }

    /// 还没连电视就结束了。
    private func finishEarly(_ code: String) {
        let p = plan
        cleanUp()
        report(SessionSnapshot(phase: .ended, tv: p?.tv, scope: p?.scope ?? .wholeScreen, endCode: code,
                               settings: p?.settings ?? CastSettings()))
    }

    private func report(_ snap: SessionSnapshot) {
        signs.update(snap)
        onSnapshot?(snap)
    }

    func cameToFront() { signs.cameToFront() }

    /// 不报结束：界面上已经是直播那一路了。
    func giveUp() {
        if engine == nil, plan != nil { cleanUp() }
    }

    private func cleanUp() {
        run += 1
        source?.stop()
        source = nil
        pipeline = nil
        engine = nil
        plan = nil
    }

    func stop() {
        if let engine { engine.stop() } else if plan != nil { finishEarly("stopped") }
    }

    func update(settings: CastSettings) {
        plan?.settings = settings
        engine?.update(settings: settings)
    }

    func switchTv(to tv: TvRecord) { engine?.switchTv(to: tv) }
    func answerSlow(_ tip: SlowTip, accept: Bool) { engine?.answerSlow(tip, accept: accept) }
}
#endif
