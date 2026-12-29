import ActivityKit
import Combine
import MirrorKit
import Network
import SwiftUI
import UIKit

/// 点「开始投屏」以后，系统的选择框怎么出来。
enum StartMethod {
    /// iOS 27 起：由控制器弹系统的内容选择器。
    case contentPicker
    /// iOS 27 之前：系统直播按钮，要用户的手指真的点到它（见 BroadcastButton）。
    case broadcastButton

    static var system: StartMethod {
        if #available(iOS 27, *) { return .contentPicker }
        return .broadcastButton
    }
}

enum Sheet: Identifiable, Equatable {
    case startGuide, picture, manual, findTv, help, settings, about, scan
    case rename(String)
    /// 一台电视的详情：原名、地址、改名、删除。
    case tvInfo(String)

    var id: String {
        switch self {
        case .rename(let tv): return "rename-" + tv
        case .tvInfo(let tv): return "tvInfo-" + tv
        default: return String(describing: self)
        }
    }
}

struct Snack: Equatable, Identifiable {
    let id = UUID()
    var text: String
    var icon = "checkmark.circle"
    var undo = false
    var seconds: Double = 3
}

/// 要用户再确认一次的事。
enum Ask: Identifiable, Equatable {
    case switchTv(to: TvRecord)
    case delete(Set<String>)
    /// 没允许「本地网络」就点了开始。
    case localNetwork

    var id: String {
        switch self {
        case .switchTv(let tv): return "switch-" + tv.id
        case .delete: return "delete"
        case .localNetwork: return "localNetwork"
        }
    }
}

/// 从图标、快捷指令进来没投成，首页最上面说明原因。
enum LaunchNotice: Equatable {
    case notFound(TvRecord), removed, noTv
}

/// 界面自己的状态；投屏的事全部交给 CastControlling。
@MainActor
final class AppModel: ObservableObject {
    let cast: any CastControlling
    let startMethod: StartMethod
    /// 开始投屏前要先办的事：没问过能不能发通知的，问一次。由 RootView 接上。
    var beforeStart: () async -> Void = {}

    @Published var sheet: Sheet? { didSet { watchTvs() } }
    @Published var snack: Snack?
    @Published var ask: Ask? { didSet { watchTvs() } }
    @Published var scope: CaptureScope = .wholeScreen
    @Published var managing = false
    @Published var picked: Set<String> = []
    @Published var showWelcome = false { didSet { watchTvs() } }
    @Published var launchNotice: LaunchNotice?
    @Published private(set) var networkUp = true
    /// 点了开始，正在等用户在系统的框里点。
    @Published private(set) var awaitingSystem = false { didSet { watchTvs() } }
    /// 镜投开在前台。由 RootView 跟着改。
    var inFront = false { didSet { watchTvs() } }
    @Published private(set) var dismissedEnd: Date?
    @Published private var blackHidden = false
    /// 刚答的那条：等会话认的这几秒先不显示。
    @Published private var slowAnswer: SlowAnswer?
    private var slowWait: Task<Void, Never>?

    private var watch: AnyCancellable?
    private let monitor = NWPathMonitor()
    private var lastSnap: SessionSnapshot
    private var lastPhase: SessionPhase
    private var lastSwitching: TvRecord?
    private var awaitingTimeout: Task<Void, Never>?
    private var launchTask: Task<Void, Never>?
    private var reask: Task<Void, Never>?
    private var reaskTo: TvRecord?
    private var launchWait: LaunchWait?
    private var stoppedByUser = false
    private let defaults: UserDefaults

    init<C: CastControlling>(_ cast: C, startMethod: StartMethod = .system, defaults: UserDefaults = .standard,
                             watchNetwork: Bool = true) {
        self.cast = cast
        self.startMethod = startMethod
        self.defaults = defaults
        lastSnap = cast.snapshot
        lastPhase = cast.snapshot.phase
        lastSwitching = cast.snapshot.switchingTo
        showWelcome = !defaults.bool(forKey: Keys.welcomed)
        if cast.canSingleWindow, defaults.string(forKey: Keys.scope) == CaptureScope.singleWindow.rawValue {
            scope = .singleWindow
        }
        // objectWillChange 在改之前发，放到下一轮主循环再读新值
        watch = cast.objectWillChange.receive(on: DispatchQueue.main).sink { [weak self] _ in
            MainActor.assumeIsolated { self?.castChanged() }
        }
        // 正问着要不要换到扫的那台，才知道是另一台：重新问。框已经收了的不管
        (cast as? TvListKeeping)?.onScannedAnother = { [weak self] first, real in
            guard let self, case .switchTv(let tv) = self.ask, tv.id == first.id else { return }
            self.reaskTo = real
            self.reask?.cancel()
            self.reask = Task { [weak self] in await self?.askAgain() }
        }
        if watchNetwork {
            monitor.pathUpdateHandler = { [weak self] path in
                let up = path.status == .satisfied
                    && (path.usesInterfaceType(.wifi) || path.usesInterfaceType(.wiredEthernet) || path.usesInterfaceType(.other))
                Task { @MainActor in self?.network(up: up) }
            }
            monitor.start(queue: DispatchQueue(label: "jingtou.ui.network"))
        }
    }

