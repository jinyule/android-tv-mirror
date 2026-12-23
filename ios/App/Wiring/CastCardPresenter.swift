import ActivityKit
import Foundation
import MirrorKit
import os

/// 把实时卡片放到系统里。
@available(iOS 17, *)
@MainActor
final class CastCardPresenter: CastCardBoard {
    private static let log = Logger(subsystem: "com.jinyule.mirror.ios", category: "card")
    private var card: Activity<CastActivity>?
    /// 系统的更新和收掉都要等，排成一队，免得先来的后到。
    private var tail: Task<Void, Never>?

    var isShowing: Bool {
        guard let card, ActivityAuthorizationInfo().areActivitiesEnabled else { return false }
        return card.activityState == .active || card.activityState == .stale
    }

    func open(_ state: CastCardState, staleAt: Date) -> Bool {
        guard ActivityAuthorizationInfo().areActivitiesEnabled else { return false }
        do {
            card = try Activity.request(attributes: CastActivity(), content: .init(state: state, staleDate: staleAt))
            return true
        } catch {
            Self.log.notice("实时卡片没开成，用通知：\(String(describing: error), privacy: .public)")
            return false
        }
    }

    func update(_ state: CastCardState, staleAt: Date) {
        guard let card else { return }
        enqueue { await card.update(.init(state: state, staleDate: staleAt)) }
    }

    func close() {
        card = nil
        // 先记下有哪几张：排队时可能已经开了下一次投屏的
        let old = Activity<CastActivity>.activities
        enqueue { for a in old { await a.end(nil, dismissalPolicy: .immediate) } }
    }

    /// 镜投马上要退出：等系统收掉再返回。
    nonisolated static func closeNow() {
        let done = DispatchSemaphore(value: 0)
        Task.detached {
            for a in Activity<CastActivity>.activities { await a.end(nil, dismissalPolicy: .immediate) }
            done.signal()
        }
        _ = done.wait(timeout: .now() + 1)
    }

    private func enqueue(_ work: @escaping () async -> Void) {
        let before = tail
        tail = Task {
            await before?.value
            await work()
        }
    }
}
