import Foundation
import os

/// 命令行工具用：把内部日志接出来。
public enum CoreLog {
    public static func forward(_ f: @escaping @Sendable (String) -> Void) { Log.tap = f }
}

/// 日志。不写手机 id、密钥、令牌（HELLO / HELLO_ACK 先过 TrustProof.redact）；电视名和地址按系统的隐私规则打码。
enum Log {
    private static let logger = Logger(subsystem: "com.jinyule.mirror.ios", category: "core")
    /// 命令行工具和单测用：把日志也交给它。启动时设一次。
    nonisolated(unsafe) static var tap: (@Sendable (String) -> Void)?

    static func info(_ s: @autoclosure () -> String) {
        let t = s()
        logger.info("\(t, privacy: .private)")
        tap?(t)
    }

    /// 只有数字的诊断行：不打码、系统会留存，事后能从系统日志里查。里面不许有名字和地址。
    static func numbers(_ t: String) {
        logger.notice("\(t, privacy: .public)")
        tap?(t)
    }

    static func warn(_ s: @autoclosure () -> String) {
        let t = s()
        logger.warning("\(t, privacy: .private)")
        tap?("⚠️ " + t)
    }
}
