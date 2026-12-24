#if DEBUG
import MirrorKit
import SwiftUI

/// 假的控制器：预览、截图、没有电视时点着玩都用它。发行版里没有。
@MainActor
final class DemoCast: CastControlling {
    @Published var snapshot = SessionSnapshot()
    @Published var tvs: [TvRecord] = []
    @Published var selectedTvId: String?
    @Published var searching = false
    @Published var canSingleWindow = false
    @Published var settings = CastSettings() { didSet { if live { snapshot.settings = settings } } }
    var frozen = false
    private var removed: ([TvRecord], String?)?
    private var story: Task<Void, Never>?

    struct NotOurs: Error {}

    /// `-demoName 名字`：第一台换成没起过名、叫这个名字的，看长名放不放得下
    private static let named = UserDefaults.standard.string(forKey: "demoName")
    static let living = TvRecord(id: "a", tvId: "7f3a0000-demo", name: named ?? "客厅电视", customName: named == nil ? "客厅" : nil, host: "10.0.0.11", port: 27183,
                                 lastUsed: Date(timeIntervalSinceNow: -3600), online: true)
    static let bedroom = TvRecord(id: "b", tvId: "21c40000-demo", name: "卧室电视", host: "10.0.0.12", port: 27183,
                                  lastUsed: Date(timeIntervalSinceNow: -90000), online: true)
    static let found = TvRecord(id: "c", tvId: "9e0b0000-demo", name: "小米电视", host: "10.0.0.13", port: 27183, online: true)

    private var live: Bool { [.connecting, .waitingConfirm, .streaming, .reconnecting].contains(snapshot.phase) }

    func search() {
        guard !frozen, !searching else { return }
        searching = true
        Task {
            // `-demoSearch 秒数`：搜得久一点，好看清搜索时的样子
            try? await Task.sleep(nanoseconds: UInt64(max(1.6, UserDefaults.standard.double(forKey: "demoSearch")) * 1_000_000_000))
            if tvs.isEmpty { tvs = [Self.found] }
            searching = false
        }
    }

    func add(scanned: String) throws -> TvRecord {
        guard scanned.contains("jingtou") || scanned.contains("android-tv-mirror") else { throw NotOurs() }
        return insert(Self.bedroom)
    }

    func add(host: String, port: Int) async throws -> TvRecord {
        try await Task.sleep(nanoseconds: 700_000_000)
        if host.hasSuffix(".99") { throw NotOurs() }
        return insert(TvRecord(id: host, name: host, host: host, port: port))
    }

    private func insert(_ tv: TvRecord) -> TvRecord {
        if let old = tvs.first(where: { $0.id == tv.id }) { return old }
        tvs.append(tv)
        return tv
    }

    func rename(_ id: String, to name: String?) {
        if let i = tvs.firstIndex(where: { $0.id == id }) { tvs[i].customName = name }
    }

    func remove(_ ids: Set<String>) {
        removed = (tvs, selectedTvId)
        tvs.removeAll { ids.contains($0.id) }
        if let s = selectedTvId, ids.contains(s) { selectedTvId = tvs.first?.id }
    }

    func undoRemove() { if let r = removed { (tvs, selectedTvId) = r } }

    func start(scope: CaptureScope) {
        guard !frozen, let tv = tvs.first(where: { $0.id == selectedTvId }) else { return }
        story?.cancel()
        story = Task {
            try? await Task.sleep(nanoseconds: 900_000_000)
            go(.connecting, tv: tv, scope: scope)
            try? await Task.sleep(nanoseconds: 1_800_000_000)
            if Task.isCancelled { return }
            go(.waitingConfirm, tv: snapshot.tv, scope: scope, hint: "first_visit")
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            if Task.isCancelled { return }
            go(.streaming, tv: snapshot.tv, scope: scope)
            // `-demoEnd 秒数`：投这么久以后，电视上按返回结束
            let end = UserDefaults.standard.double(forKey: "demoEnd")
            guard end > 0 else { return }
            try? await Task.sleep(nanoseconds: UInt64(end * 1_000_000_000))
            if !Task.isCancelled { go(.ended, tv: snapshot.tv, end: "user") }
        }
    }

