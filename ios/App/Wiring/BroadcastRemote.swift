import Foundation
import MirrorKit
import UIKit

/// 会话在直播扩展里：这里把要投哪台写好，之后只看扩展写回来的快照、发指令。
@MainActor
final class BroadcastRemote: CastRunner {
    var onSnapshot: ((SessionSnapshot) -> Void)?
    private let link: CastLink?
    private var watch: CastLink.Observation?
    private var timer: Timer?
    private var foreground: NSObjectProtocol?

    init(link: CastLink?) { self.link = link }

    /// App 刚起来：接上可能还在跑的投屏。
    func resume() {
        watch = link?.observe(.snapshot) { [weak self] in
            MainActor.assumeIsolated { self?.refresh() }
        }
        foreground = NotificationCenter.default.addObserver(
            forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated { self?.refresh() }
        }
        refresh()
    }

    private func refresh() {
        guard let s = link?.readSnapshot() else { return }
        onSnapshot?(s)
        switch s.phase {
        case .connecting, .waitingConfirm, .streaming, .reconnecting: poll(true)
        case .idle, .denied, .ended:
            poll(false)
            // 已经交给界面了；留着的话下次打开 App 又会冒出来
            link?.clearSnapshot()
        }
    }

    /// 扩展被系统杀掉时不会有通知，要自己隔一会儿看一眼。
    private func poll(_ on: Bool) {
        if !on {
            timer?.invalidate()
            timer = nil
        } else if timer == nil {
            timer = Timer.scheduledTimer(withTimeInterval: 2, repeats: true) { [weak self] _ in
                MainActor.assumeIsolated { self?.refresh() }
            }
        }
    }

    /// 选中的电视或设置变了就重写请求；nil 是没有选中的电视。
    func prepare(tv: TvRecord?, settings: CastSettings) {
        guard var tv else {
            link?.clearRequest()
            return
        }
        // 在不在线、什么时候用过随时在变，和投到哪台无关
        tv.online = nil
        tv.lastUsed = nil
        if let old = link?.readRequest(), old.tv == tv, old.settings == settings { return }
        try? link?.writeRequest(CastRequest(tv: tv, settings: settings))
    }

    func start(tv: TvRecord, settings: CastSettings, scope: CaptureScope) {
        link?.clearSnapshot()
        try? link?.writeRequest(CastRequest(tv: tv, settings: settings))
    }

    func stop() { try? link?.send(.stop) }
    func update(settings: CastSettings) { try? link?.send(.settings(settings)) }
    func switchTv(to tv: TvRecord) { try? link?.send(.switchTv(tv)) }
    func answerSlow(_ tip: SlowTip, accept: Bool) { try? link?.send(.answerSlow(tip, accept: accept)) }
}
