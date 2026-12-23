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
    private let runner: CastRunner

    init(way: CaptureWay = .current) {
        self.way = way
        store = TvStore(appGroup: AppGroup.identifier)
        directory = TvDirectory(store: store)
        #if canImport(ScreenCaptureKit)
        if #available(iOS 27, *), way == .inApp {
            runner = InAppRunner(store: store)
        } else {
            runner = BroadcastRemote()
        }
        #else
        runner = BroadcastRemote()
        #endif
        directory.onChange = { [weak self] in
            self?.objectWillChange.send()
            self?.prepare()
        }
        runner.onSnapshot = { [weak self] in self?.show($0) }
        runner.resume()
        prepare()
    }

    /// 真机自测用：启动参数 `-keepAwake YES`，不管有没有在投都不自动锁屏。
    static let keepAwake = UserDefaults.standard.bool(forKey: "keepAwake")

    private func show(_ s: SessionSnapshot) {
        guard s != snapshot else { return }
        snapshot = s
        // 镜投开在前台时别自动锁屏，一锁屏系统就停掉投屏
        UIApplication.shared.isIdleTimerDisabled = active || Self.keepAwake
        prepare()
    }

    /// 没在投的时候，把选中的电视和设置随时交代好：用户可能不点 App 里的按钮，直接从控制中心开始。
    private func prepare() {
        guard !active else { return }
        runner.prepare(tv: selected, settings: settings)
    }

    private var selected: TvRecord? { selectedTvId.flatMap { id in tvs.first { $0.id == id } } }

    private var active: Bool {
        switch snapshot.phase {
        case .connecting, .waitingConfirm, .streaming, .reconnecting: return true
        case .idle, .denied, .ended: return false
        }
    }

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
            if active { runner.update(settings: newValue) } else { prepare() }
        }
    }

    func start(scope: CaptureScope) {
        guard !active, let tv = selected else { return }
        runner.start(tv: tv, settings: settings, scope: canSingleWindow ? scope : .wholeScreen)
    }

    func stop() { runner.stop() }

    /// 通知上的动作。会话在 App 里就直接做；不在就交给直播扩展，扩展也没在投时什么都不会发生。
    func perform(_ action: CastNotificationAction) {
        guard way == .inApp, active else {
            CastLink(group: AppGroup.identifier)?.perform(action, store: store)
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
            runner.update(settings: using)
        }
    }

    func switchTv(to id: String) {
        guard active else { return }
        // 正在用的那台可能已经不在名单里了
        guard let tv = tvs.first(where: { $0.id == id }) ?? [snapshot.tv].compactMap({ $0 }).first(where: { $0.id == id }) else { return }
        runner.switchTv(to: tv)
    }
}

/// 一次投屏的跑法。
@MainActor
protocol CastRunner: AnyObject {
    var onSnapshot: ((SessionSnapshot) -> Void)? { get set }
    /// App 刚起来：接上可能还在跑的投屏。
    func resume()
    /// 没在投时，选中的电视或设置变了；nil 是没有选中的电视。
    func prepare(tv: TvRecord?, settings: CastSettings)
    func start(tv: TvRecord, settings: CastSettings, scope: CaptureScope)
    func stop()
    func update(settings: CastSettings)
    func switchTv(to tv: TvRecord)
}
