import MirrorKit
import SwiftUI
import UIKit

/// 镜投能不能发通知：系统允许没有，加上设置里自己的开关。不允许也照样能投。
@MainActor
final class NoticePermission: ObservableObject {
    @Published private(set) var state: CastNotificationPermission = .notAsked
    @Published private(set) var on: Bool
    private let fixed: Bool

    init(fixed: CastNotificationPermission? = nil) {
        self.fixed = fixed != nil
        on = fixed != nil || CastNotifier.isEnabled
        if let fixed { state = fixed }
    }

    /// 还没问过，镜投自己的开关也开着：开始投屏前该问一次。
    var shouldAsk: Bool { on && state == .notAsked }

    func check() async {
        if !fixed { state = await CastNotifier.permission() }
    }

    /// 只在从没问过时弹一次系统的框，答什么都接着往下走。
    func askOnce() async {
        guard !fixed else { return }
        await check()
        guard shouldAsk else { return }
        _ = await CastNotifier.requestPermission()
        await check()
    }

    func set(_ value: Bool) {
        on = value
        guard !fixed else { return }
        CastNotifier.isEnabled = value
        if value { Task { await askOnce() } }
    }
}

struct NoticeSection: View {
    @EnvironmentObject private var notices: NoticePermission
    @EnvironmentObject private var model: AppModel

    var body: some View {
        Section {
            if notices.state == .denied {
                Button { SystemSettings.openNotices() } label: {
                    ValueRow(icon: "bell.slash", title: "投屏通知没有打开", value: "去打开")
                }
                .accessibilityIdentifier(ID.notices)
            } else {
                Toggle(isOn: Binding(get: { notices.on && notices.state == .allowed }, set: { notices.set($0) })) {
                    RowLabel(icon: "bell.badge", title: "投屏通知")
                }
                .tint(Brand.amber).accessibilityIdentifier(ID.notices)
            }
        } footer: {
            if model.castsWithCard {
                Text(notices.state == .denied ? "投屏断了没法告诉你。不影响投屏。" : "投屏时在通知中心放一张卡片，能停止投屏、换模式；投屏断了也告诉你。")
            } else {
                Text(notices.state == .denied ? "投屏断了没法告诉你，也不能从通知里停止。不影响投屏。" : "投屏断了告诉你；长按通知，能停止投屏、换模式。")
            }
        }
    }
}