    deinit { monitor.cancel() }

    private enum Keys {
        static let welcomed = "ui.welcomed"
        static let guided = "ui.startGuided"
        static let scope = "ui.scope"
    }

    // MARK: 读

    var snap: SessionSnapshot { cast.snapshot }
    var tvs: [TvRecord] { cast.tvs }
    var selected: TvRecord? { tvs.first { $0.id == cast.selectedTvId } }

    /// 正在连、正在投、正在重连。
    var busy: Bool {
        switch snap.phase {
        case .connecting, .waitingConfirm, .streaming, .reconnecting: return true
        case .idle, .denied, .ended: return false
        }
    }

    var hasRecords: Bool { tvs.contains { recorded($0) } }

    /// 上次为什么结束；用户收掉了、或者是自己点的停止，就没有。
    var ending: Ending? {
        guard !awaitingSystem, snap.phase == .ended || snap.phase == .denied, dismissedEnd != snap.phaseSince else { return nil }
        return Ending.of(snap)
    }

    enum Tip: Equatable { case black, slow(SlowTip) }

    /// 投屏中最多一张提示，黑屏的在前。
    var tip: Tip? {
        guard snap.phase == .streaming, snap.switchingTo == nil else { return nil }
        if snap.blackScreen, !blackHidden { return .black }
        if let t = snap.slowAdvice?.tip, t != slowAnswer?.tip { return .slow(t) }
        return nil
    }

    var settings: CastSettings { busy ? snap.settings : cast.settings }

    func setting(_ change: (inout CastSettings) -> Void) {
        var s = cast.settings
        // 投屏中以正在用的为底，免得把「只管这次」的冲掉
        if busy { s = snap.settings }
        change(&s)
        cast.settings = s
    }

    /// 首次开始前要不要先看一眼「系统的框里点哪个」。
    var needsStartGuide: Bool { !defaults.bool(forKey: Keys.guided) }

    /// 切到别的 App 会不会断：系统直播那条路不会；App 自己采集那条还没在真机上证实，先不说。
    var survivesSwitching: Bool { startMethod == .broadcastButton }

    /// 投着时有没有实时卡片：只有会话跑在 App 里那条路有，系统直播那条路是普通通知；用户在系统里关了「实时活动」也是。
    var castsWithCard: Bool {
        guard startMethod == .contentPicker, #available(iOS 16.1, *) else { return false }
        return ActivityAuthorizationInfo().areActivitiesEnabled
    }

    // MARK: 状态变化

    private func castChanged() {
        objectWillChange.send()
        let s = cast.snapshot
        let previousCode = lastSnap.endCode
        let moved = s.moved(from: lastSnap)
        lastSnap = s
        // 默认选中跟着投到的那台走。还没画面就改投的不经过「切换中」，等不到 switchFinished
        if let id = moved?.id, tvs.contains(where: { $0.id == id }) { cast.selectedTvId = id }
        if s.phase != lastPhase {
            let old = lastPhase
            lastPhase = s.phase
            phaseChanged(from: old, to: s)
        }
        // 扩展回传的快照可能跳过整个切换过程。本地失败无需知道候选名也能给出下一步。
        let target = lastSwitching
        lastSwitching = s.switchingTo
        if s.switchingTo == nil {
            if let code = s.endCode, code == "switch_trust_save_failed" || code == "switch_record_deleted",
               target != nil || previousCode != code, let text = CastEndText.of(String(code.dropFirst("switch_".count))) {
                show(Snack(text: "没能切换。" + text.note, icon: "exclamationmark.circle", seconds: 5))
            } else if let target {
                switchFinished(target, s)
            }
        }
        if !s.blackScreen { blackHidden = false }
        if let a = slowAnswer, a.settled(s) {
            slowAnswer = nil
            if let text = a.reply(s, saved: cast.settings) { show(Snack(text: text, seconds: 4)) }
        }
        if !cast.searching { autoSelect() }
        // 后来找到了：收掉「没找到」的提示。隔了一会儿的，不突然替用户开始
        if case .notFound(let tv) = launchNotice, tvs.contains(where: { $0.id == tv.id && $0.online == true }) { launchNotice = nil }
        watchTvs()
    }

