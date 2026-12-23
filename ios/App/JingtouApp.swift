import SwiftUI

@main
struct JingtouApp: App {
    @UIApplicationDelegateAdaptor(JingtouAppDelegate.self) private var delegate
    @StateObject private var cast = CastController()

    var body: some Scene {
        WindowGroup {
            #if DEBUG
            // 演示画面：启动参数 -demo <场景名>，只在调试版里有
            if let scene = DemoRoot.requested {
                DemoRoot(name: scene)
            } else {
                RootView(cast: cast, startMethod: cast.way.startMethod)
            }
            #else
            RootView(cast: cast, startMethod: cast.way.startMethod)
            #endif
        }
    }
}
