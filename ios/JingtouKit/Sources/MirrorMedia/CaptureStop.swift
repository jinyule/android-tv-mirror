/// 方式 A 的采集中途停了，算哪种结束。
///
/// 锁屏时系统约 0.2 秒内就停掉采集，「受保护数据将不可用」要晚得多，App 往往等不到它就被挂起，
/// 所以主要看系统给的错误码，那个通知只当补充。
enum CaptureStop {
    /// SCStreamErrorUserStopped：用户在系统的录屏标志上点了停止。
    static let userStopped = -3817
    /// SCStreamErrorSystemStoppedStream：系统自己停的。
    static let systemStopped = -3821

    /// 返回 `SessionSnapshot.endCode` 的取值。
    static func reason(code: Int, locked: Bool) -> String {
        locked || code == systemStopped ? "screen_off" : "projection_stopped"
    }
}