    /// 首页开着、没在投时，悄悄问列表里的电视还在不在、改名没有。
    private func watchTvs() {
        (cast as? TvListKeeping)?.watchTvs(TvDirectory.mayWatch(inFront: inFront, covered: sheet != nil || ask != nil || showWelcome,
                                                               preparing: awaitingSystem, phase: snap.phase))
    }

    private func phaseChanged(from old: SessionPhase, to s: SessionSnapshot) {
        if s.phase != .idle { endAwaiting() }
        // 问着要不要换电视，这边已经停了：框上的话不对了，收掉，下面会写为什么停
        if !busy, case .switchTv = ask { ask = nil }
        switch s.phase {
        case .connecting, .waitingConfirm, .streaming:
            if old == .idle || old == .ended || old == .denied {
                stoppedByUser = false
                blackHidden = false
                slowAnswer = nil
                managing = false
                launchNotice = nil
                if sheet == .startGuide { sheet = nil }
            }
            if s.phase == .streaming { Haptic.success() }
        case .idle, .ended:
            if stoppedByUser || s.endCode == "stopped" {
                show(Snack(text: old == .streaming || old == .reconnecting ? "已停止投屏" : "已取消投屏"))
                dismissedEnd = s.phaseSince
            } else if s.endCode != nil { Haptic.warning() }
            stoppedByUser = false
        case .denied:
            Haptic.warning()
        case .reconnecting:
            break
        }
    }

    private func switchFinished(_ target: TvRecord, _ s: SessionSnapshot) {
        guard s.phase == .streaming || s.phase == .reconnecting, let now = s.tv else { return }
        if now.id == target.id {
            cast.selectedTvId = target.id
            show(Snack(text: "已切换到\(q(target))"))
            return
        }
        let still = "，仍在投\(q(now))"
        switch s.endCode {
        case "switch_cancelled": show(Snack(text: "已取消切换" + still))
        case "switch_denied": show(Snack(text: "\(q(target))没有同意" + still, icon: "exclamationmark.circle", seconds: 4))
        case "switch_unreachable": show(Snack(text: "连不上\(q(target))" + still, icon: "exclamationmark.circle", seconds: 4))
        case "switch_timeout": show(Snack(text: "等了 2 分钟，\(q(target))没接上" + still, icon: "exclamationmark.circle", seconds: 4))
        default: show(Snack(text: "没能换到\(q(target))" + still, icon: "exclamationmark.circle", seconds: 4))
        }
    }

    private func network(up: Bool) {
        guard up != networkUp else { return }
        networkUp = up
        if up, !busy { cast.search(auto: true) }
    }

    /// 上次投过的默认选中；没投过、又只搜到一台，也替用户选上。
    private func autoSelect() {
        guard !busy, selected == nil else { return }
        let last = tvs.filter { $0.lastUsed != nil }.max { $0.lastUsed! < $1.lastUsed! }
        if let id = last?.id ?? (tvs.count == 1 ? tvs[0].id : nil), cast.selectedTvId != id { cast.selectedTvId = id }
    }

    // MARK: 动作

    func appeared() {
        autoSelect()
        if !busy, !showWelcome { cast.search(auto: true) }
    }

    func finishWelcome() {
        defaults.set(true, forKey: Keys.welcomed)
        showWelcome = false
        if !busy { cast.search() }
    }

    func choose(scope: CaptureScope) {
        self.scope = scope
        defaults.set(scope.rawValue, forKey: Keys.scope)
    }

    func tapTv(_ tv: TvRecord) {
        if managing { return togglePick(tv) }
        if busy {
            guard tv.id != snap.tv?.id, tv.id != snap.switchingTo?.id else { return }
            askSwitch(to: tv)
        } else {
            if cast.selectedTvId != tv.id { Haptic.pick() }
            cast.selectedTvId = tv.id
            if case .notFound = launchNotice { launchNotice = nil }
        }
    }

