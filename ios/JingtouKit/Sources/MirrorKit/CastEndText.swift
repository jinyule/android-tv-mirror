/// 投屏为什么结束，说给用户听的话。通知和直播扩展的系统弹窗都从这里取，改说法只改这一处；
/// 首页结果卡（App/UI 的 Ending）字多，另写，意思要对得上。iPhone、iPad 共用，所以不提「手机」。
public struct CastEndText: Equatable, Sendable {
    /// 通知里的一句。
    public var note: String
    /// 系统弹窗里的话，带上接下来怎么办；nil = 不弹窗。
    public var alert: String?

    /// - Parameters:
    ///   - code: SessionSnapshot.endCode
    ///   - tv: 电视名，带好「」；不知道就空着
    /// - Returns: 用户自己停的、表里没有的返回 nil。
    public static func of(_ code: String, tv: String = "") -> CastEndText? {
        func t(_ note: String, _ alert: String?) -> CastEndText { CastEndText(note: note, alert: alert) }
        switch code {
        // 直播扩展里，这是用户在系统的录屏标志上点了停止，或者锁了屏，不弹窗
        case "projection_stopped": return t("屏幕共享被停止了", nil)
        case "no_target": return t("还没选电视", "还没选电视。先打开「镜投」选好电视，再点「开始投屏」。")
        case "in_app": return t("「镜投」已经在投屏了", "「镜投」已经在投屏了，不用再开一次。想停止或换电视，打开「镜投」操作。")
        case "user": return t("电视\(tv)结束了投屏", "有人在电视上按了「返回」结束投屏。" + again)
        case "tv_exit": return t("电视\(tv)离开了投屏画面", "电视离开了投屏画面（按了主页键，或切换了信号源）。" + again)
        case "replaced": return t("已被另一台设备接管投屏", "电视上有人允许了另一台设备投屏，你的投屏已结束。")
        case "denied_busy": return t("电视拒绝了这次投屏", "电视拒绝了这次投屏：电视那边没有同意。")
        case "denied_idle": return t("电视那边离开了投屏", "电视那边离开了投屏，这次没有接入。需要时再点「开始投屏」。")
        case "first_visit": return t("电视上没有同意这次投屏", "电视上没有同意这次投屏。打开「镜投」扫一下电视上的码，就能直接投。")
        case "media_stuck":
            return t("电视自带的播放功能卡住了，现在投不了", "电视自带的播放功能卡住了，现在投不了。把电视关机，拔掉电源等 10 秒，再开机就好。")
        case "trust_save_failed":
            return t("本机没能保存投屏授权，请检查可用存储空间后重试", "本机没能保存投屏授权。请解锁设备，检查可用存储空间，然后回到「镜投」重试。")
        case "record_deleted":
            return t("电视记录已删除，请重新选择电视", "电视记录已删除。请回到「镜投」重新选择电视，再开始投屏。")
        case "version": return t("电视上的镜投和这边对不上", "电视上的镜投和这边对不上。请把两边的镜投都更新到最新。")
        case "reconnect_failed": return t("断线后 30 秒没能重连", "断线后 30 秒没能重连。确认电视已开机，并且和这边连在同一个网络。")
        case "system_stopped":
            return t("系统停止了屏幕共享", "系统停止了屏幕共享，可能是来电、别的录屏，或者锁屏。" + again)
        case "screen_off": return t("锁屏后，系统停止了投屏", "锁屏后，系统停止了投屏。解锁后再点一次「开始投屏」就行。")
        case "encoder_error":
            return t("画面处理出错，投屏已停止", "画面处理出错，投屏已停止。可以在「镜投」的画面设置里把清晰度换成 720p，再试一次。")
        case "timeout_refused":
            return t("等了 2 分钟，接收端还没启动", "等了 2 分钟，接收端还没启动。在电视上打开一次「镜投接收端」再试。")
        case "timeout_need_confirm", "timeout_first_visit":
            return t("等了 2 分钟，电视上没人按「确认」", "等了 2 分钟，电视上没人按「确认」。")
        case "timeout_first_scan": return t("现在只能扫码投屏", "现在只能扫码投屏。打开「镜投」，扫一下电视上的码。")
        case "timeout_busy", "timeout_first_busy": return t("等了 2 分钟，电视一直很忙", "等了 2 分钟，电视一直很忙，在处理别的请求。")
        case "timeout_handshake":
            return t("等了 2 分钟，电视一直没有正常应答", "等了 2 分钟，电视一直没有正常应答。在电视上重新打开一次「镜投接收端」再试。")
        case let c where c.hasPrefix("timeout"):
            return t("等了 2 分钟仍连不上电视", "等了 2 分钟仍连不上电视。确认电视已开机，并且和这边连在同一个网络。")
        default: return nil
        }
    }

    /// 表里没有的原因：代码不给用户看。
    public static let unknown = CastEndText(note: "电视端已结束投屏", alert: "投屏已结束。" + again)

    private static let again = "想继续看，回「镜投」再点一次「开始投屏」。"
}
