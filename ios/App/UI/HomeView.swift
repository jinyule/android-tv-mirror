import MirrorKit
import SwiftUI

struct HomeView: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var permission: LocalNetworkPermission
    @State private var showDetails: Bool
    @State private var showSwitch: Bool
    @State private var width: CGFloat = 0
    @Environment(\.sizeCategory) private var category

    init(details: Bool = false, switching: Bool = false) {
        _showDetails = State(initialValue: details)
        _showSwitch = State(initialValue: switching)
    }

    /// iPad 窗口够宽才分两栏；竖屏、小窗口和 iPhone 都是一栏。
    private var wide: Bool { Device.isPad && width >= 900 }

    var body: some View {
        Group {
            if wide {
                SplitContainer {
                    List { tvSection; if !model.managing { addSection } }
                        .listStyle(.insetGrouped).refreshable { await refresh() }
                        .navigationTitle("镜投").navigationBarTitleDisplayMode(.large)
                        .bottomBar { if model.managing { Dock.Bar { DeleteButton() } } }
                } detail: {
                    page {
                        statusSections
                        if model.busy { castingSections(withTvs: false) } else { setupSections }
                    }
                    .navigationBarTitleDisplayMode(.inline)
                }
            } else {
                NavContainer {
                    page {
                        statusSections
                        if model.busy {
                            castingSections(withTvs: true)
                        } else {
                            tvSection
                            if !model.managing { addSection; setupSections }
                        }
                    }
                    .refreshable { await refresh() }
                    .navigationTitle("镜投")
                }
            }
        }
        .background(GeometryReader { g in
            Color.clear.onAppear { width = g.size.width }.onChange(of: g.size.width) { width = $0 }
        })
        .modifier(SheetHost())
    }

    private func page<C: View>(@ViewBuilder _ content: () -> C) -> some View {
        List { content() }
            .listStyle(.insetGrouped)
            .readableWidth(wide ? width - 360 : 0)
            .compactSections(wide)
            .bottomBar { Dock(deletes: !wide) }
            .toolbar {
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    Button { model.sheet = .help } label: { Label("使用提示", systemImage: "questionmark.circle") }.accessibilityIdentifier(ID.help)
                    Button { model.sheet = .settings } label: { Label("设置", systemImage: "gearshape") }.accessibilityIdentifier(ID.settings)
                }
            }
    }

    private func refresh() async {
        guard model.networkUp else { return }
        model.cast.search()
        repeat { try? await Task.sleep(nanoseconds: 200_000_000) } while model.cast.searching && !Task.isCancelled
    }

    // MARK: 状态 + 一张说明

    @ViewBuilder private var statusSections: some View {
        // 字特别大时，状态那一格就占满第一屏，先说为什么停了、该怎么办
        let reasonFirst = category.isAccessibilityCategory && !model.busy
        if reasonFirst { restingNotice }
        // 一台电视都没有时，下面的空状态已经说清楚了
        if model.busy || !model.tvs.isEmpty || !model.networkUp || permission.denied {
            Section { StatusRow(info: model.screenInfo(localNetworkDenied: permission.denied), timerBeside: wide && !category.isAccessibilityCategory) } footer: {
                if !model.nextStep.isEmpty, !permission.denied { Text(t(model.nextStep)) }
            }
        }
        if model.busy { busyNotice } else if !reasonFirst { restingNotice }
        if model.snap.switchingTo != nil { Section { SwitchNotice() } }
        if model.snap.phase == .streaming, !model.snap.settings.sendAudio || model.snap.pipeline == "codec" {
            Section {
                if !model.snap.settings.sendAudio {
                    HStack {
                        RowLabel(icon: "speaker.slash", title: "没有声音", note: "声音没有打开")
                        Spacer(minLength: 8)
                        Button("去打开") { model.setting { $0.sendAudio = true } }.buttonStyle(.bordered)
                    }
                }
                if model.snap.pipeline == "codec" { RowLabel(icon: "info.circle", title: "电视改用了兼容播放，这次最高 30 帧") }
            }
        }
    }

    @ViewBuilder private var busyNotice: some View {
        let s = model.snap
        if s.phase == .connecting || s.phase == .waitingConfirm, let e = s.stuck?.explain {
            Section {
                Notice(tone: .warn, icon: e.scan ? "qrcode" : "info.circle", title: e.title, message: e.body, extra: nil, onClose: nil) {
                    if e.scan { Button("去扫码") { model.sheet = .scan } }
                }
            }
        } else if s.phase == .reconnecting {
            Section {
                Notice(tone: .warn, icon: "wifi.exclamationmark", title: "连接断了，正在自动重连",
                       message: "通常是 Wi‑Fi 短暂掉线。电视上的画面会先停住，超过 10 秒会回到等待画面；网络恢复后自动重新开始。")
            }
        } else if let tip = model.tip {
            Section {
                switch tip {
                case .black:
                    Notice(tone: .warn, icon: "eye.slash", title: "电视上是黑的？",
                           message: "这个 App 可能不让录屏，不是镜投坏了。声音可能还在，换个 App 试试。", onClose: { model.hideBlackTip() })
                case .slow(let t):
                    Notice(tone: .warn, icon: "wifi.exclamationmark", title: SlowTip.title, message: t.body, extra: nil, onClose: nil) {
                        Button(t.accept) { model.answerSlow(t, accept: true) }
                        Button(SlowTip.refuse) { model.answerSlow(t, accept: false) }
                    }
                }
            }
        }
    }

    @ViewBuilder private var restingNotice: some View {
        if permission.denied {
            Section {
                Notice(tone: .error, icon: "wifi.slash", title: "镜投还不能找家里的电视",
                       message: "手机没让镜投用「本地网络」。点「去打开」，把「本地网络」那一项打开，再回来。", extra: nil, onClose: nil) {
                    Button("去打开") { SystemSettings.open() }
                }
            }
        } else if let e = model.ending {
            Section { EndingNotice(ending: e) }
        } else if let l = model.launchNotice {
            Section { launchNotice(l) }
        }
    }

    private func launchNotice(_ l: LaunchNotice) -> some View {
        let (title, body): (String, String)
        switch l {
        case .notFound(let tv):
            (title, body) = ("没找到\(q(tv))", "看看电视开着没有，和手机是不是连在同一个网络。刚开机的话，等电视开好了再试。")
        case .removed: (title, body) = ("这台电视不在列表里了", "扫一下电视上的二维码加回来，再投一次，就能接着用。")
        case .noTv: (title, body) = ("还没有投过电视", "先添加电视。投过一次以后，长按图标就能直接投。")
        }
        return Notice(tone: .warn, icon: "tv", title: title, message: body, extra: nil, onClose: { model.launchNotice = nil }) {
            if case .notFound(let tv) = l {
                Button("再试一次") { model.launch(tvId: tv.id) }
            } else {
                Button("扫码添加电视") { model.sheet = .scan }
            }
        }
    }

    // MARK: 电视

    private var tvSection: some View {
        Section {
            ForEach(Array(model.tvs.enumerated()), id: \.element.id) { i, tv in
                TvRow(tv: tv, index: i)
                    .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                        if !model.managing, model.recorded(tv) {
                            // 只写字：带图标时新系统把字放到图标下面，灰得看不清
                            if !model.inUse(tv) { Button("删除") { model.remove([tv.id]) }.tint(.red) }
                            Button("改名") { model.sheet = .rename(tv.id) }.tint(Color(.systemGray))
                        }
                    }
            }
            if model.tvs.isEmpty { noTvRow }
        } header: { tvHeader }
    }

    /// 搜完一台也没有，又不是网络或权限的事。
    private var nothingFound: Bool { model.tvs.isEmpty && !model.cast.searching && model.networkUp && !permission.denied }

    @ViewBuilder private var noTvRow: some View {
        if model.cast.searching {
            HStack(spacing: 12) {
                ProgressView()
                Text("正在搜索同一网络里的电视…").foregroundColor(.secondary)
            }
        } else if nothingFound {
            EmptyState(icon: "tv", title: "没有找到电视", message: "在电视上打开「镜投接收端」，再扫屏幕上的二维码。手机和电视要连在同一个网络。") {
                Button { model.sheet = .scan } label: { BigLabel(title: "扫码添加电视", icon: "qrcode.viewfinder") }
                    .prominentButton().accessibilityIdentifier(ID.scan)
            }
        } else {
            Text("还没有电视").foregroundColor(.secondary)
        }
    }

    /// 和真的电视分开放，一眼分得清哪些是电视。
    private var addSection: some View { Section { addRows } }

    @ViewBuilder private var addRows: some View {
        if !nothingFound {
            Button { model.sheet = .scan } label: { RowLabel(icon: "qrcode.viewfinder", title: "扫码添加电视") }.accessibilityIdentifier(ID.scan)
        }
        Button { model.sheet = .manual } label: { RowLabel(icon: "keyboard", title: "输入电视地址") }.accessibilityIdentifier(ID.manual)
        Button { model.sheet = .findTv } label: { RowLabel(icon: "questionmark.circle", title: "找不到电视？") }.accessibilityIdentifier(ID.find)
    }

    private var tvHeader: some View {
        EndsRow(spacing: 18) {
            Text(model.managing ? "选要删的电视" : "电视").accessibilityAddTraits(.isHeader)
        } tail: {
            Group {
                if model.managing {
                    let all = Set(model.tvs.filter { model.recorded($0) && !model.inUse($0) }.map(\.id))
                    Button(model.picked == all ? "全不选" : "全选") { model.picked = model.picked == all ? [] : all }
                    Button("完成") { withAnimation { model.managing = false; model.picked = [] } }
                } else {
                    if model.cast.searching {
                        ProgressView().accessibilityLabel("正在搜索")
                    } else {
                        Button("搜索") { model.cast.search() }.disabled(!model.networkUp).accessibilityIdentifier(ID.search)
                    }
                    if model.hasRecords, !model.busy { Button("编辑") { withAnimation { model.manage() } }.accessibilityIdentifier(ID.edit) }
                }
            }
            .font(.subheadline)
        }
        .textCase(nil)
    }

    // MARK: 投之前

    @ViewBuilder private var setupSections: some View {
        modeSection
        Section {
            if model.cast.canSingleWindow {
                CheckRow(title: "整个屏幕", note: t("手机上看到的都投过去"), on: model.scope == .wholeScreen) { model.choose(scope: .wholeScreen) }
                CheckRow(title: "只投一个 App", note: "弹出的消息不上电视", on: model.scope == .singleWindow) { model.choose(scope: .singleWindow) }
            } else {
                ValueRow(icon: Device.icon, title: "投什么", value: "整个屏幕")
            }
            pictureRow
        } header: {
            if model.cast.canSingleWindow { Text("投什么").textCase(nil) }
        } footer: {
            Text(t((model.cast.canSingleWindow ? "投整个屏幕时，弹出的消息电视上也看得到，锁屏会停。" : "弹出的消息电视上也看得到，锁屏会停。" + model.singleWindowWhyNot)
                + "部分视频 App 不让录屏，投出去是黑屏或没有声音。"))
        }
    }

    private var modeSection: some View {
        Section {
            Picker("模式", selection: Binding(get: { model.settings.mode }, set: { m in model.setting { $0.mode = m } })) {
                ForEach([CastMode.lowLatency, .quality], id: \.self) { Text($0.title).tag($0) }
            }
            .pickerStyle(.segmented).accessibilityIdentifier(ID.mode)
            .listRowBackground(Color.clear).listRowInsets(EdgeInsets())
        } header: { Text("模式").textCase(nil) } footer: {
            Text("\(model.settings.mode.note)。电视遥控器按「确认」也能切换。")
        }
    }

    private var pictureRow: some View {
        Button { model.sheet = .picture } label: {
            let s = model.settings
            OpenRow(icon: "slider.horizontal.3", title: "画面设置", note: "\(String(s.maxHeight))p · \(s.fit.title) · \(s.cropBlackBars ? "自动裁黑边" : "不裁黑边")")
        }
        .accessibilityIdentifier(ID.picture)
    }

    // MARK: 投屏中

    @ViewBuilder private func castingSections(withTvs: Bool) -> some View {
        modeSection
        // 这几行放一组，iPad 横屏时一屏放得下，不会压在停止按钮下面
        Section {
            pictureRow
            if withTvs {
                DisclosureGroup(isExpanded: $showSwitch) {
                    ForEach(Array(model.tvs.enumerated()), id: \.element.id) { TvRow(tv: $1, index: $0) }
                } label: {
                    RowLabel(icon: "tv", title: "换一台电视").accessibilityIdentifier(ID.switchTv)
                }
            }
            if model.snap.phase == .streaming {
                DisclosureGroup(isExpanded: $showDetails) {
                    ForEach(details, id: \.0) { ValueRow(title: $0, value: $1) }
                } label: {
                    RowLabel(icon: "waveform.path.ecg", title: "连接详情", note: detailsSummary).accessibilityIdentifier(ID.details)
                }
            }
        }
        if withTvs, showSwitch { addSection }
        // 苹果不让 App 替用户改音量，只能把系统的音量条摆在这里
        if model.snap.phase == .streaming, model.snap.settings.sendAudio {
            Section {
                HStack(spacing: 12) {
                    Image(systemName: "speaker.wave.2").foregroundColor(.secondary).accessibilityHidden(true)
                    VolumeBar().frame(height: 34).accessibilityLabel(t("手机音量"))
                }
            } footer: { Text(t("手机自己也在响？在这里把它的音量调小。")) }
        }
    }

    private var netWord: String {
        let s = model.snap
        if s.networkSlow { return "网络较差" }
        guard let r = s.rttMs else { return "网络正常" }
        return r < 50 ? "网络良好" : r < 150 ? "网络一般" : "网络较差"
    }

    private var detailsSummary: String {
        let s = model.snap
        return [s.fps.map { "\($0) 帧" }, s.rttMs.map { "来回 \($0) 毫秒" }, netWord].compactMap { $0 }.joined(separator: " · ")
    }

    private var details: [(String, String)] {
        let s = model.snap
        var rows: [(String, String)] = []
        if let w = s.videoWidth, let h = s.videoHeight { rows.append(("画面", "\(w) × \(h)" + (s.fps.map { " · \($0) 帧" } ?? ""))) }
        if let b = s.bitrateKbps { rows.append(("每秒送出", String(format: "%.1f 兆", Double(b) / 1000))) }
        if let r = s.rttMs { rows.append(("网络来回", "\(r) 毫秒")) }
        if let l = s.latencyMs { rows.append(("画面晚多少", "约 \(l) 毫秒")) }
        if let d = s.dropped { rows.append(("丢掉的画面", "\(d) 帧")) }
        if let p = s.pipeline { rows.append(("电视播放", p == "codec" ? "兼容播放（最高 30 帧）" : "正常")) }
        return rows
    }
}

