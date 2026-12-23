import Foundation

/// 直播扩展结束时，系统会弹一句「停止的原因」。这里把 SessionSnapshot.endCode 说成用户看得懂的话。
/// 文案取自 IMPL-SPEC 第 6.6 节，按系统弹窗的样子收成一两句。
public enum BroadcastEndMessage {
    /// nil = 用户自己停的，悄悄结束，不弹窗。
    public static func text(_ code: String?) -> String? {
        switch code {
        case nil, "stopped", "cancelled", "projection_stopped": return nil
        case "no_target": return "还没选电视。先打开「镜投」选好电视，再点开始投屏。"
        case "user": return "有人在电视上按了「返回」，投屏已结束。想继续看，回「镜投」再点一次开始投屏。"
        case "tv_exit": return "电视离开了投屏画面，投屏已结束。想继续看，回「镜投」再点一次开始投屏。"
        case "replaced": return "电视上有人允许了另一台手机投屏，你的投屏已结束。"
        case "denied_busy", "first_visit": return "电视那边没有同意这次投屏。"
        case "denied_idle": return "电视那边离开了投屏，这次没有接入。需要时再点开始投屏。"
        case "media_stuck": return "电视自带的播放功能卡住了，现在投不了。把电视关机，拔掉电源等 10 秒，再开机就好。"
        case "version": return "电视和手机上的「镜投」版本不一样，请都更新到同一版本。"
        case "reconnect_failed": return "和电视的连接断了，30 秒没能重连。确认电视已开机，手机和电视连在同一个网络。"
        case "screen_off": return "锁屏后，系统停止了投屏。解锁后再点一次开始投屏。"
        case "encoder_error": return "画面编码出错，投屏已停止。可以把清晰度改成 720p 再试一次。"
        case "timeout_refused": return "等了 2 分钟，电视上的接收端还没启动。在电视上打开一次「镜投接收端」再试。"
        case "timeout_need_confirm", "timeout_first_visit": return "等了 2 分钟，电视上没人按确认。"
        case "timeout_first_scan": return "这台电视要扫码才能投。打开「镜投」，扫电视上的二维码。"
        case "timeout_busy", "timeout_first_busy": return "等了 2 分钟，电视一直在处理另一台手机的请求。"
        case "timeout_handshake": return "电视没有正常应答。在电视上重新打开一次「镜投接收端」再试。"
        case let c? where c.hasPrefix("timeout"): return "等了 2 分钟仍连不上电视。确认电视已开机，手机和电视连在同一个网络。"
        case let c?: return "投屏已停止：\(c)"
        }
    }
}