    func stop() {
        story?.cancel()
        go(.ended, tv: snapshot.tv, end: "stopped")
    }

    func switchTv(to id: String) {
        guard let tv = tvs.first(where: { $0.id == id }) else { return }
        if id == snapshot.tv?.id {
            snapshot.endCode = "switch_cancelled"
            snapshot.switchingTo = nil
            return
        }
        // 还没有画面：和真的一样直接改投，不经过「切换中」
        if snapshot.phase == .connecting || snapshot.phase == .waitingConfirm { return snapshot.tv = tv }
        snapshot.switchingTo = tv
        if frozen { return }
        Task {
            try? await Task.sleep(nanoseconds: 2_500_000_000)
            guard snapshot.switchingTo?.id == id else { return }
            var s = snapshot
            s.tv = tv
            s.switchingTo = nil
            s.endCode = nil
            snapshot = s
        }
    }

    func slow(_ tip: SlowTip) {
        snapshot.networkSlow = true
        snapshot.slowAdvice = SlowAdvice(tip: tip, popup: tip == .quality ? 1 : 2)
    }

    /// 答应了以后还是慢，过两秒接着问下一条。
    func answerSlow(_ tip: SlowTip, accept: Bool) {
        // 只管这一次，不动存着的
        if accept { if tip == .res720 { snapshot.settings.maxHeight = 720 } else { snapshot.settings.mode = .quality } }
        snapshot.slowAdvice = nil
        guard accept, tip == .quality else { return }
        Task {
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            if live, snapshot.settings.maxHeight > 720 { slow(.res720) }
        }
    }

    func go(_ phase: SessionPhase, tv: TvRecord?, scope: CaptureScope = .wholeScreen, hint: String? = nil, end: String? = nil, ago: Double = 0) {
        var s = SessionSnapshot()
        s.phase = phase
        s.tv = tv
        s.scope = scope
        s.phaseSince = Date(timeIntervalSinceNow: -ago)
        s.settings = settings
        s.hint = hint
        s.endCode = end
        if phase == .streaming {
            s.startedAt = s.phaseSince
            s.pipeline = "vo"
            (s.videoWidth, s.videoHeight, s.fps) = (1920, 1080, 60)
            (s.bitrateKbps, s.rttMs, s.latencyMs, s.dropped) = (11800, 6, 85, 0)
            s.audioOn = true
        }
        snapshot = s
    }
}

/// 各状态的演示数据，名字就是截图的文件名。
enum DemoScene: String, CaseIterable, Identifiable {
    case welcome1, welcome2, welcome3
    case homeFirstSearching, homeNone, homeTwoFound, home, homeMissing, homeNoNetwork, homeSingleWindow, homeLocalNetworkDenied
    case homeManaging, homeUndo, homeAwaiting, homeLaunchNotFound
    case guideBroadcast, guidePicker, guidePickerWindow, picture, manual, rename, findTv, help, settings, settingsNoticesOff, about, tvInfo
    case scan, scanAsk, scanDenied, scanShared
    case connecting, connectingOffline, connectingStarting, confirmFirst, confirmTakeover, tvBusy, scanOnly
    case casting, castingDetails, castingSilent, castingCompat, castingBlack, castingSlow, castingSlow720, castingSwitchList, castingSwitching, castingWindow
    case askSwitch, askDelete, reconnecting
    case endedByTv, takenOver, denied, deniedFirst, timeout, reconnectFailed, lockStopped, shareStopped, systemStopped, encoderError, tvStuck, versionMismatch
    case stoppedSnack

    var id: String { rawValue }