// MARK: 零件

private struct TvRow: View {
    @EnvironmentObject private var model: AppModel
    var tv: TvRecord
    var index: Int
    @Environment(\.sizeCategory) private var category

    var body: some View {
        // 字特别大时让出装饰图标，名字先截好、不限行数：一行只有三四个字，让系统从中间截会截到短号
        let huge = category.isAccessibilityCategory
        let current = model.busy && tv.id == model.snap.tv?.id
        let target = model.busy && tv.id == model.snap.switchingTo?.id
        let on = model.managing ? model.picked.contains(tv.id) : !model.busy && tv.id == model.cast.selectedTvId
        HStack(spacing: 12) {
            Button { model.tapTv(tv) } label: {
                HStack(spacing: 12) {
                    if model.managing {
                        Image(systemName: on ? "checkmark.circle.fill" : "circle").font(.title3)
                            .foregroundColor(on ? Brand.accent : Color(.tertiaryLabel)).opacity(model.recorded(tv) ? 1 : 0.35)
                    }
                    if !huge { Image(systemName: "tv").foregroundColor(on || current ? Brand.accent : .secondary).frame(minWidth: 28) }
                    VStack(alignment: .leading, spacing: 2) {
                        Text(huge ? tv.shown.fitted(14) : tv.showName).foregroundColor(.primary).lineLimit(huge ? nil : 2).truncationMode(.middle).multilineTextAlignment(.leading)
                        if let s = subtitle(current: current, target: target) { Text(s).font(.footnote).foregroundColor(.secondary).multilineTextAlignment(.leading) }
                    }
                    Spacer(minLength: 0)
                    if on, !model.managing { Image(systemName: "checkmark").font(.body.weight(.semibold)).foregroundColor(Brand.accent) }
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.borderless).disabled(current || target)
            .accessibilityLabel([tv.showName, subtitle(current: current, target: target)].compactMap { $0 }.joined(separator: "，"))
            .accessibilityAddTraits(on ? [.isButton, .isSelected] : .isButton)
            .accessibilityIdentifier(ID.tv(index))
            if !model.managing {
                Button { model.sheet = .tvInfo(tv.id) } label: { Image(systemName: "info.circle").font(.title3) }
                    .buttonStyle(.borderless).accessibilityLabel("\(q(tv))的详情").accessibilityIdentifier(ID.info(index))
            }
        }
        .contextMenu {
            if !model.managing {
                Button { model.fromMenu(.tvInfo(tv.id), tv) } label: { Label("详情", systemImage: "info.circle") }
                Button { model.fromMenu(.rename(tv.id), tv) } label: { Label("改名", systemImage: "pencil") }
                if model.recorded(tv), !model.busy {
                    Button { withAnimation { model.manage(starting: tv) } } label: { Label("选几台一起删", systemImage: "checklist") }
                }
                if model.recorded(tv), !model.inUse(tv) {
                    Button(role: .destructive) { withAnimation { model.remove([tv.id]) } } label: { Label("删除", systemImage: "trash") }
                }
            }
        }
    }

    private func subtitle(current: Bool, target: Bool) -> String? {
        if model.managing, !model.recorded(tv) { return "只是搜到的，没有记录，不用删" }
        if target { return "切换中" }
        if current {
            switch model.snap.phase {
            case .streaming: return "正在投"
            case .reconnecting: return "正在重连"
            default: return "正在连接"
            }
        }
        return model.state(of: tv)?.0
    }
}

private struct SwitchNotice: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        let s = model.snap
        let y = s.switchingTo.map(q) ?? "电视", x = s.tv.map(q) ?? "电视"
        let confirm = s.stuck == .needConfirm || s.stuck == .firstVisit
        Notice(tone: .warn, icon: "rectangle.2.swap", title: title(y, confirm: confirm, s.stuck),
               message: s.phase == .reconnecting ? "\(x)的连接断了，正在重连；同时在切换到\(y)" : "\(x)上的画面会继续，直到\(y)接上",
               extra: nil, onClose: nil) {
            Button("取消切换") { model.cancelSwitch() }
            if s.stuck == .firstVisit || s.stuck == .firstScan { Button("去扫码") { model.sheet = .scan } }
        }
    }

    private func title(_ y: String, confirm: Bool, _ h: Hint?) -> String {
        if confirm { return "请在\(y)上按「确认」键" }
        switch h {
        case .busy, .firstBusy: return "\(y)正在处理别的请求"
        case .firstScan: return "请扫一下\(y)上的码"
        case .unreachable: return "暂时连不上\(y)，正在重试"
        default: return "正在切换到\(y)…"
        }
    }
}

