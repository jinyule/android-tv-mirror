/// 方式 A 的采集中途停了，算哪种结束。
///
/// 系统的错误码只分「用户停的」和「系统停的」。真机上镜投在后台时锁屏，给的是「用户停的」，
/// 和用户在录屏标志上点停止一样；停的那一刻受保护数据还可用，也没有锁屏通知，分不开，所以说法里两样都提。
/// 停下来时已经有锁屏佐证的，才单说锁屏。
enum CaptureStop {
    /// SCStreamErrorUserStopped：用户在系统的录屏标志上点了停止，或者锁了屏。
    static let userStopped = -3817
    /// SCStreamErrorSystemStoppedStream：系统自己停的，比如来电、别的录屏。
    static let systemStopped = -3821

    /// 返回 `SessionSnapshot.endCode` 的取值。`projection_stopped` 是用户自己停的或锁了屏（通知靠它认出来、不发），
    /// 认不出的一律算系统停的。locked = 停下来的这一刻已经有锁屏的佐证。
    static func reason(code: Int, locked: Bool) -> String {
        if locked { return "screen_off" }
        return code == userStopped ? "projection_stopped" : "system_stopped"
    }
}
