import Foundation
import os

/// 直播扩展结束时，系统会弹一句「停止的原因」。这里把 SessionSnapshot.endCode 说成用户看得懂的话。
/// 说法和 App 里的结果卡一致，按系统弹窗的样子收成一两句。iPhone、iPad 共用，所以不提「手机」。
public enum BroadcastEndMessage {
    /// nil = 用户自己停的，悄悄结束，不弹窗。
    public static func text(_ code: String?) -> String? {
        let again = "想继续看，回「镜投」再点一次「开始投屏」。"
        switch code {
        case nil, "stopped", "cancelled", "projection_stopped": return nil
        case "no_target": return "还没选电视。先打开「镜投」选好电视，再点「开始投屏」。"
        case "user": return "有人在电视上按了「返回」结束投屏。" + again
        case "tv_exit": return "电视离开了投屏画面（按了主页键，或切换了信号源）。" + again
        case "replaced": return "电视上有人允许了另一台设备投屏，你的投屏已结束。"
        case "denied_busy": return "电视拒绝了这次投屏：电视那边没有同意。"
        case "first_visit": return "电视上没有同意这次投屏。打开「镜投」扫一下电视上的码，就能直接投。"
        case "denied_idle": return "电视那边离开了投屏，这次没有接入。需要时再点「开始投屏」。"
        case "media_stuck": return "电视自带的播放功能卡住了，现在投不了。把电视关机，拔掉电源等 10 秒，再开机就好。"
        case "version": return "电视上的镜投和这边对不上。请把两边的镜投都更新到最新。"
        case "reconnect_failed": return "断线后 30 秒没能重连。确认电视已开机，并且和这边连在同一个网络。"
        case "screen_off": return "锁屏后，系统停止了投屏。解锁后再点一次「开始投屏」就行。"
        case "encoder_error": return "画面处理出错，投屏已停止。可以在「镜投」的画面设置里把清晰度换成 720p，再试一次。"
        case "timeout_refused": return "等了 2 分钟，接收端还没启动。在电视上打开一次「镜投接收端」再试。"
        case "timeout_need_confirm", "timeout_first_visit": return "等了 2 分钟，电视上没人按「确认」。"
        case "timeout_first_scan": return "现在只能扫码投屏。打开「镜投」，扫一下电视上的码。"
        case "timeout_busy", "timeout_first_busy": return "等了 2 分钟，电视一直很忙，在处理别的请求。"
        case "timeout_handshake": return "等了 2 分钟，电视一直没有正常应答。在电视上重新打开一次「镜投接收端」再试。"
        case let c? where c.hasPrefix("timeout"): return "等了 2 分钟仍连不上电视。确认电视已开机，并且和这边连在同一个网络。"
        case let c?:
            // 代码只进日志，不给用户看
            Logger(subsystem: "com.jinyule.mirror.ios", category: "media").error("没有对应说法的结束原因 \(c, privacy: .public)")
            return "投屏已结束。" + again
        }
    }
}