private struct EndingNotice: View {
    @EnvironmentObject private var model: AppModel
    var ending: Ending

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { time in
            let left = ending.retryAt.map { Int(ceil($0.timeIntervalSince(time.date))) } ?? 0
            Notice(tone: ending.tone, icon: ending.icon, title: ending.title, message: ending.body,
                   extra: left > 0 ? ending.retryText(left) : nil, onClose: { model.dismissEnding() }) {
                if let a = ending.action {
                    switch a.action {
                    case .again, .use720:
                        StartButton(big: false, before: { if a.action == .use720 { model.setting { $0.maxHeight = 720 } } }) { Text(a.title) }
                    case .scan: Button(a.title) { model.sheet = .scan }
                    case .manual: Button(a.title) { model.sheet = .manual }
                    case .help: Button(a.title) { model.sheet = .help }
                    }
                }
            }
        }
    }
}

/// 任何一个「开始」按钮：第一次先看说明；之后 iOS 27 起弹系统选择器，之前直接点到系统的直播按钮。
struct StartButton<Label: View>: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var permission: LocalNetworkPermission
    @EnvironmentObject private var notices: NoticePermission
    var big = true
    var before: () -> Void = {}
    @ViewBuilder var label: Label

    var body: some View {
        if permission.denied {
            // 直播扩展里问不了这个权限，不先开好，点了系统的框也只会白等
            button { model.ask = .localNetwork }
        } else if model.startMethod == .broadcastButton, !model.needsStartGuide, !notices.shouldAsk {
            BroadcastButton(accessibilityLabel: "开始投屏" + (model.selected.map { "到\($0.showName)" } ?? ""), identifier: ID.start,
                            willStart: { before(); model.start() }) { button {} }
        } else {
            button { before(); model.beginStart() }
        }
    }

    @ViewBuilder private func button(_ go: @escaping () -> Void) -> some View {
        if big {
            Button(action: go) { label }.prominentButton().accessibilityIdentifier(ID.start)
        } else {
            Button(action: go) { label }.buttonStyle(.bordered)
        }
    }
}

