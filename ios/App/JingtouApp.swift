import SwiftUI

@main
struct JingtouApp: App {
    var body: some Scene {
        WindowGroup {
            PlaceholderView()
        }
    }
}

/// 界面合进来之前的占位，只用来确认工程能启动。
private struct PlaceholderView: View {
    var body: some View {
        Text("镜投")
            .font(.largeTitle)
    }
}
