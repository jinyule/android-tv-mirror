import Foundation
import os
import UserNotifications
#if canImport(UIKit)
import UIKit
#endif

// 投屏的本地通知：投屏中一条（长按能切模式、停止），异常结束一条。
// 会话跑在哪个进程就由哪个进程发；点动作由系统叫起 App，在 CastNotificationCenter 里收。

public enum CastNotificationPermission: Sendable {
    /// 还没问过，可以弹系统的框。
    case notAsked
    /// 用户关掉了，只能去系统设置里开。
    case denied
    case allowed
}

public enum CastNotificationAction: Equatable, Sendable {
    case stop, setMode(CastMode)
    /// 答「网络有点慢」。
    case answerSlow(SlowTip, accept: Bool)
}

/// 会话每报一次快照就 `update` 一次，要不要发、要不要清由它判断。没授权时系统不收，不影响投屏。
public final class CastNotifier: Sendable {
    /// 进程被系统杀掉时来不及说话：先排一条「中断了」，活着就不停往后推。
    static let deadAfterMs: Int64 = 60_000
    /// 隔多久往后推一次；上次没发出去的（比如还没授权）也隔这么久再试。
    static let renewMs: Int64 = 20_000

    private struct State {
        var active = false
        var shown: CastNote?
        var triedMs: Int64?
        var armedMs: Int64?
        var lastEnd: Date?
        /// 「网络有点慢」弹到第几次了，现在挂着哪条。
        var tipPopup = 0
        var tipOn: SlowTip?
    }

    private let poster: NotePoster
    private let now: @Sendable () -> Int64
    private let enabled: @Sendable () -> Bool
    /// 另一路正在投：通知是它的，这边结束时别去清。
    private let otherCasting: @Sendable () -> Bool
    private let s = Locked(State())
    private let sending = DispatchGroup()

    /// - Parameter link: App 里那一路要传，用来看直播扩展是不是正在投（两边共用通知编号）。
    public convenience init(link: CastLink? = nil) {
        self.init(poster: SystemNotePoster(), enabled: { Self.isEnabled }, otherCasting: { link?.readSnapshot()?.phase.isActive ?? false })
    }

    init(poster: NotePoster, enabled: @escaping @Sendable () -> Bool, otherCasting: @escaping @Sendable () -> Bool = { false },
         now: @escaping @Sendable () -> Int64 = { Proto.nowMs() }) {
        self.poster = poster
        self.now = now
        self.enabled = enabled
        self.otherCasting = otherCasting
    }

    /// 任意线程，不阻塞。
    public func update(_ snapshot: SessionSnapshot) { update(snapshot, onCard: false) }

    /// - Parameter onCard: 实时卡片在，「正在投到」和「投屏中断了」都由它说，这边不再各放一条；异常结束的原因还是由通知说。
    public func update(_ snapshot: SessionSnapshot, onCard: Bool) {
        guard enabled() else { return turnedOff() }
        switch snapshot.phase {
        case .connecting, .waitingConfirm, .streaming, .reconnecting: running(snapshot, onCard)
        case .idle, .denied, .ended: over(snapshot)
        }
    }

    /// 扩展进程要退出前叫一次，等发的、撤的都在系统那边办完。
    public func flush(timeout: TimeInterval = 0.5) { _ = sending.wait(timeout: .now() + timeout) }