    /// 从长按菜单打开面板。菜单开着时，没投过的那台关了，那一行已经收掉：说一声，不弹空面板。
    func fromMenu(_ panel: Sheet, _ tv: TvRecord) {
        if tvs.contains(where: { $0.id == tv.id }) { sheet = panel } else { show(Snack(text: "没找到\(q(tv))，可能关了", icon: "exclamationmark.circle")) }
    }

    /// 问要不要换到这台。面板、扫码页还没收完也可以直接调：`SheetHost` 会等收完再弹。
    func askSwitch(to tv: TvRecord) {
        guard busy, let now = snap.tv, tv.id != now.id else { return }
        // 刚加的电视排在最前，会变成默认选中；先认准正在投的这台，取消切换后不会投错
        cast.selectedTvId = now.id
        ask = .switchTv(to: tv)
    }

    /// 框开着时换不了里面的字，要收掉重弹。正在弹出来的框不能收、没收完的时候不能弹：不然新的框点了没反应。
    private func askAgain() async {
        let old = ask
        await waitForPage { $0?.isBeingPresented == true || $0?.isBeingDismissed == true }
        if Task.isCancelled { return }
        // 等的时候取消了
        guard ask == old else { return reaskTo = nil }
        ask = nil
        await waitForPage { $0 != nil }
        guard !Task.isCancelled, let tv = reaskTo else { return }
        reaskTo = nil
        if ask == nil { askSwitch(to: tv) }
    }

    /// 等到最上面盖着的页面、对话框不再是 `busy` 那样，最多 3 秒。
    private func waitForPage(while busy: (UIViewController?) -> Bool) async {
        for _ in 0..<30 {
            try? await Task.sleep(nanoseconds: 100_000_000)
            let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
            if Task.isCancelled || !busy(scene?.windows.first?.rootViewController?.presentedViewController) { return }
        }
    }

