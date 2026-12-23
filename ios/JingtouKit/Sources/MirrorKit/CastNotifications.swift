import Foundation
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
}

/// 会话每报一次快照就 `update` 一次，要不要发、要不要清由它判断。没授权时系统不收，不影响投屏。
public final class CastNotifier: Sendable {
    /// 会话跑在哪个进程。
    public enum Host: Sendable { case app, broadcastExtension }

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
    }

    private let host: Host
    private let poster: NotePoster
    private let now: @Sendable () -> Int64
    private let enabled: @Sendable () -> Bool
    private let s = Locked(State())
    private let sending = DispatchGroup()

    public convenience init(_ host: Host) { self.init(host, poster: SystemNotePoster(), enabled: { Self.isEnabled }) }

    init(_ host: Host, poster: NotePoster, enabled: @escaping @Sendable () -> Bool, now: @escaping @Sendable () -> Int64 = { Proto.nowMs() }) {
        self.host = host
        self.poster = poster
        self.now = now
        self.enabled = enabled
    }

    /// 任意线程，不阻塞。
    public func update(_ snapshot: SessionSnapshot) {
        guard enabled() else { return turnedOff() }
        switch snapshot.phase {
        case .connecting, .waitingConfirm, .streaming, .reconnecting: running(snapshot)
        case .idle, .denied, .ended: over(snapshot)
        }
    }

    /// 扩展进程要退出前叫一次，等发出去的都交到系统手里。
    public func flush(timeout: TimeInterval = 0.5) { _ = sending.wait(timeout: .now() + timeout) }

    private func running(_ snap: SessionSnapshot) {
        let t = now()
        let (first, show, arm): (Bool, CastNote?, Bool) = s.with {
            let first = !$0.active
            if first { $0 = State(active: true, lastEnd: $0.lastEnd) }
            var show: CastNote?
            // 断线重连时留着原来那条，不打扰
            if snap.phase == .streaming {
                let note = CastNote.casting(snap)
                // 内容变了马上换；没发出去的隔一阵再试
                if note != $0.shown, $0.shown != nil || t - ($0.triedMs ?? .min / 2) >= Self.renewMs {
                    $0.shown = note
                    $0.triedMs = t
                    show = note
                }
            }
            let arm = t - ($0.armedMs ?? .min / 2) >= Self.renewMs
            if arm { $0.armedMs = t }
            return (first, show, arm)
        }
        if first { poster.remove([.ended]) }
        if let show = show {
            post(show, .casting) { [s] ok in
                if !ok { s.with { if $0.shown == show { $0.shown = nil } } }
            }
        }
        if arm { post(.interrupted, .ended, after: Double(Self.deadAfterMs) / 1000) }
    }

    private func over(_ snap: SessionSnapshot) {
        let repeated: Bool = s.with {
            let same = !$0.active && $0.lastEnd == snap.phaseSince
            $0 = State(lastEnd: snap.phaseSince)
            return same
        }
        if repeated { return }
        poster.remove([.casting])
        // 同一个编号，直接顶掉排着的「中断了」
        if let note = CastNote.ended(snap, host: host) { post(note, .ended) } else { poster.remove([.ended]) }
    }

    /// 投到一半关了开关：清掉一次；再打开时当新的一次重新放。
    private func turnedOff() {
        let wasActive: Bool = s.with {
            defer { $0 = State(lastEnd: $0.lastEnd) }
            return $0.active
        }
        if wasActive { poster.remove(CastNote.Id.allCases) }
    }

    private func post(_ note: CastNote, _ id: CastNote.Id, after: TimeInterval? = nil, _ done: @escaping @Sendable (Bool) -> Void = { _ in }) {
        sending.enter()
        poster.post(note, id, after: after) { [sending] ok in
            done(ok)
            sending.leave()
        }
    }

    // MARK: 开关和授权（给界面用）

    /// 镜投自己的通知开关，默认开。存在共享组里，App 和直播扩展看到的是同一个；系统给没给权限另看 `permission()`。
    public static var isEnabled: Bool {
        get { switches.object(forKey: enabledKey) as? Bool ?? true }
        set {
            switches.set(newValue, forKey: enabledKey)
            if !newValue { SystemNotePoster().remove(CastNote.Id.allCases) }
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
    enum Id: String, CaseIterable { case casting = "cast.casting", ended = "cast.ended" }

    var title: String
    var body: String
    /// 长按出哪组动作：切到另一个模式 + 停止。
    var switchTo: CastMode?

    static let interrupted = CastNote(title: "投屏已结束", body: "投屏中断了，可能是系统把镜投停掉了")

    static func casting(_ s: SessionSnapshot) -> CastNote {
        let low = s.settings.mode == .lowLatency
        return CastNote(title: "正在投到\(s.tv == nil ? "电视" : quoted(s.tv))", body: low ? "跟手模式" : "观影模式", switchTo: low ? .quality : .lowLatency)
    }

    /// nil = 用户自己停的，不发。说法和安卓端的结果通知、首页的结果卡一致。
    static func ended(_ s: SessionSnapshot, host: CastNotifier.Host) -> CastNote? {
        guard s.phase != .idle else { return nil }
        let body: String
        switch s.endCode ?? "" {
        case "stopped", "cancelled": return nil
        // 直播扩展里，这是用户在系统的录屏标志上点了停止；锁屏、出错都有自己的原因
        case "projection_stopped" where host == .broadcastExtension: return nil
        case "projection_stopped": body = "屏幕共享被停止了"
        case "screen_off": body = "锁屏后，系统停止了投屏"
        case "encoder_error": body = "画面处理出错，投屏已停止"
        case "user": body = "电视\(quoted(s.tv))结束了投屏"
        case "tv_exit": body = "电视\(quoted(s.tv))离开了投屏画面"
        case "replaced": body = "已被另一台设备接管投屏"
        case "reconnect_failed": body = "断线后 30 秒没能重连"
        case "denied_busy": body = "电视拒绝了这次投屏"
        case "denied_idle": body = "电视那边离开了投屏"
        case "first_visit": body = "电视上没有同意这次投屏"
        case "version": body = "电视上的镜投和这边对不上"
        case "media_stuck": body = "电视自带的播放功能卡住了，现在投不了"
        case "timeout_first_visit": body = "等了 2 分钟，电视上没人按「确认」"
        case "timeout_need_confirm": body = "等了 2 分钟，电视上没人确认"
        case "timeout_first_scan": body = "现在只能扫码投屏"
        case "timeout_first_busy", "timeout_busy": body = "等了 2 分钟，电视一直很忙"
        case "timeout_refused": body = "等了 2 分钟，接收端还没启动"
        case "timeout_handshake": body = "等了 2 分钟，电视一直没有正常应答"
        case let c where c.hasPrefix("timeout_"): body = "等了 2 分钟仍连不上电视"
        default: body = s.phase == .denied ? "电视拒绝了连接" : "电视端已结束投屏"
        }
        return CastNote(title: "投屏已结束", body: body)
    }

    private static func quoted(_ tv: TvRecord?) -> String { tv.map { "「\($0.customName ?? $0.name)」" } ?? "" }
}

protocol NotePoster: Sendable {
    /// 同一个编号的旧通知会被顶掉。`after` 是几秒后才出来，nil 是马上。
    func post(_ note: CastNote, _ id: CastNote.Id, after: TimeInterval?, done: @escaping @Sendable (Bool) -> Void)
    /// 已经出来的和排着的都去掉。
    func remove(_ ids: [CastNote.Id])
}

private struct SystemNotePoster: NotePoster {
    func post(_ note: CastNote, _ id: CastNote.Id, after: TimeInterval?, done: @escaping @Sendable (Bool) -> Void) {
        let c = UNMutableNotificationContent()
        c.title = note.title
        c.body = note.body
        c.threadIdentifier = "cast"
        // 都不出声；投屏中那条只进通知中心，不亮屏
        c.interruptionLevel = id == .casting ? .passive : .active
        if let m = note.switchTo { c.categoryIdentifier = CastNotificationCenter.category(m) }
        let trigger = after.map { UNTimeIntervalNotificationTrigger(timeInterval: $0, repeats: false) }
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: id.rawValue, content: c, trigger: trigger)) { done($0 == nil) }
    }

    func remove(_ ids: [CastNote.Id]) {
        let c = UNUserNotificationCenter.current(), names = ids.map(\.rawValue)
        c.removePendingNotificationRequests(withIdentifiers: names)
        c.removeDeliveredNotifications(withIdentifiers: names)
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
        }))
        #if canImport(UIKit)
        NotificationCenter.default.addObserver(self, selector: #selector(opened), name: UIApplication.didBecomeActiveNotification, object: nil)
        #endif
    }

    /// 打开 App 就能看到结果，那条不用留了。扩展被杀时没人清「正在投到」，也在这里清：
    /// 投着的时候一定排着一条「中断了」，没有就是早停了。
    @objc private func opened() {
        let center = UNUserNotificationCenter.current()
        center.removeDeliveredNotifications(withIdentifiers: [CastNote.Id.ended.rawValue])
        center.getPendingNotificationRequests { all in
            guard !all.contains(where: { $0.identifier == CastNote.Id.ended.rawValue }) else { return }
            UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: [CastNote.Id.casting.rawValue])
        }
    }

    // MARK: 名字

    nonisolated static func category(_ switchTo: CastMode) -> String { "cast.to." + switchTo.rawValue }

    nonisolated static func actionId(_ a: CastNotificationAction) -> String {
        switch a {
        case .stop: return "cast.stop"
        case .setMode(let m): return "cast.mode." + m.rawValue
        }
    }

    nonisolated static func action(_ id: String) -> CastNotificationAction? {
        [.stop, .setMode(.lowLatency), .setMode(.quality)].first { actionId($0) == id }
    }

    // MARK: 系统回调

    nonisolated public func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent n: UNNotification,
                                                   withCompletionHandler done: @escaping (UNNotificationPresentationOptions) -> Void) {
        // App 在前台：结束的原因首页上就有；投屏中那条静静放进通知中心，切出去以后能用
        done(n.request.identifier == CastNote.Id.casting.rawValue ? .list : [])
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
        guard let snap = readSnapshot() else { return }
        switch snap.phase {
        case .idle, .denied, .ended: return
        case .connecting, .waitingConfirm, .streaming, .reconnecting: break
        }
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
            }
        } catch { Log.warn("通知上的动作没发给直播扩展：\(error)") }
    }
}
