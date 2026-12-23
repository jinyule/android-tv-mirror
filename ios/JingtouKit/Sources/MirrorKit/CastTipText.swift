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
}
