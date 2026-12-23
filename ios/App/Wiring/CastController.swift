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
final class CastController: ObservableObject, CastControlling {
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
        directory.onChange = { [weak self] in
            self?.objectWillChange.send()
            self?.prepare()
        }
        link?.markInApp(false) // 上次在 App 里投着时被杀掉，来不及清
        inApp?.onSnapshot = { [weak self] in
            self?.link?.markInApp($0.phase.isActive)
            self?.show($0, from: .inApp)
        }
        remote.onSnapshot = { [weak self] in self?.show($0, from: .broadcast) }
        remote.resume()
        prepare()
    }

    /// 真机自测用：启动参数 `-keepAwake YES`，不管有没有在投都不自动锁屏。
    static let keepAwake = UserDefaults.standard.bool(forKey: "keepAwake")

    private func show(_ s: SessionSnapshot, from lane: CastLanes.Lane) {
        guard lanes.report(s, from: lane) else { return }
        // 系统的选择框还开着，用户却从控制中心开了直播
        if lanes.owner == .broadcast { inApp?.giveUp() }
        guard s != snapshot else { return }
        snapshot = s
        // 镜投开在前台时别自动锁屏，一锁屏系统就停掉投屏
        UIApplication.shared.isIdleTimerDisabled = active || Self.keepAwake
        prepare()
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
    func rename(_ id: String, to name: String?) { directory.rename(id, to: name) }
    func remove(_ ids: Set<String>) { directory.remove(ids) }
    func undoRemove() { directory.undoRemove() }

    // MARK: 投屏

    var settings: CastSettings {
        get { store.settings }
        set {
            objectWillChange.send()
            store.settings = newValue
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
            // 以正在用的为底，别把「只管这次」的 720p 存下来
            var using = snapshot.settings
            using.mode = mode
            running.update(settings: using)
        }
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
    /// 另一路已经投上了：还没真正开始的就算了。
    func giveUp()
}

extension CastRunner {
    func giveUp() {}
}
