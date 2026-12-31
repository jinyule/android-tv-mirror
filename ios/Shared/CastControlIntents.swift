import AppIntents
import Foundation
import MirrorKit

// 控件与卡片由扩展绘制，动作在主 App 的进程执行。
/// 主 App 启动时接上；扩展里永远是空的。
@MainActor
enum CastControlHooks {
    static var start: () -> Void = {}
    /// 停下来、共享文件也写好了才返回：系统等它返回就来重新问按钮的状态。
    static var stop: () async -> Void = {}
    static var setMode: (CastMode) -> Void = { _ in }
}

extension CastLink {
    /// 现在在投的那次，两种投法都算；没在投是 nil。按钮上写什么、按下去做什么都看它。
    static var casting: SessionSnapshot? {
        CastLink(group: Bundle.main.object(forInfoDictionaryKey: "JingtouAppGroup") as? String ?? "")?.current()
    }
}

/// iOS 26 的动态前台模式允许同一动作在后台停止或转到前台开始。
@available(iOS 26, *)
struct ToggleCastIntent: SetValueIntent, LiveActivityIntent {
    static let title: LocalizedStringResource = "投屏开关"
    static let isDiscoverable = false
    /// 按完要变成的样子，由系统填。
    @Parameter(title: "正在投屏") var value: Bool
    /// 平时在后台跑，要开始时再转到前台。
    static var supportedModes: IntentModes { [.background, .foreground(.dynamic)] }

    @MainActor func perform() async throws -> some IntentResult {
        if !value {
            await CastControlHooks.stop()
        } else if CastLink.casting == nil {
            // 系统共享框需要前台。已在投时只让系统重读状态。
            try await continueInForeground(alwaysConfirm: false)
            CastControlHooks.start()
        }
        return .result()
    }
}
