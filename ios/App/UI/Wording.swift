import Foundation
import MirrorKit

extension CastMode {
    var title: String { self == .lowLatency ? "跟手" : "观影" }
    var note: String { self == .lowLatency ? "反应快 · 游戏、演示" : "画质好 · 看剧、电影" }
    var icon: String { self == .lowLatency ? "bolt" : "film" }
}

extension FitMode {
    var title: String {
        switch self {
        case .contain: return "完整显示"
        case .cover: return "放大铺满"
        case .stretch: return "拉伸铺满"
        }
    }

    var note: String {
        switch self {
        case .contain: return "不裁切、不变形"
        case .cover: return "裁掉一部分边缘"
        case .stretch: return "铺满，但画面变形"
        }
    }
}

/// 连接中 / 等确认 / 重连中卡在哪（SessionSnapshot.hint）。
enum Hint: String {
    case unreachable, refused, handshake
    case needConfirm = "need_confirm"
    case busy
    case firstVisit = "first_visit"
    case firstBusy = "first_busy"
    case firstScan = "first_scan"

    /// 连接中银幕卡的副文。
    var progress: String {
        switch self {
        case .unreachable: return "暂时连不上电视，正在重试"
        case .refused: return "电视已开机，镜投接收端还在启动"
        case .handshake: return "电视没有正常应答，正在重试"
        default: return "正在连接…"
        }
    }

    /// 给用户的一句话办法。
    var advice: String {
        switch self {
        case .unreachable: return "确认电视已开机、地址没变，手机和电视连在同一个网络。"
        case .refused: return "电视已开机，但接收端一直没启动。在电视上打开一次「镜投接收端」再试。"
        case .handshake: return "在电视上重新打开一次「镜投接收端」；还不行，确认两边的镜投都是最新的。"
        case .needConfirm: return "电视正在投另一台设备，一直没人在电视上按「确认」。"
        case .busy: return "电视一直在处理另一台设备的请求。"
        case .firstVisit: return "第一次投到这台电视，要在电视上按「确认」。也可以扫一下电视上的码，直接投。"
        case .firstBusy: return "电视一直在处理别的请求，没有问到你。扫一下电视上的码，能直接投。"
        case .firstScan: return "电视暂时不再弹出来问。扫一下电视上的码，能直接投。电视上没看到码，就在电视上打开镜投。"
        }
    }

    /// 过程里的说明卡：标题、正文、要不要给「去扫码」。
    var explain: (title: String, body: String, scan: Bool) {
        switch self {
        case .unreachable:
            return ("连不上电视", "确认电视已开机、地址没变，手机和电视连在同一个网络。电视刚开机时，网络大约要 30 秒才通。", false)
        case .refused:
            return ("电视刚开机？不用做任何事", "电视主页出现后（约 1 分钟），接收端会自动启动，这边会自动连上。等了很久还不行，就在电视上打开一次「镜投接收端」。", false)
        case .handshake:
            return ("电视没有正常应答", "在电视上重新打开一次「镜投接收端」；还不行，确认两边的镜投都是最新的。", false)
        case .needConfirm:
            return ("电视正在投另一台设备", "拿起遥控器按「确认」，电视就会换成这部手机；按「返回」是拒绝。", false)
        case .busy:
            return ("稍等片刻", "电视正在处理另一台设备的请求。处理完就轮到你，电视上会弹出你的请求，不用重新点。", false)
        case .firstVisit:
            return ("第一次投到这台电视", "电视上正在问要不要让这部手机投。请在电视上按「确认」，以后不用再按。\n遥控器不在手边？扫一下电视上的码，就不用等。", true)
        case .firstBusy:
            return ("稍等片刻", "电视正在处理别的请求，处理完就会问到你，不用重新点。\n不想等？扫一下电视上的码，能直接投。", true)
        case .firstScan:
            return ("现在只能扫码投屏", "刚才没人在电视上同意，电视暂时不再弹出来问。扫一下电视上的码，就能直接投。电视上没看到码，就在电视上打开镜投。", true)
        }
    }
}

extension SessionSnapshot {
    var stuck: Hint? { hint.flatMap(Hint.init) }
}

/// 上一次投屏为什么没成 / 结束了：结果卡的内容。
struct Ending: Equatable {
    enum Tone { case neutral, warn, error }
    enum Action: Equatable { case again, use720, scan, manual, help }

    var eyebrow: String
    var tone: Tone = .neutral
    var icon = "info.circle"
    var title: String
    var body: String
    var action: (title: String, action: Action)?
    /// 还要等多久才能再请求，到这个时刻为止。
    var retryAt: Date?
    var retryText: (Int) -> String = { "约 \($0) 秒内再请求还会被拒；对方停止投屏后可以直接连。" }

    static func == (a: Ending, b: Ending) -> Bool {
        a.title == b.title && a.body == b.body && a.eyebrow == b.eyebrow && a.retryAt == b.retryAt
    }

    /// 主按钮要不要写「重新连接」。
    var failed: Bool { tone != .neutral }

