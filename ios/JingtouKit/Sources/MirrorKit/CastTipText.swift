import Foundation

/// 「网络有点慢」的说法，卡片和通知共用。
extension SlowTip {
    public static let title = "网络有点慢"
    public static let refuse = "不用"
    public static let refused = "这次投屏不再提醒"

    public var body: String {
        switch self {
        case .quality: return "声音和画面可能会断。看视频的话，改用「观影」会稳一些，只是画面会比手上的操作慢一点。"
        case .res720: return "声音和画面可能会断。改用 720p 会稳一些，画面没那么清楚。"
        }
    }

    public var accept: String {
        switch self {
        case .quality: return "改用观影"
        case .res720: return "改用 720p"
        }
    }

    public var accepted: String {
        switch self {
        case .quality: return "已改用「观影」，可以在「模式」里换回来"
        case .res720: return "已改用 720p，可以在「画面设置」里换回来"
        }
    }

    /// 按现在用的设置，这条建议还有没有用。
    func fits(_ s: CastSettings) -> Bool {
        switch self {
        case .quality: return s.mode == .lowLatency
        case .res720: return s.mode == .quality && s.maxHeight > 720
        }
    }

    /// 建议的那样已经在用了。
    func inUse(_ s: CastSettings) -> Bool {
        switch self {
        case .quality: return s.mode == .quality
        case .res720: return s.maxHeight <= 720
        }
    }
}

/// 界面上刚答的一条：先收起卡片，等会话认了再说结果；一直没认就把卡片放回来。
public struct SlowAnswer: Equatable, Sendable {
    /// 指令可能没送到，这么多秒还没认就不等了。
    public static let waitSeconds: Double = 3

    public let tip: SlowTip
    public let accept: Bool

    public init(tip: SlowTip, accept: Bool) {
        self.tip = tip
        self.accept = accept
    }

    /// 会话已经收起了这一条。
    public func settled(_ s: SessionSnapshot) -> Bool { s.slowAdvice?.tip != tip }

    /// 收起以后跟用户说的话；没真的换成就不说。
    /// - Parameter saved: 存着的设置。答应的不存，里面已经是那样，说明是用户或电视遥控器抢先换的，也不说。
    public func reply(_ s: SessionSnapshot, saved: CastSettings) -> String? {
        guard s.phase == .streaming else { return nil }
        if !accept { return SlowTip.refused }
        return tip.inUse(s.settings) && !tip.inUse(saved) ? tip.accepted : nil
    }
}