    @MainActor @ViewBuilder var view: some View {
        switch self {
        case .welcome1, .welcome2, .welcome3:
            WelcomeView(page: self == .welcome1 ? 0 : self == .welcome2 ? 1 : 2).environmentObject(model())
        case .scan: ScanView(state: .running).environmentObject(model())
        case .scanAsk: ScanView(state: .asking).environmentObject(model())
        case .scanDenied: ScanView(state: .denied).environmentObject(model())
        case .scanShared: ScanView(state: .shared).environmentObject(model())
        default:
            HomeView(details: self == .castingDetails, switching: self == .castingSwitchList)
                .environmentObject(model())
                .environmentObject(LocalNetworkPermission(fixed: self == .homeLocalNetworkDenied))
                .environmentObject(NoticePermission(fixed: self == .settingsNoticesOff ? .denied : .allowed))
        }
    }

    @MainActor private func model() -> AppModel {
        let c = DemoCast()
        c.frozen = true
        let a = DemoCast.living, b = DemoCast.bedroom
        c.tvs = [a, b]
        c.selectedTvId = a.id
        let defaults = UserDefaults(suiteName: "demo-\(rawValue)")!
        defaults.set(true, forKey: "ui.welcomed")
        defaults.set(true, forKey: "ui.startGuided")
        // iPad 图按 iOS 27 起的做法出，和真机一致
        var method: StartMethod = Device.isPad && self != .guideBroadcast ? .contentPicker : .broadcastButton
        if [.homeSingleWindow, .homeAwaiting, .guidePicker, .guidePickerWindow, .castingWindow].contains(self) {
            method = .contentPicker
            c.canSingleWindow = true
        }

        switch self {
        case .homeFirstSearching: (c.tvs, c.selectedTvId, c.searching) = ([], nil, true)
        case .homeNone, .homeNoNetwork: (c.tvs, c.selectedTvId) = ([], nil)
        case .homeTwoFound:
            var other = b
            other.lastUsed = nil
            (c.tvs, c.selectedTvId) = ([other, DemoCast.found], nil)
        case .homeMissing, .homeLaunchNotFound: c.tvs[0].online = false
        case .homeLocalNetworkDenied: c.tvs[0].online = false; c.tvs[1].online = false
        case .homeManaging, .askDelete: c.tvs.append(DemoCast.found)
        case .homeUndo: c.tvs = [a]
        case .connecting: c.go(.connecting, tv: a, ago: 1)
        case .connectingOffline: c.go(.connecting, tv: a, hint: "unreachable", ago: 8)
        case .connectingStarting: c.go(.connecting, tv: a, hint: "refused", ago: 46)
        case .confirmFirst: c.go(.waitingConfirm, tv: a, hint: "first_visit", ago: 14)
        case .confirmTakeover: c.go(.waitingConfirm, tv: a, hint: "need_confirm", ago: 14)
        case .tvBusy: c.go(.waitingConfirm, tv: a, hint: "busy", ago: 20)
        case .scanOnly: c.go(.waitingConfirm, tv: a, hint: "first_scan", ago: 5)
        case .casting, .castingDetails, .castingSwitchList, .askSwitch: c.go(.streaming, tv: a, ago: 743)
        case .castingSilent:
            c.settings.sendAudio = false
            c.go(.streaming, tv: a, ago: 63)
            c.snapshot.audioOn = false
        case .castingCompat:
            c.go(.streaming, tv: a, ago: 63)
            c.snapshot.pipeline = "codec"
            c.snapshot.fps = 30
        case .castingBlack:
            c.go(.streaming, tv: a, ago: 63)
            c.snapshot.blackScreen = true
        case .castingSlow:
            c.go(.streaming, tv: a, ago: 63)
            c.slow(.quality)
        case .castingSlow720:
            c.settings.mode = .quality
            c.go(.streaming, tv: a, ago: 63)
            c.slow(.res720)
        case .castingSwitching:
            c.go(.streaming, tv: a, hint: "need_confirm", ago: 63)
            c.snapshot.switchingTo = b
        case .castingWindow: c.go(.streaming, tv: a, scope: .singleWindow, ago: 63)
        case .reconnecting: c.go(.reconnecting, tv: a, ago: 6)
        case .endedByTv: c.go(.ended, tv: a, end: "user")
        case .takenOver: c.go(.ended, tv: a, end: "replaced")
        case .denied, .deniedFirst:
            c.go(.denied, tv: a, end: self == .denied ? "denied_busy" : "first_visit")
            c.snapshot.retryAfterMs = 48_000
        case .timeout: c.go(.ended, tv: a, end: "timeout_unreachable")
        case .reconnectFailed: c.go(.ended, tv: a, end: "reconnect_failed")
        case .lockStopped: c.go(.ended, tv: a, end: "screen_off")
        case .shareStopped: c.go(.ended, tv: a, end: "projection_stopped")
        case .systemStopped: c.go(.ended, tv: a, end: "system_stopped")
        case .encoderError: c.go(.ended, tv: a, end: "encoder_error")
        case .tvStuck: c.go(.ended, tv: a, end: "media_stuck")
        case .versionMismatch: c.go(.ended, tv: a, end: "version")
        default: break
        }

        let m = AppModel(c, startMethod: method, defaults: defaults, watchNetwork: false)
        switch self {
        case .homeSingleWindow, .guidePickerWindow: m.choose(scope: .singleWindow)
        case .homeAwaiting: m.start()
        case .homeNoNetwork: m.pretendOffline()
        case .homeManaging: m.manage(starting: a)
        case .askDelete:
            m.manage(starting: a)
            m.togglePick(b)
            later { m.ask = .delete([a.id, b.id]) }
        case .askSwitch: later { m.ask = .switchTv(to: b) }
        case .homeUndo: m.snack = Snack(text: "已删除「卧室电视-21C4」", icon: "trash", undo: true, seconds: 600)
        case .stoppedSnack: m.snack = Snack(text: "已停止投屏", seconds: 600)
        case .homeLaunchNotFound: m.launchNotice = .notFound(a)
        case .guideBroadcast, .guidePicker: later { m.sheet = .startGuide }
        case .picture: later { m.sheet = .picture }
        case .manual: later { m.sheet = .manual }
        case .rename: later { m.sheet = .rename(a.id) }
        case .findTv: later { m.sheet = .findTv }
        case .tvInfo: later { m.sheet = .tvInfo(a.id) }
        case .help: later { m.sheet = .help }
        case .settings, .settingsNoticesOff: later { m.sheet = .settings }
        case .about: later { m.sheet = .about }
        default: break
        }
        if self == .guidePickerWindow { later { m.sheet = .startGuide } }
        return m
    }

