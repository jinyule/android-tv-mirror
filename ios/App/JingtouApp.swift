import MirrorKit
import SwiftUI

@main
struct JingtouApp: App {
    @UIApplicationDelegateAdaptor(JingtouAppDelegate.self) private var delegate
    @StateObject private var cast = CastController.shared

    init() {
        // 要赶在系统启动完成之前装：点通知上的动作会在后台拉起 App，那时界面可能还没建
        CastNotificationCenter.shared.install { CastController.shared.perform($0) }
        // 控制中心和实时卡片上的按钮也一样：没在运行时会为它在后台拉起
        CastControlHooks.start = { LaunchInbox.shared.request = .init(tvId: CastController.shared.chosenTvId) }
        CastControlHooks.stop = { await CastController.shared.stopAndWait() }
        CastControlHooks.setMode = { CastController.shared.perform(.setMode($0)) }
    }

    var body: some Scene {
        WindowGroup {
            #if DEBUG
            // 演示画面：启动参数 -demo <场景名>，只在调试版里有
            if let scene = DemoRoot.requested {
                DemoRoot(name: scene)
            } else {
                root
            }
            #else
            root
            #endif
        }
    }

    private var root: some View {
        RootView(cast: cast, startMethod: cast.way.startMethod)
            .onAppear { if CastController.keepAwake { UIApplication.shared.isIdleTimerDisabled = true } }
    }
}
