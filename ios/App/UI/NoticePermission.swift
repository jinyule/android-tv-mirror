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

    func check() async {
        if !fixed { state = await CastNotifier.permission() }
    }

    /// 只在从没问过时弹一次系统的框，答什么都接着往下走。
    func askOnce() async {
        guard !fixed else { return }
        await check()
        guard state == .notAsked else { return }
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

struct NoticeRow: View {
    @EnvironmentObject private var notices: NoticePermission

    var body: some View {
        if notices.state == .denied {
            Button { SystemSettings.openNotices() } label: {
                RowBody(icon: "bell.slash", title: "投屏通知没有打开", subtitle: Text("投屏断了没法告诉你，也不能从通知里停止。不影响投屏")) {
                    Text("去打开").jt(14, .semibold).foregroundColor(Palette.amberText)
                }
                .card()
            }
            .buttonStyle(PressScale())
        } else {
            Toggle(isOn: Binding(get: { notices.on && notices.state == .allowed }, set: { notices.set($0) })) {
                RowBody(icon: "bell", title: "投屏通知", subtitle: Text("投屏断了告诉你；长按通知，能停止投屏、换模式")) { EmptyView() }
                    .padding(.leading, -14).padding(.trailing, -14)
            }
            .tint(Palette.amber)
            .padding(.horizontal, 14)
            .card()
        }
    }
}
