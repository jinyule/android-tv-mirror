import Combine
import Foundation
import MirrorKit
import MirrorMedia
import UIKit

/// 画面从哪来、会话跑在哪个进程。
enum CaptureWay: String {
    /// ScreenCaptureKit，会话在 App 里。iOS 27 起才有。
    case inApp
    /// 系统直播扩展，会话在扩展里，App 只看快照、发指令。
    case broadcast

    /// 内部开关：启动参数 `-captureWay broadcast`，或把它写进 UserDefaults。
    static var current: CaptureWay {
        #if canImport(ScreenCaptureKit)
        if #available(iOS 27, *) {
            return UserDefaults.standard.string(forKey: "captureWay").flatMap(CaptureWay.init) ?? .inApp
        }
        #endif
        return .broadcast
    }

    var startMethod: StartMethod { self == .inApp ? .contentPicker : .broadcastButton }
}

/// 界面背后真正干活的：电视名单 + 一次投屏。
@MainActor
final class CastController: ObservableObject, CastControlling, TvListKeeping {
    static let shared = CastController()

    @Published private(set) var snapshot = SessionSnapshot()
    let way: CaptureWay
    /// 真机证实能选到别的 App 之前一律不开。
    let canSingleWindow = false

    private let store: TvStore
    private let directory: TvDirectory
    private let link = CastLink(group: AppGroup.identifier)
    /// 直播扩展那一路。不管现在用哪种方式都管着：用户随时能从控制中心开始。
    private let remote: BroadcastRemote
    /// App 里那一路；nil 是现在不用这种方式。
    private let inApp: CastRunner?
    private var lanes = CastLanes()
    /// 控制中心的按钮。直播扩展那一路它自己也会叫；它被杀掉时只有这边知道。
    private let control = CastControlRefresher()
    private var watching: [NSObjectProtocol] = []
    private var chasing: Task<Void, Never>?

    /// 点「开始投屏」用哪一路。
    private var starter: CastRunner { inApp ?? remote }
    /// 正在投的是哪一路。
    private var running: CastRunner { lanes.owner == .broadcast ? remote : starter }