    @MainActor private func later(_ go: @escaping @MainActor () -> Void) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { MainActor.assumeIsolated(go) }
    }
}

/// 用启动参数 `-demo 名字` 直接看某个状态；`-demo play` 是能点着走一遍的假流程。
struct DemoRoot: View {
    /// 没带 `-demo` 时是 nil。
    static var requested: String? { UserDefaults.standard.string(forKey: "demo") }
    var name: String

    var body: some View {
        if let s = DemoScene(rawValue: name) { DemoHolder(scene: s) } else { RootView(cast: DemoRoot.playing) }
    }

    @MainActor private static let playing: DemoCast = {
        let c = DemoCast()
        c.tvs = [DemoCast.living, DemoCast.bedroom]
        c.canSingleWindow = Device.isPad
        return c
    }()
}

/// 只建一次，免得刷新时把演示数据重置。
private struct DemoHolder: View {
    let scene: DemoScene
    @State private var built: AnyView?
    var body: some View {
        ZStack { if let built { built } else { Color(.systemGroupedBackground) } }.onAppear { if built == nil { built = AnyView(scene.view.tint(Brand.accent)) } }
    }
}

struct DemoScene_Previews: PreviewProvider {
    static var previews: some View {
        ForEach(DemoScene.allCases) { s in
            DemoHolder(scene: s).previewDisplayName(s.rawValue)
        }
    }
}
#endif
