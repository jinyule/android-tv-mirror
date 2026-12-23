import Foundation
import MirrorKit

extension AppModel {
    /// 银幕卡写什么。
    func screenInfo(localNetworkDenied: Bool) -> ScreenCard.Info {
        let s = snap
        let name = s.tv?.showName ?? "电视"
        switch s.phase {
        case .idle, .ended, .denied: return restingInfo(localNetworkDenied)
        case .connecting:
            return .init(eyebrow: "正在连接", tone: .live,
                         meta: { now in now.timeIntervalSince(s.phaseSince) < 3 ? nil : "已等 " + clock(since: s.phaseSince, now: now) },
                         title: name, subtitle: s.stuck?.progress ?? "正在连接…",
                         step: s.stuck == nil || s.stuck == .unreachable ? 0 : 1,
                         progress: { now in
                             let waited = now.timeIntervalSince(s.phaseSince)
                             return waited < 10 ? nil : waited / 120
                         })
        case .waitingConfirm:
            let queue = s.stuck == .busy || s.stuck == .firstBusy
            let scan = s.stuck == .firstScan
            return .init(eyebrow: queue ? "电视正忙" : scan ? "现在只能扫码" : "等电视上确认", tone: .live,
                         meta: { "已等 " + clock(since: s.phaseSince, now: $0) + " · 最多 2:00" },
                         title: queue ? "电视正在处理别的请求" : scan ? "请扫一下\n电视上的码" : "请在电视上\n按「确认」键",
                         subtitle: name, step: 2, thirdStep: "等确认",
                         progress: { $0.timeIntervalSince(s.phaseSince) / 120 }, remote: !queue && !scan)
        case .streaming:
            var chips: [ChipRow.Chip] = [.init(text: "\(min(s.videoHeight ?? s.settings.maxHeight, s.settings.maxHeight) > 720 ? 1080 : 720)p")]
            if let f = s.fps { chips.append(.init(text: "\(f) 帧", warn: s.pipeline == "codec")) }
            chips.append(.init(text: s.audioOn ? "有声音" : "没有声音", warn: !s.audioOn))
            if s.scope == .singleWindow { chips.append(.init(text: "只投一个 App")) }
            let start = s.startedAt ?? s.phaseSince
            return .init(eyebrow: "正在投屏", tone: .live, meta: { "已投 " + clock(since: start, now: $0) }, title: name,
                         subtitle: "\(s.settings.mode.title)模式 · " + (s.audioOn ? "画面和声音" : "只投画面，没有声音"), chips: chips)
        case .reconnecting:
            return .init(eyebrow: "信号中断", tone: .fail,
                         meta: { "\(min(30, max(0, Int($0.timeIntervalSince(s.phaseSince))))) / 30 秒" },
                         title: name, subtitle: "正在重连，网络恢复后自动重新开始",
                         progress: { $0.timeIntervalSince(s.phaseSince) / 30 })
        }
    }

    private func restingInfo(_ localNetworkDenied: Bool) -> ScreenCard.Info {
        let chips: [ChipRow.Chip] = [.init(text: settings.mode.title), .init(text: "\(settings.maxHeight)p"), .init(text: settings.fit.title)]
        guard networkUp || selected != nil else {
            return .init(eyebrow: "没有连接网络", tone: .fail, title: "手机没有连上 Wi‑Fi", subtitle: "连上和电视同一个 Wi‑Fi 后会自动搜索")
        }
        if let tv = selected {
            if awaitingSystem {
                return .init(eyebrow: "等你在系统的框里点开始", tone: .live, title: tv.showName, subtitle: address(tv), chips: chips)
            }
            var info = ScreenCard.Info(eyebrow: "", title: tv.showName, subtitle: address(tv), chips: chips)
            if let e = ending {
                info.eyebrow = e.eyebrow
                info.tone = e.failed ? .fail : .plain
            } else if !networkUp {
                info.eyebrow = "没有连上 Wi‑Fi"
                info.tone = .fail
            } else if localNetworkDenied {
                info.eyebrow = "还不能找电视 · 看下面的说明"
                info.tone = .fail
            } else if tv.online == true {
                info.eyebrow = "在线 · 就绪"
                info.tone = .live
                info.meta = nil
            } else if cast.searching {
                info.eyebrow = "正在找…"
                info.sweeping = true
            } else if tv.online == false {
                info.eyebrow = "没找到 · 可能没开机或不在同一网络"
            } else {
                info.eyebrow = tv.lastUsed == nil ? "已添加" : "上次使用"
            }
            return info
        }
        if tvs.isEmpty, localNetworkDenied {
            return .init(eyebrow: "还不能找电视", tone: .fail, title: "先允许镜投找电视", subtitle: "照下面的说明打开「本地网络」，就会自动搜索")
        }
        if tvs.isEmpty, cast.searching {
            return .init(eyebrow: "寻找电视", title: "正在寻找附近的电视…", subtitle: "手机和电视要连在同一个网络", sweeping: true)
        }
        if tvs.isEmpty {
            return .init(eyebrow: "没有找到电视", title: "附近没有找到电视", subtitle: "可能没连同一个网络，或者电视上还没打开接收端")
        }
        return .init(eyebrow: "选择电视", title: "投到哪台电视？", subtitle: "在列表里点一台，再点「开始投屏」")
    }

    /// 名字下面写的地址；名字本身就是地址时不重复。
    func address(_ tv: TvRecord) -> String? {
        if tv.showName.hasPrefix(tv.host) { return nil }
        return tv.renamed && tv.originalName != tv.host ? "\(tv.host) · 原名 \(tv.originalName)" : tv.host
    }

    /// 列表行的副文后半截；true 表示用强调色。
    func state(of tv: TvRecord) -> (String, Bool)? {
        if tv.online == true { return ("在线", true) }
        if cast.searching { return ("正在找…", false) }
        if tv.online == false { return ("没找到", false) }
        return tv.lastUsed == nil ? ("手动添加", false) : ("最近使用", false)
    }

    /// 主按钮上面那行小字。
    var dockNote: String {
        switch snap.phase {
        case .connecting: return "最多等 2 分钟，电视就绪后自动开始"
        case .waitingConfirm:
            switch snap.stuck {
            case .busy, .firstBusy: return "轮到你时电视会弹出确认 · 最多等 2 分钟"
            case .firstScan: return "扫一下电视上的码就能投"
            default: return "最多等 2 分钟 · 不想等了随时可以取消"
            }
        case .streaming, .reconnecting: return ""
        case .idle, .ended, .denied:
            if selected == nil { return networkUp ? (cast.searching ? "正在找电视…" : tvs.isEmpty ? "先找到电视" : "先选一台电视") : "先连上 Wi‑Fi" }
            if awaitingSystem { return startMethod == .broadcastButton ? "在弹出的框里点「开始直播」" : "在弹出的框里选好，点开始" }
            return startMethod == .broadcastButton ? "点了以后，在弹出的框里点「开始直播」" : "点了以后，系统会问你要共享什么"
        }
    }

    /// 只有一种投法时，说清楚为什么。
    var singleWindowWhyNot: String {
        Device.isPad ? "iPad 上现在只能投整个屏幕，还不能只投一个 App。" : "iPhone 只能投整个屏幕，苹果没有开放「只投一个 App」。"
    }
}
