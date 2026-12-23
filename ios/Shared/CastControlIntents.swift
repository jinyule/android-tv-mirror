import AppIntents
import MirrorKit

// 控制中心按钮和实时卡片上的按钮按下去做的事。主 App 和小组件扩展都编译这一份：
// 按钮在扩展里画，动作由系统放到主 App 的进程里跑，会话和共享文件都由 App 管。

/// 主 App 启动时接上；扩展里永远是空的。
@MainActor
enum CastControlHooks {
    static var start: () -> Void = {}
    /// 停下来、共享文件也写好了才返回：系统等它返回就来重新问按钮的状态。
    static var stop: () async -> Void = {}
    static var setMode: (CastMode) -> Void = { _ in }
}

/// 按钮的开和关只能配同一个动作，所以要 iOS 26：那之前没有「先在后台跑、要用时再打开 App」的办法。
/// LiveActivityIntent 让系统在主 App 的进程里跑它。
@available(iOS 26, *)
struct ToggleCastIntent: SetValueIntent, LiveActivityIntent {
    static let title: LocalizedStringResource = "投屏开关"
    static let isDiscoverable = false

    /// 按完要变成的样子，由系统填。
    @Parameter(title: "正在投屏") var value: Bool

    /// 平时在后台跑，要开始时再转到前台。
    static var supportedModes: IntentModes { [.background, .foreground(.dynamic)] }

    @MainActor
    func perform() async throws -> some IntentResult {
        // 系统的共享框只能在镜投开着时弹，所以开始要先打开镜投；停不用
        if value {
            try await continueInForeground(alwaysConfirm: false)
            CastControlHooks.start()
            return .result()
        }
        await CastControlHooks.stop()
        return .result()
    }
}