/// 固定在底部的主按钮，上面是刚做完的事的回话。
struct Dock: View {
    @EnvironmentObject private var model: AppModel
    /// 选电视删除时，这里换成删除按钮；两栏时删除按钮在左栏。
    var deletes: Bool

    struct Bar<Content: View>: View {
        @ViewBuilder var content: Content
        var body: some View {
            VStack(spacing: 8) { content }
                .frame(maxWidth: 480).padding(.horizontal, 20).padding(.vertical, 10).frame(maxWidth: .infinity)
        }
    }

    var body: some View {
        Bar {
            if let s = model.snack {
                SnackView(snack: s) { withAnimation { model.undoRemove() } }
                    .transition(.move(edge: .bottom).combined(with: .opacity))
                    .task(id: s.id) {
                        try? await Task.sleep(nanoseconds: UInt64(s.seconds * 1_000_000_000))
                        if !Task.isCancelled, model.snack?.id == s.id { model.snack = nil }
                    }
            }
            if deletes, model.managing {
                DeleteButton()
            } else {
                button
            }
        }
        .animation(.default, value: model.snack)
    }

    @ViewBuilder private var button: some View {
        switch model.snap.phase {
        case .streaming, .reconnecting:
            Button { model.stop() } label: { BigLabel(title: "停止投屏", icon: "stop.fill", color: .white) }
                .prominentButton(.red).accessibilityIdentifier(ID.stop)
        case .connecting, .waitingConfirm:
            Button { model.stop() } label: { BigLabel(title: "取消", color: .primary) }.quietButton().accessibilityIdentifier(ID.cancel)
        case .idle, .ended, .denied:
            if let tv = model.selected {
                if model.awaitingSystem, model.startMethod == .contentPicker {
                    Button {} label: { BigLabel(title: model.awaitingText, color: .secondary) }.buttonStyle(WaitingButtonStyle()).disabled(true)
                } else {
                    StartButton { BigLabel(title: model.startTitle, name: tv.shown, icon: "play.fill") }
                }
            } else {
                Button {} label: { BigLabel(title: "开始投屏", icon: "play.fill", color: .secondary) }
                    .buttonStyle(WaitingButtonStyle()).disabled(true).accessibilityHint(model.nextStep).accessibilityIdentifier(ID.start)
            }
        }
    }
}

private struct DeleteButton: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        let n = model.picked.count
        Button { model.ask = .delete(model.picked) } label: {
            BigLabel(title: n == 0 ? "先勾上要删的电视" : "删除（\(n)）", icon: n == 0 ? nil : "trash", color: n == 0 ? .secondary : .red)
        }
        .quietButton().disabled(n == 0).accessibilityIdentifier(ID.delete)
    }
}