    /// 真正开始。系统直播按钮那条路由按钮自己弹框，这里只是先把投到哪台、投什么交代好。
    func start() {
        guard selected != nil, !busy else { return }
        dropLaunch()
        defaults.set(true, forKey: Keys.guided)
        dismissedEnd = snap.phaseSince
        launchNotice = nil
        awaitingSystem = true
        cast.start(scope: startMethod == .broadcastButton ? .wholeScreen : scope)
        awaitingTimeout?.cancel()
        // 用户在系统的框外面点一下就算取消，系统不会告诉我们，所以等一会儿自己恢复
        awaitingTimeout = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 25_000_000_000)
            if !Task.isCancelled { self?.awaitingSystem = false }
        }
    }

    func endAwaiting() {
        awaitingTimeout?.cancel()
        awaitingTimeout = nil
        if awaitingSystem { awaitingSystem = false }
    }

    func stop() {
        stoppedByUser = true
        endAwaiting()
        cast.stop()
    }

    func confirmSwitch(_ tv: TvRecord) {
        // 已经知道扫的是另一台，框还没来得及换
        let tv = reaskTo ?? tv
        reask?.cancel()
        reaskTo = nil
        // 点下去的那一刻正好停了，就选中这台，再点开始就投到它
        if busy { cast.switchTv(to: tv.id) } else { cast.selectedTvId = tv.id }
    }

    func cancelSwitch() {
        if let now = snap.tv { cast.switchTv(to: now.id) }
    }

    func dismissEnding() { dismissedEnd = snap.phaseSince }

    func hideBlackTip() { blackHidden = true }

    func answerSlow(_ tip: SlowTip, accept: Bool) {
        slowAnswer = SlowAnswer(tip: tip, accept: accept)
        cast.answerSlow(tip, accept: accept)
        slowWait?.cancel()
        slowWait = Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(SlowAnswer.waitSeconds * 1e9))
            if !Task.isCancelled { self?.slowAnswer = nil }
        }
    }

    func show(_ s: Snack) {
        snack = s
        UIAccessibility.post(notification: .announcement, argument: s.text)
    }

    // MARK: 找电视

    /// 扫到的码、从系统相机打开的网址都走这里。
    @discardableResult
    func add(scanned text: String) -> Bool {
        guard let tv = try? cast.add(scanned: text) else { return false }
        if busy {
            askSwitch(to: tv)
        } else {
            cast.selectedTvId = tv.id
            launchNotice = nil
            showAdded(tv)
        }
        return true
    }

    /// 有的码里没有名字，这时名字就是一串地址，不念给用户听。
    func showAdded(_ tv: TvRecord) {
        show(Snack(text: "已添加\(tv.showName.hasPrefix(tv.host) ? "这台电视" : q(tv))，可以开始投屏了"))
    }

    func open(url: URL) {
        if showWelcome { finishWelcome() }
        sheet = nil
        if !add(scanned: url.absoluteString) {
            show(Snack(text: "这个码认不出来，扫一下电视上的二维码试试", icon: "exclamationmark.circle", seconds: 4))
        }
    }

    // MARK: 起名、删除

    func rename(_ tv: TvRecord, to name: String?) {
        cast.rename(tv.id, to: name)
        show(Snack(text: name.map { "改好了，叫「\($0)」" } ?? "已恢复原名「\(tv.originalName)」"))
    }

    /// 正在用的那几台不能删。
    func inUse(_ tv: TvRecord) -> Bool {
        busy && (tv.id == snap.tv?.id || tv.id == snap.switchingTo?.id) || awaitingSystem && tv.id == cast.selectedTvId
    }

    func remove(_ ids: Set<String>) {
        let gone = tvs.filter { ids.contains($0.id) && recorded($0) && !inUse($0) }
        guard !gone.isEmpty else { return }
        cast.remove(Set(gone.map(\.id)))
        if gone.contains(where: { $0.id == snap.tv?.id }), !busy { dismissedEnd = snap.phaseSince }
        picked = []
        managing = false
        show(Snack(text: gone.count == 1 ? "已删除\(q(gone[0]))" : "已删除 \(gone.count) 台电视", icon: "trash", undo: true, seconds: 6))
    }

    func undoRemove() {
        cast.undoRemove()
        show(Snack(text: "已经恢复了"))
    }

    func manage(starting tv: TvRecord? = nil) {
        guard !busy else { return }
        picked = tv.map { recorded($0) ? [$0.id] : [] } ?? []
        managing = true
    }

    func togglePick(_ tv: TvRecord) {
        guard recorded(tv), !inUse(tv) else { return }
        if picked.contains(tv.id) { picked.remove(tv.id) } else { picked.insert(tv.id) }
    }

    // MARK: 从图标、快捷指令进来

    /// 长按图标的「投到 某某」、快捷指令：先找到那台电视，再请用户点系统的框。
    func launch(tvId: String?) {
        if showWelcome { finishWelcome() }
        sheet = nil
        guard !busy else { return }
        let history = tvs.filter { $0.lastUsed != nil }.sorted { $0.lastUsed! > $1.lastUsed! }
        guard let tv = tvId.map({ id in tvs.first { $0.id == id } }) ?? history.first else {
            launchNotice = tvId == nil ? .noTv : .removed
            return
        }
        cast.selectedTvId = tv.id
        cast.search(auto: true)
        launchNotice = nil
        launchTask?.cancel()
        // 靠 VPN 才连得到的搜不到，直接开始
        if (cast as? TvListKeeping)?.isOffLan(tv.id) == true { return beginStart() }
        launchWait = LaunchWait(tvId: tv.id)
        launchTask = Task { [weak self] in
            while true {
                try? await Task.sleep(nanoseconds: LaunchWait.tickMs * 1_000_000)
                guard let self, !Task.isCancelled, !self.busy else { return }
                let online = self.tvs.first { $0.id == tv.id }?.online == true
                switch self.launchWait?.tick(selected: self.cast.selectedTvId, panelOpen: self.sheet != nil, online: online) {
                case .wait: continue
                case .start: return self.beginStart()
                case .notFound: self.launchNotice = .notFound(tv)
                case .dropped, nil: break
                }
                return
            }
        }
    }

    /// 进了后台，或者用户自己点了开始：不再替他等。
    func dropLaunch() { launchWait?.drop() }

    /// 不是从主按钮来的开始：能直接弹系统框就弹，不能就摆出带按钮的说明。
    func beginStart() {
        dropLaunch()
        Task {
            await beforeStart()
            guard !busy else { return }
            if startMethod == .contentPicker, !needsStartGuide { start() } else { sheet = .startGuide }
        }
    }
}

#if DEBUG
extension AppModel {
    func pretendOffline() { networkUp = false }
}
#endif

enum Haptic {
    @MainActor static func pick() { UISelectionFeedbackGenerator().selectionChanged() }
    @MainActor static func success() { UINotificationFeedbackGenerator().notificationOccurred(.success) }
    @MainActor static func warning() { UINotificationFeedbackGenerator().notificationOccurred(.warning) }
}
