import ActivityKit
import AppIntents
import MirrorKit

/// 实时卡片。主 App 开和更新，小组件扩展画。
@available(iOS 17, *)
struct CastActivity: ActivityAttributes {
    typealias ContentState = CastCardState
}

/// 卡片上的「停止投屏」。
@available(iOS 17, *)
struct StopCastIntent: LiveActivityIntent {
    static let title: LocalizedStringResource = "停止投屏"
    static let isDiscoverable = false

    @MainActor
    func perform() async throws -> some IntentResult {
        await CastControlHooks.stop()
        return .result()
    }
}

/// 卡片上的「切到观影」「切到跟手」。
@available(iOS 17, *)
struct SetCastModeIntent: LiveActivityIntent {
    static let title: LocalizedStringResource = "换投屏模式"
    static let isDiscoverable = false

    @Parameter(title: "模式") var mode: String

    init() {}
    init(_ mode: CastMode) { self.mode = mode.rawValue }

    @MainActor
    func perform() async throws -> some IntentResult {
        if let m = CastMode(rawValue: mode) { CastControlHooks.setMode(m) }
        return .result()
    }
}