    private func running(_ snap: SessionSnapshot, _ onCard: Bool) {
        let t = now()
        let (first, covered, disarm, show, again, arm, late): (Bool, Bool, Bool, CastNote?, CastNote?, Bool, Bool) = s.with {
            let first = !$0.active
            if first { $0 = State(active: true, lastEnd: $0.lastEnd) }
            // 先发了通知，卡片后来才开成
            let covered = onCard && $0.shown != nil
            if covered { $0.shown = nil }
            let disarm = onCard && $0.armedMs != nil
            // 卡片被划掉以后马上轮到通知，不用等
            if onCard { ($0.triedMs, $0.armedMs) = (nil, nil) }
            var show: CastNote?
            // 断线重连时留着原来那条，不打扰；一条都没有（卡片这时被划掉）才补
            if !onCard, snap.phase == .streaming || (snap.phase == .reconnecting && $0.shown == nil) {
                let note = CastNote.casting(snap)
                // 内容变了马上换；没发出去的隔一阵再试
                if note != $0.shown, $0.shown != nil || t - ($0.triedMs ?? .min / 2) >= Self.renewMs {
                    $0.shown = note
                    $0.triedMs = t
                    show = note
                }
            }
            let sinceArm = t - ($0.armedMs ?? t)
            let arm = !onCard && ($0.armedMs == nil || sinceArm >= Self.renewMs)
            if arm { $0.armedMs = t }
            return (first, covered, disarm, show, arm && show == nil ? $0.shown : nil, arm, sinceArm >= Self.deadAfterMs)
        }
        // 上一次的结果；上次的进程要是被杀了，「正在投到」也还挂着
        if first { remove(CastNote.Id.allCases) } else if covered { remove([.casting]) }
        // 卡片后来才开成；或者被挂起太久，「中断了」已经弹出来了，可现在又接着投
        if late || disarm { remove([.ended]) }
        if let show = show {
            post(show, .casting) { [s] ok in
                if !ok { s.with { if $0.shown == show { $0.shown = nil } } }
            }
        }
        // 被用户划掉、或通知权限关过又打开：补回来，还在就不动它
        if let again = again { post(again, .casting, ifMissing: true) }
        if arm { post(.interrupted, .ended, after: Double(Self.deadAfterMs) / 1000) }
        tip(snap.slowAdvice)
    }

    /// 「网络有点慢」：每次投屏只在该弹的时候弹；答了、换了模式、停了就撤。
    private func tip(_ advice: SlowAdvice?) {
        let (post, gone): (SlowTip?, Bool) = s.with {
            guard let a = advice else {
                defer { $0.tipOn = nil }
                return (nil, $0.tipOn != nil)
            }
            if a.popup > $0.tipPopup {
                $0.tipPopup = a.popup
                $0.tipOn = a.tip
                return (a.tip, false)
            }
            return (nil, false)
        }
        if gone { remove([.tip]) }
        if let post { self.post(.slow(post), .tip) }
    }

    private func over(_ snap: SessionSnapshot) {
        let repeated: Bool = s.with {
            let same = !$0.active && $0.lastEnd == snap.phaseSince
            $0 = State(lastEnd: snap.phaseSince)
            return same
        }
        if repeated || otherCasting() { return }
        remove([.casting, .tip])
        // 同一个编号，直接顶掉排着的「中断了」
        if let note = CastNote.ended(snap) { post(note, .ended) } else { remove([.ended]) }
    }

    /// 投到一半关了开关：清掉一次；再打开时当新的一次重新放。
    private func turnedOff() {
        let wasActive: Bool = s.with {
            defer { $0 = State(lastEnd: $0.lastEnd) }
            return $0.active
        }
        if wasActive { remove(CastNote.Id.allCases) }
    }

    private func post(_ note: CastNote, _ id: CastNote.Id, after: TimeInterval? = nil, ifMissing: Bool = false,
                      _ done: @escaping @Sendable (Bool) -> Void = { _ in }) {
        sending.enter()
        poster.post(note, id, after: after, ifMissing: ifMissing) { [sending] ok in
            done(ok)
            sending.leave()
        }
    }

    private func remove(_ ids: [CastNote.Id]) {
        sending.enter()
        poster.remove(ids) { [sending] in sending.leave() }
    }

    // MARK: 开关和授权（给界面用）

    /// 镜投自己的通知开关，默认开。存在共享组里，App 和直播扩展看到的是同一个；系统给没给权限另看 `permission()`。
    public static var isEnabled: Bool {
        get { switches.object(forKey: enabledKey) as? Bool ?? true }
        set {
            switches.set(newValue, forKey: enabledKey)
            if !newValue { SystemNotePoster().remove(CastNote.Id.allCases) {} }
        }
    }