    static func of(_ s: SessionSnapshot) -> Ending? {
        let code = s.endCode ?? (s.phase == .denied ? "denied_busy" : "")
        let over = "上次投屏已结束"
        let again = "想继续看，再点一次「开始投屏」。"
        let retryAt = s.retryAfterMs.flatMap { $0 > 0 ? s.phaseSince.addingTimeInterval(Double($0) / 1000) : nil }
        switch code {
        case "stopped": return nil
        case "cancelled":
            return Ending(eyebrow: "没有开始投屏", title: "没有开始投屏",
                          body: "刚才在系统的框里没有点开始。投屏要你同意一次，再点一次「开始投屏」就行。")
        case "user":
            return Ending(eyebrow: over, icon: "tv", title: "电视端已结束投屏", body: "有人在电视上按了「返回」结束投屏。" + again)
        case "tv_exit":
            return Ending(eyebrow: over, icon: "tv", title: "电视端已结束投屏",
                          body: "电视离开了投屏画面（按了主页键，或切换了信号源）。" + again)
        case "replaced":
            return Ending(eyebrow: "已被另一台设备接管", icon: "rectangle.2.swap", title: "已被另一台设备接管投屏",
                          body: "电视上有人允许了另一台设备投屏，你的投屏已结束。", action: ("再次投屏（要电视上确认）", .again))
        case "denied_busy":
            return Ending(eyebrow: "电视拒绝了这次投屏", icon: "xmark.circle", title: "电视拒绝了这次投屏",
                          body: "电视那边没有同意这次投屏。", retryAt: retryAt)
        case "denied_idle":
            return Ending(eyebrow: "没有接入", icon: "tv", title: "电视那边离开了投屏", body: "这次没有接入；需要时再点开始。")
        case "first_visit":
            return Ending(eyebrow: "电视上没有同意", icon: "xmark.circle", title: "电视上没有同意这次投屏",
                          body: "有人按了「返回」，或者离开了那个画面。扫一下电视上的码就能直接投，不用再问。",
                          action: ("去扫码", .scan), retryAt: retryAt, retryText: { "约 \($0) 秒后再点开始，电视上会重新问。" })
        case "trust_save_failed":
            return Ending(eyebrow: "保存授权失败", tone: .error, icon: "exclamationmark.triangle", title: "本机没能保存投屏授权",
                          body: "请解锁设备，检查可用存储空间，然后重新投屏。")
        case "record_deleted":
            return Ending(eyebrow: "投屏已停止", icon: "tv", title: "电视记录已删除", body: "请重新选择电视，再开始投屏。")
        case "version":
            return Ending(eyebrow: "电视拒绝了连接", tone: .error, icon: "exclamationmark.triangle", title: "电视上的镜投和这边对不上",
                          body: "两边的镜投新旧差得太多。请把电视上和这部手机上的镜投都更新到最新。")
        case "media_stuck":
            return Ending(eyebrow: "电视要重新开机", tone: .error, icon: "exclamationmark.triangle",
                          title: "电视自带的播放功能卡住了，现在投不了",
                          body: "把电视关机，拔掉电源等 10 秒，再开机就好。和手机、网络没关系，这边不用改什么。")
        case "timeout_first_visit":
            return failed("等了 2 分钟，电视上没人按「确认」", .firstVisit, ("去扫码", .scan))
        case "timeout_first_scan":
            return failed("现在只能扫码投屏", .firstScan, ("去扫码", .scan))
        case "timeout_first_busy":
            return failed("等了 2 分钟，电视一直很忙", .firstBusy, ("去扫码", .scan))
        case "timeout_refused": return failed("等了 2 分钟，接收端还没启动", .refused)
        case "timeout_handshake": return failed("等了 2 分钟，电视一直没有正常应答", .handshake)
        case "timeout_need_confirm": return failed("等了 2 分钟，电视上没人确认", .needConfirm)
        case "timeout_busy": return failed("等了 2 分钟，电视一直很忙", .busy)
        case "reconnect_failed": return failed("断线后 30 秒没能重连", s.stuck ?? .unreachable)
        case "projection_stopped":
            return Ending(eyebrow: "屏幕共享被停止了", title: "屏幕共享被停止了",
                          body: "点了屏幕顶上录屏标志里的停止，或者锁了屏。" + again)
        case "system_stopped":
            return Ending(eyebrow: "屏幕共享停止了", title: "系统停止了屏幕共享", body: "可能是来电、别的录屏，或者锁屏。",
                          action: ("重新投屏", .again))
        case "screen_off":
            return Ending(eyebrow: "锁屏后停止了", icon: "lock", title: "锁屏后，系统停止了投屏",
                          body: "这部手机一锁屏，系统就会停止屏幕共享。解锁后再点一次「开始投屏」就行。")
        case "encoder_error":
            let small = s.settings.maxHeight <= 720
            return Ending(eyebrow: "投屏出错停止了", tone: .error, icon: "exclamationmark.triangle", title: "画面处理出错，投屏已停止",
                          body: small ? "已经是 720p 了。可以再试一次；还不行，把这部手机重新开机再投。"
                                      : "换成 720p 会轻松一些，之后可以在「画面设置」里改回来。",
                          action: small ? ("再试一次", .again) : ("用 720p 重试", .use720))
        default:
            if code.hasPrefix("timeout_") { return failed("等了 2 分钟仍连不上电视", .unreachable, ("修改电视地址", .manual)) }
            if s.phase == .denied {
                return Ending(eyebrow: "电视拒绝了连接", tone: .error, icon: "exclamationmark.triangle", title: "电视拒绝了连接",
                              body: "电视没有接受这次投屏。在电视上重新打开一次「镜投接收端」再试。", retryAt: retryAt)
            }
            return Ending(eyebrow: over, title: "投屏已结束", body: again)
        }
    }

    private static func failed(_ title: String, _ hint: Hint, _ action: (String, Action)? = nil) -> Ending {
        Ending(eyebrow: "刚才没连上", tone: .warn, icon: "wifi.exclamationmark", title: title, body: hint.advice,
               action: action.map { (title: $0.0, action: $0.1) })
    }
}
