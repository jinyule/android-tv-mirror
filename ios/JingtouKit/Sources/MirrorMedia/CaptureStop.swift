/// 方式 A 的采集中途停了，算哪种结束。
///
/// 系统的错误码只分「用户停的」和「系统停的」，系统停的不一定是锁屏（来电、别的录屏也可能），
/// 所以有锁屏的佐证才说锁屏。佐证往往来得晚：锁屏时采集约 0.2 秒就停，「受保护数据将不可用」要晚好几秒。
enum CaptureStop {
    /// SCStreamErrorUserStopped：用户在系统的录屏标志上点了停止。
    static let userStopped = -3817
    /// SCStreamErrorSystemStoppedStream：系统自己停的。
    static let systemStopped = -3821

    /// 返回 `SessionSnapshot.endCode` 的取值。`projection_stopped` 只留给用户自己停的（通知靠它认出来、不发），
    /// 认不出的一律算系统停的。locked = 停下来的这一刻已经有锁屏的佐证。
    static func reason(code: Int, locked: Bool) -> String {
        if locked { return "screen_off" }
        return code == userStopped ? "projection_stopped" : "system_stopped"
    }
}