    private static let enabledKey = "castNotifications"
    /// 共享组名 App 和扩展的 Info.plist 里都有。
    private static var switches: UserDefaults {
        let group = Bundle.main.object(forInfoDictionaryKey: "JingtouAppGroup") as? String ?? ""
        return (group.isEmpty ? nil : UserDefaults(suiteName: group)) ?? .standard
    }

    public static func permission() async -> CastNotificationPermission {
        switch await UNUserNotificationCenter.current().notificationSettings().authorizationStatus {
        case .notDetermined: return .notAsked
        case .denied: return .denied
        default: return .allowed
        }
    }

    /// 只有还没问过时系统才会弹框；返回现在能不能发。
    public static func requestPermission() async -> Bool {
        (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert])) ?? false
    }
}

/// 一条通知的内容。
struct CastNote: Equatable, Sendable {
    enum Id: String, CaseIterable { case casting = "cast.casting", ended = "cast.ended", tip = "cast.tip" }

    var title: String
    var body: String
    /// 长按出哪组动作：切到另一个模式 + 停止。
    var switchTo: CastMode?
    /// 长按出「改用……」和「不用」。
    var tip: SlowTip?

    static let interrupted = CastNote(title: "投屏已结束", body: "投屏中断了，可能是系统把镜投停掉了")

    /// 标题只有一行，系统只从末尾截；按最窄的手机留。
    static let nameWidth = 11

    static func casting(_ s: SessionSnapshot) -> CastNote {
        let low = s.settings.mode == .lowLatency
        var title = "连接断了，正在重连", body = low ? "跟手模式" : "观影模式"
        if s.phase != .reconnecting {
            let tv = s.tv?.shown, short = tv?.fitted(nameWidth)
            title = "正在投到" + (short.map { "「\($0)」" } ?? "电视")
            // 通知没法单独交代旁白念什么：标题截了，正文里就写全
            if let tv, short != tv.full { body += "，电视是「\(tv.full)」" }
        }
        return CastNote(title: title, body: body, switchTo: low ? .quality : .lowLatency)
    }

    static func slow(_ t: SlowTip) -> CastNote { CastNote(title: SlowTip.title, body: t.body, tip: t) }

    /// nil = 用户自己停的，不发。说法在 CastEndText。
    static func ended(_ s: SessionSnapshot) -> CastNote? {
        guard s.phase != .idle else { return nil }
        let code = s.endCode ?? "", body: String
        switch code {
        // 最后一个是用户在系统的录屏标志上点了停止，或者锁了屏，系统给的码一样，分不开；系统停、出错都有自己的原因
        case "stopped", "cancelled", "projection_stopped": return nil
        default:
            body = CastEndText.of(code, tv: quoted(s.tv))?.note ?? (s.phase == .denied ? "电视拒绝了连接" : CastEndText.unknown.note)
        }
        return CastNote(title: "投屏已结束", body: body)
    }

    private static func quoted(_ tv: TvRecord?) -> String { tv.map { "「\($0.showName)」" } ?? "" }
}

/// 先叫的先办完。
protocol NotePoster: Sendable {
    /// 同一个编号的旧通知会被顶掉。
    /// - Parameters:
    ///   - after: 几秒后才出来，nil 是马上
    ///   - ifMissing: 这个编号的还在通知中心里就不发
    func post(_ note: CastNote, _ id: CastNote.Id, after: TimeInterval?, ifMissing: Bool, done: @escaping @Sendable (Bool) -> Void)
    /// 已经出来的和排着的都去掉，真的没了才回话。
    func remove(_ ids: [CastNote.Id], done: @escaping @Sendable () -> Void)
}

private struct SystemNotePoster: NotePoster {
    /// 系统的撤和发走不同的线程，一件办完再办下一件，免得撤的把后发的也撤掉。
    private static let queue = DispatchQueue(label: "镜投-系统通知")

    /// 系统一直不回话时不能把后面的都堵死。
    private func oneByOne(_ work: @escaping @Sendable (@escaping @Sendable () -> Void) -> Void) {
        Self.queue.async {
            let finished = DispatchSemaphore(value: 0)
            work { finished.signal() }
            _ = finished.wait(timeout: .now() + 2)
        }
    }

