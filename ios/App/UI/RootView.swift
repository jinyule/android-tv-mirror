import MirrorKit
import SwiftUI

/// 界面的入口：`RootView(cast: 真的控制器)`。
/// iPad 也要走直播扩展时传 `startMethod: .broadcastButton`。
struct RootView: View {
    @StateObject private var model: AppModel
    @StateObject private var permission: LocalNetworkPermission
    @StateObject private var notices = NoticePermission()
    @ObservedObject private var inbox = LaunchInbox.shared
    @Environment(\.scenePhase) private var scenePhase

    @MainActor
    init<C: CastControlling>(cast: C, startMethod: StartMethod = .system) {
        _model = StateObject(wrappedValue: AppModel(cast, startMethod: startMethod))
        _permission = StateObject(wrappedValue: LocalNetworkPermission())
    }

    @MainActor
    init(model: AppModel, permission: LocalNetworkPermission) {
        _model = StateObject(wrappedValue: model)
        _permission = StateObject(wrappedValue: permission)
    }

    var body: some View {
        ZStack {
            if model.showWelcome {
                WelcomeView().transition(.opacity)
            } else {
                HomeView().transition(.opacity)
            }
        }
        .animation(.easeOut(duration: 0.25), value: model.showWelcome)
        .environmentObject(model)
        .environmentObject(permission)
        .environmentObject(notices)
        .task { await notices.check() }
        .onAppear {
            model.appeared()
            if !model.showWelcome { permission.check() }
            handleLaunch()
        }
        .onChange(of: scenePhase) { phase in
            guard phase == .active else { return }
            Task { await notices.check() }
            model.appeared()
            if !model.showWelcome { permission.check() }
        }
        .onChange(of: model.showWelcome) { if !$0 { permission.check() } }
        .onChange(of: inbox.request) { _ in handleLaunch() }
        .onReceive(model.objectWillChange) { _ in
            DispatchQueue.main.async { QuickActions.sync(model.tvs) }
        }
        .onOpenURL { model.open(url: $0) }
    }

    private func handleLaunch() {
        guard let r = inbox.request else { return }
        inbox.request = nil
        model.launch(tvId: r.tvId)
    }
}

/// 面板和扫码页统一从这里出。系统同一时间只肯出一层，手快连着点时后一层会丢，
/// 所以等上一层确实收起来了，再出下一层。
struct SheetHost: ViewModifier {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var permission: LocalNetworkPermission
    @EnvironmentObject private var notices: NoticePermission
    @State private var sheetUp = false
    @State private var scanUp = false

    func body(content: Content) -> some View {
        content
            .sheet(item: Binding(get: { model.sheet == .scan || scanUp ? nil : model.sheet },
                                 set: { if $0 == nil, model.sheet != .scan, !scanUp { model.sheet = nil } }),
                   onDismiss: { sheetUp = false }) { sheet in
                panel(sheet).environmentObject(model).environmentObject(permission).environmentObject(notices).onAppear { sheetUp = true }
            }
            .fullScreenCover(isPresented: Binding(get: { model.sheet == .scan && !sheetUp },
                                                  set: { if !$0, model.sheet == .scan { model.sheet = nil } }),
                             onDismiss: { scanUp = false }) {
                ScanView().environmentObject(model).onAppear { scanUp = true }
            }
    }

    @ViewBuilder private func panel(_ sheet: Sheet) -> some View {
        switch sheet {
        case .startGuide: StartGuidePanel()
        case .picture: PicturePanel()
        case .manual: ManualPanel()
        case .findTv: FindTvPanel()
        case .help: HelpPanel()
        case .settings: SettingsPanel()
        case .about: AboutPanel()
        case .rename(let id):
            if let tv = model.tvs.first(where: { $0.id == id }) { RenamePanel(tv: tv) }
        case .scan: EmptyView()
        }
    }
}
