import Foundation
import MirrorKit
import os

/// 直播扩展结束时，系统会弹一句「停止的原因」。说法在 CastEndText 那张表里。
public enum BroadcastEndMessage {
    /// nil = 用户自己停的，悄悄结束，不弹窗。
    public static func text(_ code: String?) -> String? {
        guard let code, code != "stopped", code != "cancelled" else { return nil }
        if let t = CastEndText.of(code) { return t.alert }
        // 代码只进日志，不给用户看；是电视发来的，按隐私打码
        Logger(subsystem: "com.jinyule.mirror.ios", category: "media").error("没有对应说法的结束原因 \(code, privacy: .private)")
        return CastEndText.unknown.alert
    }
}