    func post(_ note: CastNote, _ id: CastNote.Id, after: TimeInterval?, ifMissing: Bool, done: @escaping @Sendable (Bool) -> Void) {
        oneByOne { next in
            let add: @Sendable () -> Void = {
                UNUserNotificationCenter.current().add(Self.request(note, id, after: after)) {
                    done($0 == nil)
                    next()
                }
            }
            guard ifMissing else { return add() }
            UNUserNotificationCenter.current().getDeliveredNotifications { shown in
                guard shown.contains(where: { $0.request.identifier == id.rawValue }) else { return add() }
                done(true)
                next()
            }
        }
    }

    private static func request(_ note: CastNote, _ id: CastNote.Id, after: TimeInterval?) -> UNNotificationRequest {
        let c = UNMutableNotificationContent()
        c.title = note.title
        c.body = note.body
        c.threadIdentifier = "cast"
        // 都不出声；投屏中那条只进通知中心，不亮屏
        c.interruptionLevel = id == .casting ? .passive : .active
        if let m = note.switchTo { c.categoryIdentifier = CastNotificationCenter.category(m) }
        if let t = note.tip { c.categoryIdentifier = CastNotificationCenter.category(t) }
        let trigger = after.map { UNTimeIntervalNotificationTrigger(timeInterval: $0, repeats: false) }
        return UNNotificationRequest(identifier: id.rawValue, content: c, trigger: trigger)
    }

    func remove(_ ids: [CastNote.Id], done: @escaping @Sendable () -> Void) {
        oneByOne { next in
            Self.removeAndCheck(ids.map(\.rawValue), tries: 10) {
                done()
                next()
            }
        }
    }

    /// 撤的接口没有回调，进程可能马上就被收走，所以撤完查一遍，还在就再撤。
    private static func removeAndCheck(_ ids: [String], tries: Int, _ done: @escaping @Sendable () -> Void) {
        let c = UNUserNotificationCenter.current()
        c.removePendingNotificationRequests(withIdentifiers: ids)
        c.removeDeliveredNotifications(withIdentifiers: ids)
        c.getPendingNotificationRequests { pending in
            let waiting = pending.contains { ids.contains($0.identifier) }
            UNUserNotificationCenter.current().getDeliveredNotifications { shown in
                guard waiting || shown.contains(where: { ids.contains($0.request.identifier) }), tries > 1 else { return done() }
                DispatchQueue.global().asyncAfter(deadline: .now() + 0.03) { removeAndCheck(ids, tries: tries - 1, done) }
            }
        }
    }
}

/// App 这边：登记长按动作，收点击，App 开在前台时不弹。
@MainActor
public final class CastNotificationCenter: NSObject, UNUserNotificationCenterDelegate {
    public static let shared = CastNotificationCenter()

    private var perform: (@MainActor (CastNotificationAction) -> Void)?