    init(way: CaptureWay = .current) {
        self.way = way
        store = TvStore(appGroup: AppGroup.identifier)
        directory = TvDirectory(store: store)
        remote = BroadcastRemote(link: link)
        #if canImport(ScreenCaptureKit)
        if #available(iOS 27, *), way == .inApp { inApp = InAppRunner(store: store, link: link) } else { inApp = nil }
        #else
        inApp = nil
        #endif
        directory.inFront = { UIApplication.shared.applicationState != .background }
        directory.onChange = { [weak self] in
            self?.objectWillChange.send()
            self?.prepare()
        }
        link?.writeInApp(nil) // 上次在 App 里投着时被杀掉，来不及清
        inApp?.onSnapshot = { [weak self] in
            self?.link?.writeInApp($0)
            self?.show($0, from: .inApp)
        }
        remote.onSnapshot = { [weak self] in self?.show($0, from: .broadcast) }
        // 投着时从后台划掉镜投，系统会先说一声；被系统直接杀掉时没有，那靠卡片过期
        watching.append(NotificationCenter.default.addObserver(forName: UIApplication.willTerminateNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.willQuit() }
        })
        // 在后台时叫按钮改口、开卡片，多半被系统挡掉，回到前台补一次
        watching.append(NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            CastControlRefresher.reloadControl()
            MainActor.assumeIsolated { self?.cameToFront() }
        })
        remote.resume()
        control.update(snapshot)
        prepare()
    }

    /// 真机自测用：启动参数 `-keepAwake YES`，不管有没有在投都不自动锁屏。
    static let keepAwake = UserDefaults.standard.bool(forKey: "keepAwake")

    #if DEBUG
    /// 模拟器没有 App 内采集，看实时卡片和通知时用启动参数 `-cardOnBroadcast YES`，让它们跟着直播扩展那一路。
    /// 有 App 内采集时不认：那边自己管着卡片，两边会互相收。
    private var testing: Bool { inApp == nil && UserDefaults.standard.bool(forKey: "cardOnBroadcast") }
    @available(iOS 17, *)
    private static let testSigns = CastSigns(card: CastCardKeeper(board: CastCardPresenter()), notes: CastNotifier())
    private var testAwake = UIBackgroundTaskIdentifier.invalid

    /// 真在 App 里投时，镜投到了后台也醒着；这里借后台任务顶半分钟。
    private func stayAwake() {
        let done = { @MainActor [weak self] in
            guard let self, self.testAwake != .invalid else { return }
            UIApplication.shared.endBackgroundTask(self.testAwake)
            self.testAwake = .invalid
        }
        done()
        testAwake = UIApplication.shared.beginBackgroundTask { MainActor.assumeIsolated { done() } }
    }
    #endif

    private func cameToFront() {
        inApp?.cameToFront()
        #if DEBUG
        if #available(iOS 17, *), testing { Self.testSigns.cameToFront() }
        #endif
    }

    private func show(_ s: SessionSnapshot, from lane: CastLanes.Lane) {
        guard lanes.report(s, from: lane) else { return }
        // 系统的选择框还开着，用户却从控制中心开了直播
        if lanes.owner == .broadcast { inApp?.giveUp() }
        guard s != snapshot else { return }
        let was = snapshot
        snapshot = s
        seen(s, was)
        control.update(s)
        if !active { chaseControl() }
        #if DEBUG
        if #available(iOS 17, *), testing {
            Self.testSigns.update(s)
            if s.phase == .connecting { stayAwake() }
            Task { _ = await CastNotifier.requestPermission() }
        }
        #endif
        // 镜投开在前台时别自动锁屏，一锁屏系统就停掉投屏
        UIApplication.shared.isIdleTimerDisabled = active || Self.keepAwake
        prepare()
    }

    /// 投屏里知道的「电视在不在」也告诉名单。
    private func seen(_ s: SessionSnapshot, _ was: SessionSnapshot) {
        guard let tv = s.tv else { return }
        switch s.phase {
        case .waitingConfirm, .streaming: directory.connected(tv)
        // 打开镜投时读到的可能是很久以前的
        case .denied: if Date().timeIntervalSince(s.phaseSince) < 10 { directory.connected(tv) }
        case .idle, .connecting, .reconnecting, .ended: break
        }
        // 停下来可能就是因为电视关了，再搜一轮。在后台停的不搜，回到镜投时本来就会搜
        if was.phase.isActive, !s.phase.isActive { directory.search(auto: true) }
    }

    /// 镜投不在前台、按钮又没露出来时，系统不让改按钮上的字（iPadOS 26.5 上试过），也不会等露出来了再补。
    /// 在后台停了投屏就再醒半分钟，隔一会儿叫一次：这期间拉下控制中心，看到的就是对的。
    private func chaseControl() {
        chasing?.cancel()
        guard UIApplication.shared.applicationState != .active else { return }
        chasing = Task { [weak self] in
            var bg = UIBackgroundTaskIdentifier.invalid
            let done = { @MainActor in
                if bg != .invalid { UIApplication.shared.endBackgroundTask(bg) }
                bg = .invalid
            }
            bg = UIApplication.shared.beginBackgroundTask { MainActor.assumeIsolated { done() } }
            for _ in 0..<12 {
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                guard !Task.isCancelled, let self, !self.active, UIApplication.shared.applicationState != .active else { break }
                CastControlRefresher.reloadControl()
            }
            done()
        }
    }

    /// 会话跑在 App 里的，跟着就没了：先收掉卡片和按钮上的「正在投」。直播扩展那一路不受影响。
    private func willQuit() {
        guard lanes.owner == .inApp else { return }
        link?.writeInApp(nil)
        control.update(nil)
        if #available(iOS 17, *) { CastCardPresenter.closeNow() }
    }

    /// 把选中的电视和设置随时交代给直播扩展：用户可能不点 App 里的按钮，直接从控制中心开始。扩展正在投时不用。
    private func prepare() {
        guard lanes.owner != .broadcast else { return }
        remote.prepare(tv: selected, settings: settings)
    }

    private var selected: TvRecord? { selectedTvId.flatMap { id in tvs.first { $0.id == id } } }

    private var active: Bool { snapshot.phase.isActive }

    // MARK: 电视名单

    var tvs: [TvRecord] { directory.tvs }
    var searching: Bool { directory.searching }
    var selectedTvId: String? {
        get { directory.selectedId }
        set { directory.selectedId = newValue }
    }

    func search() { directory.search() }
    func search(auto: Bool) { directory.search(auto: auto) }
    func add(scanned: String) throws -> TvRecord { try directory.add(scanned: scanned) }
    func add(host: String, port: Int) async throws -> TvRecord { try await directory.add(host: host, port: port) }
    func isRecorded(_ id: String) -> Bool { directory.isRecorded(id) }
    func isOffLan(_ id: String) -> Bool { directory.isOffLan(id) }
    func watchTvs(_ on: Bool) { directory.watchTvs(on) }
    var onScannedAnother: ((_ first: TvRecord, _ real: TvRecord) -> Void)? {
        get { directory.onScannedAnother }
        set { directory.onScannedAnother = newValue }
    }
    func rename(_ id: String, to name: String?) { directory.rename(id, to: name) }
    func remove(_ ids: Set<String>) { directory.remove(ids) }
    func undoRemove() { directory.undoRemove() }

    // MARK: 投屏

    var settings: CastSettings {
        get { store.settings }
        set {
            objectWillChange.send()
            // 正在用的里面可能有「只管这次」的，只存这回改的
            store.settings = active ? store.settings.taking(changesFrom: snapshot.settings, to: newValue) : newValue
            if active { running.update(settings: newValue) }
            prepare()
        }
    }

    func start(scope: CaptureScope) {
        guard !active, let tv = selected else { return }
        starter.start(tv: tv, settings: settings, scope: canSingleWindow ? scope : .wholeScreen)
    }

    func stop() { running.stop() }

    /// 通知上的动作。会话在 App 里就直接做；不在就交给直播扩展，扩展也没在投时什么都不会发生。
    func perform(_ action: CastNotificationAction) {
        guard lanes.owner == .inApp else {
            link?.perform(action, store: store)
            return
        }
        switch action {
        case .stop: stop()
        case .setMode(let mode):
            objectWillChange.send()
            store.settings.mode = mode
            // 以正在用的为底，别把「只管这次」的存下来
            var using = snapshot.settings
            using.mode = mode
            running.update(settings: using)
        case let .answerSlow(tip, accept): answerSlow(tip, accept: accept)
        }
    }

    func answerSlow(_ tip: SlowTip, accept: Bool) {
        if active { running.answerSlow(tip, accept: accept) }
    }

    /// 镜投里选中的那台；名单里已经没有它就当没选。
    var chosenTvId: String? { selected?.id }

    /// 控制中心、实时卡片上按了停。等停好了才返回，系统接着就来问按钮的状态；会话要先跟电视说再见，所以给几秒。
    func stopAndWait() async {
        perform(.stop)
        for _ in 0..<30 where link?.current() != nil { try? await Task.sleep(nanoseconds: 100_000_000) }
    }

    func switchTv(to id: String) {
        guard active else { return }
        // 正在用的那台可能已经不在名单里了
        guard let tv = tvs.first(where: { $0.id == id }) ?? [snapshot.tv].compactMap({ $0 }).first(where: { $0.id == id }) else { return }
        running.switchTv(to: tv)
    }
}

/// 一次投屏的跑法。
@MainActor
protocol CastRunner: AnyObject {
    var onSnapshot: ((SessionSnapshot) -> Void)? { get set }
    func start(tv: TvRecord, settings: CastSettings, scope: CaptureScope)
    func stop()
    func update(settings: CastSettings)
    func switchTv(to tv: TvRecord)
    func answerSlow(_ tip: SlowTip, accept: Bool)
    /// 另一路已经投上了：还没真正开始的就算了。
    func giveUp()
    /// 镜投回到前台了。
    func cameToFront()
}

extension CastRunner {
    func giveUp() {}
    func cameToFront() {}
}
