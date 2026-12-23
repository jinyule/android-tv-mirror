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
        .tint(Brand.accent)
        .task { await notices.check() }
        .onAppear {
            model.beforeStart = { [notices] in await notices.askOnce() }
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

/// 面板、扫码页、确认框统一从这里出。系统同一时间只肯出一层，手快连着点时后一层会丢，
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
                panel(sheet).environmentObject(model).environmentObject(permission).environmentObject(notices)
                    .tint(Brand.accent).onAppear { sheetUp = true }
            }
            .fullScreenCover(isPresented: Binding(get: { model.sheet == .scan && !sheetUp },
                                                  set: { if !$0, model.sheet == .scan { model.sheet = nil } }),
                             onDismiss: { scanUp = false }) {
                ScanView().environmentObject(model).onAppear { scanUp = true }
            }
            // 面板没收完时弹不出来，还会一直占着不再弹，所以也等它收完
            .alert(item: Binding(get: { model.sheet == nil && !sheetUp && !scanUp ? model.ask : nil },
                                 set: { if $0 == nil, model.sheet == nil, !sheetUp, !scanUp { model.ask = nil } }), content: alert)
    }

    private func alert(_ ask: Ask) -> Alert {
        switch ask {
        case .switchTv(let tv):
            let s = model.snap
            let now = s.tv.map(q) ?? "电视"
            let title: String, body: String, go: String
            if let z = s.switchingTo {
                (title, body, go) = ("改为切换到\(q(tv))？", "正在切换到\(q(z))，确认后放弃它，改连\(q(tv))；\(now)上的画面会继续。", "切换")
            } else if s.phase == .connecting || s.phase == .waitingConfirm {
                (title, body, go) = ("改为投到\(q(tv))？", "正在连接\(now)，还没有画面。改投后不再连\(now)。", "改投")
            } else {
                (title, body, go) = ("切换到\(q(tv))？", "正在投屏到\(now)。\(q(tv))接上之前，\(now)上的画面会继续；接上后\(now)立即断开。", "切换")
            }
            return Alert(title: Text(title), message: Text(body), primaryButton: .default(Text(go)) { model.confirmSwitch(tv) },
                         secondaryButton: .cancel(Text("取消")))
        case .localNetwork:
            return Alert(title: Text("先允许镜投找家里的电视"),
                         message: Text("没有「本地网络」这一项，镜投连不上电视。点「去打开」，把「本地网络」打开，再回来点开始。"),
                         primaryButton: .default(Text("去打开")) { SystemSettings.open() }, secondaryButton: .cancel(Text("先不投")))
        case .delete(let ids):
            let gone = model.tvs.filter { ids.contains($0.id) }
            let title: String
            switch gone.count {
            case 0, 1: title = "删除\(gone.first.map(q) ?? "")？"
            case 2: title = "删除\(q(gone[0]))和\(q(gone[1]))？"
            default: title = "删除\(q(gone[0]))\(q(gone[1]))等 \(gone.count) 台电视？"
            }
            return Alert(title: Text(title), message: Text("起的名字会一起删掉。以后要投，重新搜索或扫码就行，电视上可能要再确认一次。"),
                         primaryButton: .destructive(Text("删除")) { withAnimation { model.remove(ids) } },
                         secondaryButton: .cancel(Text("取消")))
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
        case .tvInfo(let id):
            if let tv = model.tvs.first(where: { $0.id == id }) { TvInfoPanel(tv: tv) }
        case .scan: EmptyView()
        }
    }
}