    /// 要在 App 启动完成之前（didFinishLaunching 里）调：点动作会在后台拉起 App，那时界面可能还没建。
    public func install(perform: @escaping @MainActor (CastNotificationAction) -> Void) {
        self.perform = perform
        let center = UNUserNotificationCenter.current()
        center.delegate = self
        center.setNotificationCategories(Set([CastMode.lowLatency, .quality].map { m in
            UNNotificationCategory(identifier: Self.category(m), actions: [
                UNNotificationAction(identifier: Self.actionId(.setMode(m)), title: m == .quality ? "切到观影" : "切到跟手"),
                UNNotificationAction(identifier: Self.actionId(.stop), title: "停止投屏", options: .destructive),
            ], intentIdentifiers: [])
        } + [SlowTip.quality, .res720].map { t in
            UNNotificationCategory(identifier: Self.category(t), actions: [
                UNNotificationAction(identifier: Self.actionId(.answerSlow(t, accept: true)), title: t.accept),
                UNNotificationAction(identifier: Self.actionId(.answerSlow(t, accept: false)), title: SlowTip.refuse),
            ], intentIdentifiers: [])
        }))
        #if canImport(UIKit)
        NotificationCenter.default.addObserver(self, selector: #selector(opened), name: UIApplication.didBecomeActiveNotification, object: nil)
        #endif
    }

    /// 打开 App 就能看到结果，那条不用留了。扩展被杀时没人清「正在投到」，也在这里清：
    /// 投着的时候一定排着一条「中断了」，没有就是早停了。
    @objc private func opened() {
        #if DEBUG
        Self.logLeftovers { DispatchQueue.main.async { Self.clearOnOpen() } }
        #else
        Self.clearOnOpen()
        #endif
    }

    #if DEBUG
    /// 调试版：打开时、清理之前，先记下还留着哪些。系统只给本 App 自己的，只记编号。
    private nonisolated static func logLeftovers(_ done: @escaping @Sendable () -> Void) {
        UNUserNotificationCenter.current().getDeliveredNotifications { shown in
            let left = shown.map(\.request.identifier).sorted()
            UNUserNotificationCenter.current().getPendingNotificationRequests { waiting in
                let queued = waiting.map(\.identifier).sorted()
                Logger(subsystem: "com.jinyule.mirror.ios", category: "notes")
                    .notice("打开时留着的通知：已送达 \(left, privacy: .public)，排着 \(queued, privacy: .public)")
                done()
            }
        }
    }
    #endif

    private nonisolated static func clearOnOpen() {
        let center = UNUserNotificationCenter.current()
        center.removeDeliveredNotifications(withIdentifiers: [CastNote.Id.ended.rawValue])
        center.getPendingNotificationRequests { all in
            guard !all.contains(where: { $0.identifier == CastNote.Id.ended.rawValue }) else { return }
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [CastNote.Id.casting, .tip].map(\.rawValue))
        }
    }

    // MARK: 名字

    nonisolated static func category(_ switchTo: CastMode) -> String { "cast.to." + switchTo.rawValue }

    nonisolated static func category(_ t: SlowTip) -> String { "cast.slow." + t.rawValue }

    nonisolated static func actionId(_ a: CastNotificationAction) -> String {
        switch a {
        case .stop: return "cast.stop"
        case .setMode(let m): return "cast.mode." + m.rawValue
        case let .answerSlow(t, accept): return "cast.slow.\(t.rawValue).\(accept ? "yes" : "no")"
        }
    }

    nonisolated static func action(_ id: String) -> CastNotificationAction? {
        ([.stop, .setMode(.lowLatency), .setMode(.quality)]
            + [SlowTip.quality, .res720].flatMap { [.answerSlow($0, accept: true), .answerSlow($0, accept: false)] })
            .first { actionId($0) == id }
    }

    // MARK: 系统回调

    nonisolated public func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent n: UNNotification,
                                                   withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
        // App 在前台：结束的原因、网络慢的提醒页面上就有；投屏中能用到的静静放进通知中心，切出去以后能用
        done(n.request.identifier == CastNote.Id.ended.rawValue ? [] : .list)
    }

    nonisolated public func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                                   withCompletionHandler done: @escaping () -> Void) {
        let action = Self.action(response.actionIdentifier)
        DispatchQueue.main.async {
            MainActor.assumeIsolated {
                if let a = action { self.perform?(a) }
            }
            done()
        }
    }
}

extension CastLink {
    /// 会话在直播扩展里时执行通知上的动作。扩展已经不在了就什么都不做，免得指令留给下一次投屏。
    public func perform(_ action: CastNotificationAction, store: TvStore) {
        guard let snap = readSnapshot(), snap.phase.isActive else { return }
        do {
            switch action {
            case .stop: try send(.stop)
            case .setMode(let m):
                var saved = store.settings
                saved.mode = m
                store.settings = saved
                // 以正在用的为底，只改模式
                var using = snap.settings
                using.mode = m
                try send(.settings(using))
            case let .answerSlow(t, accept): try send(.answerSlow(t, accept: accept))
            }
        } catch { Log.warn("通知上的动作没发给直播扩展：\(error)") }
    }
}
