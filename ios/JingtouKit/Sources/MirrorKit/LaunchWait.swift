/// 从图标、控制中心按钮、快捷指令进来，先等那台电视在线再请用户开始。
/// 等的时候用户去做别的了，就当他改了主意：不再弹开始的说明或系统的框，也不提示「没找到」。
public struct LaunchWait: Equatable, Sendable {
    public enum Step: Equatable, Sendable { case wait, start, notFound, dropped }

    /// 每隔这么久叫一次 `tick`；和安卓一样最多等 2.5 秒。
    public static let tickMs: UInt64 = 100
    private var left = 25
    private let tvId: String
    private var isDropped = false

    public init(tvId: String) { self.tvId = tvId }

    /// 进了后台，或者用户自己点了开始。回来也不接着数。
    public mutating func drop() { isDropped = true }

    /// - Parameter panelOpen: 开着面板或扫码页
    public mutating func tick(selected: String?, panelOpen: Bool, online: Bool) -> Step {
        if selected != tvId || panelOpen { isDropped = true }
        if isDropped { return .dropped }
        if online { return .start }
        left -= 1
        return left > 0 ? .wait : .notFound
    }
}
