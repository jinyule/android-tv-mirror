import MirrorKit
import SwiftUI

struct HomeView: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var permission: LocalNetworkPermission
    @State private var showDetails: Bool
    @State private var showSwitch: Bool

    init(details: Bool = false, switching: Bool = false) {
        _showDetails = State(initialValue: details)
        _showSwitch = State(initialValue: switching)
    }

    var body: some View {
        GeometryReader { g in
            let twoColumns = g.size.width >= 900 || (g.size.height < 480 && g.size.width >= 640)
            VStack(spacing: 0) {
                header
                if twoColumns {
                    HStack(spacing: 0) {
                        VStack(spacing: 0) {
                            list(wide: true) { statusSection; if model.busy { tipsSection } }
                            Dock()
                        }
                        .frame(width: min(480, g.size.width * 0.44))
                        list(wide: true) {
                            if model.busy {
                                modeSection
                                pictureSection
                                volumeSection
                                switchSection(alwaysOpen: true)
                                detailsSection
                            } else {
                                tvSection
                                scopeSection
                                modeSection
                                pictureSection
                                tipsSection
                            }
                        }
                    }
                } else {
                    list(wide: false) {
                        statusSection
                        if model.busy {
                            modeSection
                            pictureSection
                            volumeSection
                            switchSection(alwaysOpen: false)
                            detailsSection
                        } else {
                            tvSection
                            scopeSection
                            modeSection
                            pictureSection
                        }
                        tipsSection
                    }
                    .frame(maxWidth: Metrics.columnMax)
                    .safeAreaInset(edge: .bottom, spacing: 0) { Dock().frame(maxWidth: Metrics.columnMax) }
                    .frame(maxWidth: .infinity)
                }
            }
        }
        .background(Palette.bg.ignoresSafeArea())
        .modifier(SheetHost())
        .alert(item: $model.ask, content: alert)
    }

    private func list<C: View>(wide: Bool, @ViewBuilder _ content: () -> C) -> some View {
        List { content() }
            .listStyle(.insetGrouped)
            .environment(\.defaultMinListRowHeight, 1)
            .environment(\.defaultMinListHeaderHeight, 1)
            .modifier(ClearList())
    }

    // MARK: 顶栏

    private var header: some View {
        HStack(spacing: 10) {
            BrandMark(size: 26)
            Text("镜投").tracking(4).jt(18, .semibold, limit: 1.6).foregroundColor(Palette.text1).accessibilityAddTraits(.isHeader)
            Spacer()
            iconButton("questionmark.circle", "使用提示") { model.sheet = .help }
            iconButton("gearshape", "设置") { model.sheet = .settings }
        }
        .padding(.leading, 22).padding(.trailing, 12)
        .frame(height: 54)
        .clearOfWindowControls()
        .background(Palette.bg)
        .zIndex(1)
    }

    private func iconButton(_ icon: String, _ label: String, _ go: @escaping () -> Void) -> some View {
        Button(action: go) {
            Image(systemName: icon).font(.system(size: 20)).foregroundColor(Palette.text2).frame(width: 46, height: 46)
        }
        .accessibilityLabel(label)
    }

    // MARK: 状态 + 一张说明

    private var statusSection: some View {
        Section {
            ScreenCard(info: model.screenInfo(localNetworkDenied: permission.denied)).plainRow()
            notice
            if model.snap.switchingTo != nil { SwitchCard().plainRow(top: 12) }
            if model.snap.phase == .streaming { castingLines }
        }
    }

    @ViewBuilder private var notice: some View {
        if model.busy { busyNotice } else { restingNotice }
    }

    @ViewBuilder private var busyNotice: some View {
        let s = model.snap
        if s.phase == .connecting || s.phase == .waitingConfirm, let e = s.stuck?.explain {
            NoticeCard(tone: .warn, icon: e.scan ? "qrcode" : "info.circle", title: e.title, message: e.body, extra: nil, onClose: nil) {
                if e.scan { PillButton(title: "去扫码", icon: "qrcode.viewfinder") { model.sheet = .scan } }
            }
            .plainRow(top: 12)
        } else if s.phase == .reconnecting {
            NoticeCard(tone: .warn, icon: "wifi.exclamationmark", title: "连接断了，正在自动重连",
                       message: "通常是 Wi‑Fi 短暂掉线。电视上的画面会先停住，超过 10 秒会回到等待画面；网络恢复后自动重新开始。")
                .plainRow(top: 12)
        } else if let tip = model.tip {
            switch tip {
            case .black:
                NoticeCard(tone: .warn, icon: "eye.slash", title: "电视上是黑的？",
                           message: "这个 App 可能不让录屏，不是镜投坏了。声音可能还在，换个 App 试试。",
                           onClose: { model.hideTip(.black) }).plainRow(top: 12)
            case .slow:
                NoticeCard(tone: .warn, icon: "wifi.exclamationmark", title: "网络有点慢",
                           message: "画面可能会卡。换成 720p 会顺一些，画面没那么清楚。", extra: nil, onClose: nil) {
                    HStack(spacing: 8) {
                        PillButton(title: "改用 720p", primary: true) { model.use720() }
                        PillButton(title: "不用") { model.hideTip(.slow) }
                    }
                }
                .plainRow(top: 12)
            }
        }
    }

    @ViewBuilder private var restingNotice: some View {
        if permission.denied {
            NoticeCard(tone: .error, icon: "wifi.slash", title: "镜投还不能找家里的电视",
                       message: "手机没让镜投用「本地网络」。点「去打开」，把「本地网络」那一项打开，再回来。", extra: nil, onClose: nil) {
                PillButton(title: "去打开", primary: true, icon: "gearshape") { SystemSettings.open() }
            }
            .plainRow(top: 12)
        } else if let e = model.ending {
            EndingCard(ending: e).plainRow(top: 12)
        } else if let l = model.launchNotice {
            launchCard(l).plainRow(top: 12)
        }
    }

    private func launchCard(_ l: LaunchNotice) -> some View {
        let (title, body): (String, String)
        switch l {
        case .notFound(let tv):
            (title, body) = ("没找到\(q(tv))", "看看电视开着没有，和手机是不是连在同一个网络。刚开机的话，等电视开好了再试。")
        case .removed: (title, body) = ("这台电视不在列表里了", "扫一下电视上的二维码加回来，再投一次，就能接着用。")
        case .noTv: (title, body) = ("还没有投过电视", "先添加电视。投过一次以后，长按图标就能直接投。")
        }
        return NoticeCard(tone: .warn, icon: "tv", title: title, message: body, extra: nil, onClose: { model.launchNotice = nil }) {
            if case .notFound(let tv) = l {
                PillButton(title: "再试一次") { model.launch(tvId: tv.id) }
            } else {
                PillButton(title: "扫码添加电视", icon: "qrcode.viewfinder") { model.sheet = .scan }
            }
        }
    }

    @ViewBuilder private var castingLines: some View {
        if !model.snap.settings.sendAudio {
            line("speaker.slash", "没有声音 · 声音没有打开", "去打开") { model.setting { $0.sendAudio = true } }.plainRow(top: 10)
        }
        if model.snap.pipeline == "codec" {
            line("info.circle", "电视改用了兼容播放，这次最高 30 帧", nil) {}.plainRow(top: 10)
        }
    }

    private func line(_ icon: String, _ text: String, _ button: String?, _ go: @escaping () -> Void) -> some View {
        HStack(spacing: 12) {
            Image(systemName: icon).jt(16, limit: 1.5).foregroundColor(Palette.amberText).accessibilityHidden(true)
            Text(text).jt(14).foregroundColor(Palette.text1).fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 4)
            if let button {
                Button(action: go) { Text(button).jt(14, .semibold).foregroundColor(Palette.amberText).frame(minWidth: 44, minHeight: 44) }
                    .buttonStyle(.borderless)
            }
        }
        .padding(.leading, 14).padding(.trailing, 10).padding(.vertical, button == nil ? 13 : 2)
        .card()
    }

    // MARK: 电视

    private var tvSection: some View {
        Section {
            ForEach(model.tvs) { tv in
                TvRow(tv: tv).cardRow()
                    .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                        if !model.managing, tv.recorded, !model.inUse(tv) {
                            // 只写字：带图标时新系统把字放到图标下面，灰得看不清
                            Button("删除") { model.remove([tv.id]) }.tint(Palette.red)
                        }
                    }
            }
            if !model.managing { addRows }
        } header: { tvHeader }
    }

    @ViewBuilder private var addRows: some View {
        if model.tvs.isEmpty, !model.cast.searching {
            if model.networkUp {
                FindTvSteps().padding(16).cardRow()
            } else {
                Text("没有连接 Wi‑Fi，搜不到电视。").jt(14).foregroundColor(Palette.text2).padding(16).cardRow()
            }
        } else {
            if model.tvs.isEmpty {
                HStack(spacing: 12) {
                    ProgressView()
                    Text("正在搜索同一网络里的电视…").jt(14).foregroundColor(Palette.text2)
                }
                .padding(16).cardRow()
            }
            Button { model.sheet = .findTv } label: {
                RowBody(icon: "questionmark.circle", title: "找不到电视？", subtitle: Text("扫电视上的码，或者对一下网络"), dashed: true) { Chevron() }
            }
            .buttonStyle(RowPress()).cardRow()
        }
        Button { model.sheet = .manual } label: {
            RowBody(icon: "plus", title: "输入电视地址", subtitle: Text("扫不了码、也搜不到时用"), dashed: true) { Chevron() }
        }
        .buttonStyle(RowPress()).cardRow()
    }

    private var tvHeader: some View {
        ViewThatFitsCompat {
            HStack(spacing: 12) { tvHeaderLeft; Spacer(minLength: 8); tvHeaderRight }
        } fallback: {
            VStack(alignment: .leading, spacing: 4) { tvHeaderLeft; tvHeaderRight }
        }
        .headerRow()
    }

    private var tvHeaderLeft: some View {
        HStack(spacing: 12) {
            Text(model.managing ? "选要删的电视" : "电视").jt(14, .semibold).foregroundColor(Palette.text2).lineLimit(1).fixedSize()
                .accessibilityAddTraits(.isHeader)
            if !model.managing, model.hasRecords { link("管理") { withAnimation { model.manage() } } }
        }
    }

    @ViewBuilder private var tvHeaderRight: some View {
        if model.managing {
            let all = Set(model.tvs.filter { $0.recorded && !model.inUse($0) }.map(\.id))
            HStack(spacing: 18) {
                link(model.picked == all ? "全不选" : "全选") { model.picked = model.picked == all ? [] : all }
                link("完成") { withAnimation { model.managing = false; model.picked = [] } }
            }
        } else {
            HStack(spacing: 18) {
                link(model.cast.searching ? "正在搜索…" : "搜索", icon: "arrow.clockwise", off: model.cast.searching || !model.networkUp) {
                    model.cast.search()
                }
                link("扫码", icon: "qrcode.viewfinder") { model.sheet = .scan }
            }
        }
    }

    private func link(_ title: String, icon: String? = nil, off: Bool = false, _ go: @escaping () -> Void) -> some View {
        Button(action: go) {
            HStack(spacing: 5) {
                if let icon { Image(systemName: icon).jt(13, .semibold) }
                Text(title).jt(14, .semibold).lineLimit(1).fixedSize()
            }
            .foregroundColor(off ? Palette.text3 : Palette.amberText).frame(minHeight: Metrics.touch).contentShape(Rectangle())
        }
        .buttonStyle(.borderless).disabled(off)
    }

    // MARK: 投什么

    private var scopeSection: some View {
        Section {
            ScopeCard(icon: Device.isPad ? "ipad" : "iphone", title: "整个屏幕", lines: ["手机上看到的都投过去", "弹出的消息也看得到，锁屏会停"],
                      on: model.scope == .wholeScreen || !model.cast.canSingleWindow, choosable: model.cast.canSingleWindow) {
                model.choose(scope: .wholeScreen)
            }
            .plainRow()
            if model.cast.canSingleWindow {
                ScopeCard(icon: "macwindow", title: "只投一个 App", lines: ["只把你挑的那个 App 送上电视", "弹出的消息不上电视"],
                          on: model.scope == .singleWindow, choosable: true) { model.choose(scope: .singleWindow) }
                    .plainRow(top: 10)
            } else {
                Footnote(icon: "info.circle", text: model.singleWindowWhyNot).plainRow(top: 10)
            }
        } header: { SectionTitle(title: "投什么").headerRow() }
    }

    // MARK: 模式、画面设置

    private var modeSection: some View {
        Section {
            ModePicker().plainRow()
        } header: { SectionTitle(title: "模式", note: "电视遥控器按「确认」也能切换").headerRow() }
    }

    private var pictureSection: some View {
        Section {
            Button { model.sheet = .picture } label: {
                let s = model.settings
                RowBody(icon: "slider.horizontal.3", title: "画面设置",
                        subtitle: Text(verbatim: "\(s.maxHeight)p · \(s.fit.title) · \(s.cropBlackBars ? "自动裁黑边" : "不裁黑边")")) { Chevron() }
            }
            .buttonStyle(RowPress()).cardRow()
        }
    }

    // MARK: 投屏中：音量、换电视、详情

    /// 苹果不让 App 替用户改音量，只能把系统的音量条摆在这里。
    @ViewBuilder private var volumeSection: some View {
        if model.snap.phase == .streaming, model.snap.settings.sendAudio {
            Section {
                VStack(alignment: .leading, spacing: 10) {
                    HStack(alignment: .firstTextBaseline, spacing: 10) {
                        Image(systemName: "speaker.wave.2").jt(16, limit: 1.5).foregroundColor(Palette.text2).accessibilityHidden(true)
                        Text(t("手机自己也在响？在这里把它的音量调小")).jt(14).foregroundColor(Palette.text1)
                    }
                    VolumeBar().frame(height: 34).accessibilityLabel(t("手机音量"))
                }
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 14).padding(.vertical, 12).cardRow()
            }
        }
    }

    private func switchSection(alwaysOpen: Bool) -> some View {
        let open = alwaysOpen || showSwitch
        return Section {
            if !alwaysOpen {
                Button { withAnimation { showSwitch.toggle() } } label: {
                    RowBody(icon: "tv", title: "换一台电视",
                            subtitle: Text(open ? "点一台电视，确认后切换过去" : "附近和最近用过的 \(model.tvs.count) 台")) { Chevron(open: open) }
                }
                .buttonStyle(RowPress()).cardRow()
                .accessibilityValue(open ? "已展开" : "已收起")
            }
            if open {
                ForEach(model.tvs) { TvRow(tv: $0).cardRow() }
                addRows
            }
        } header: {
            HStack {
                SectionTitle(title: alwaysOpen ? "换一台电视" : "电视")
                if open {
                    link("搜索", icon: "arrow.clockwise", off: model.cast.searching) { model.cast.search() }
                    link("扫码", icon: "qrcode.viewfinder") { model.sheet = .scan }
                }
            }
            .headerRow()
        }
    }

    @ViewBuilder private var detailsSection: some View {
        if model.snap.phase == .streaming {
            Section {
                Button { withAnimation { showDetails.toggle() } } label: {
                    RowBody(icon: "waveform.path.ecg", title: "连接详情", subtitle: Text(detailsSummary), titleLines: 1) { Chevron(open: showDetails) }
                }
                .buttonStyle(RowPress()).cardRow()
                .accessibilityValue(showDetails ? "已展开" : "已收起")
                if showDetails {
                    ForEach(details, id: \.0) { k, v in
                        HStack(alignment: .firstTextBaseline) {
                            Text(k).foregroundColor(Palette.text2)
                            Spacer(minLength: 12)
                            Text(v).foregroundColor(Palette.text1).multilineTextAlignment(.trailing)
                        }
                        .jt(14, digits: true).padding(.horizontal, 16).padding(.vertical, 11).cardRow()
                        .accessibilityElement(children: .combine)
                    }
                }
            }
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

    // MARK: 页面底部提示

    private var tipsSection: some View {
        Section {
            if model.snap.phase == .streaming || model.snap.phase == .reconnecting {
                Footnote(icon: "lock", text: model.snap.scope == .singleWindow
                    ? "看的时候别锁屏，锁屏后电视上就没有画面了。"
                    : "锁屏后电视上就没有画面了\(model.survivesSwitching ? "；切到别的 App 不会断" : "")。手机上弹出的通知，电视上也看得到。").plainRow()
            } else if !model.busy {
                Footnote(icon: "info.circle", text: "部分视频 App 不让录屏，投出去是黑屏或没有声音。").plainRow()
            }
        }
    }

    // MARK: 再确认一次

    private func alert(_ ask: Ask) -> Alert {
        switch ask {
        case .switchTv(let tv):
            let s = model.snap
            let now = s.tv.map(q) ?? "电视"
            let title: String, body: String, go: String
            if let z = s.switchingTo {
                (title, body, go) = ("改为切换到\(q(tv))？", "正在切换到\(q(z))，确认后放弃它，改连\(q(tv))；\(now)上的画面会继续。", "切换")
            } else if s.phase == .connecting || s.phase == .waitingConfirm {
                (title, body, go) = ("改为投到\(q(tv))？", "正在连接\(now)，还没有画面。改投后不再连\(now)。", "改投")
            } else {
                (title, body, go) = ("正在投屏到\(now)，切换到\(q(tv))？", "\(q(tv))接上之前，\(now)上的画面会继续；接上后\(now)立即断开。", "切换")
            }
            return Alert(title: Text(title), message: Text(body), primaryButton: .default(Text(go)) { model.confirmSwitch(tv) },
                         secondaryButton: .cancel(Text("取消")))
        case .localNetwork:
            return Alert(title: Text("先允许镜投找家里的电视"),
                         message: Text("没有「本地网络」这一项，镜投连不上电视。点「去打开」，把「本地网络」打开，再回来点开始。"),
                         primaryButton: .default(Text("去打开")) { SystemSettings.open() }, secondaryButton: .cancel(Text("先不投")))
        case .delete(let ids):
            let gone = model.tvs.filter { ids.contains($0.id) }
            let title: String
            switch gone.count {
            case 0, 1: title = "删除\(gone.first.map(q) ?? "")？"
            case 2: title = "删除\(q(gone[0]))和\(q(gone[1]))？"
            default: title = "删除\(q(gone[0]))\(q(gone[1]))等 \(gone.count) 台电视？"
            }
            return Alert(title: Text(title), message: Text("起的名字会一起删掉。以后要投，重新搜索或扫码就行，电视上可能要再确认一次。"),
                         primaryButton: .destructive(Text("删除")) { withAnimation { model.remove(ids) } },
                         secondaryButton: .cancel(Text("先不删")))
        }
    }
}

// MARK: 零件

private struct TvRow: View {
    @EnvironmentObject private var model: AppModel
    var tv: TvRecord
    @Environment(\.sizeCategory) private var category

    var body: some View {
        let current = model.busy && tv.id == model.snap.tv?.id
        let target = model.busy && tv.id == model.snap.switchingTo?.id
        let on = model.managing ? model.picked.contains(tv.id) : !model.busy && tv.id == model.cast.selectedTvId
        HStack(spacing: 0) {
            if model.managing { CheckDot(on: on, square: true).opacity(tv.recorded ? 1 : 0.35).padding(.leading, 14) }
            Button { model.tapTv(tv) } label: {
                RowBody(icon: "tv", title: tv.showName, subtitle: subtitle(current: current || target), active: on || current) {
                    if current { Tag(text: currentWord) } else if target { Tag(text: "切换中") } else if model.busy { Chevron() }
                }
            }
            .buttonStyle(RowPress()).disabled(current || target)
            .accessibilityLabel(spoken(current: current))
            .accessibilityAddTraits(on ? .isSelected : [])
            .accessibilityAction(named: "起名字") { if tv.recorded { model.sheet = .rename(tv.id) } }
            .accessibilityAction(named: "删除") { model.remove([tv.id]) }
            if !model.managing, !model.busy {
                if tv.recorded || on, category < .accessibilityLarge {
                    Button { model.sheet = .rename(tv.id) } label: {
                        Image(systemName: "pencil").font(.system(size: 17)).foregroundColor(Palette.amberText).frame(width: 44, height: 50)
                    }
                    .buttonStyle(.borderless).accessibilityLabel("给\(q(tv))起名字")
                }
                Button { model.tapTv(tv) } label: { CheckDot(on: on).padding(.leading, 4).padding(.trailing, 14).frame(height: 50) }
                    .buttonStyle(.borderless).accessibilityHidden(true)
            }
        }
        .contextMenu {
            if !model.busy, !model.managing {
                Button { model.sheet = .rename(tv.id) } label: { Label("起名字", systemImage: "pencil") }
                if tv.recorded {
                    Button { withAnimation { model.manage(starting: tv) } } label: { Label("多选", systemImage: "checklist") }
                    Button(role: .destructive) { withAnimation { model.remove([tv.id]) } } label: { Label("删除", systemImage: "trash") }
                }
            }
        }
    }

    private var currentWord: String {
        switch model.snap.phase {
        case .streaming: return "正在投"
        case .reconnecting: return "正在重连"
        default: return "正在连接"
        }
    }

    private func subtitle(current: Bool) -> Text {
        if model.managing, !tv.recorded { return Text("只是搜到的，没有记录，不用删") }
        // 起过名的写电视上显示的原名，好对照；地址只在没有名字可对时才有用
        let base = Text(verbatim: tv.renamed ? "原名 " + tv.originalName : tv.host)
        guard !current, let (word, strong) = model.state(of: tv) else { return base }
        if tv.showName == tv.host { return Text(word).foregroundColor(strong ? Palette.amberText : Palette.text2) }
        return Text(word).foregroundColor(strong ? Palette.amberText : Palette.text2) + Text(" · ") + base
    }

    private func spoken(current: Bool) -> String {
        [tv.showName, current ? currentWord : model.state(of: tv)?.0].compactMap { $0 }.joined(separator: "，")
    }
}

private struct ScopeCard: View {
    var icon: String
    var title: String
    var lines: [String]
    var on: Bool
    var choosable: Bool
    var tap: () -> Void

    var body: some View {
        if choosable {
            Button(action: tap) { content }.buttonStyle(PressScale()).accessibilityAddTraits(on ? .isSelected : [])
        } else {
            content.accessibilityElement(children: .combine)
        }
    }

    private var content: some View {
        HStack(alignment: .top, spacing: 14) {
            Image(systemName: icon).font(.system(size: 18)).foregroundColor(on ? Palette.amberText : Palette.text2)
                .frame(width: 38, height: 38)
                .background(RoundedRectangle(cornerRadius: 10, style: .continuous).fill(on ? Palette.amberSoft : Palette.surface2))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 4) {
                Text(title).jt(16, .semibold).foregroundColor(Palette.text1)
                ForEach(lines, id: \.self) { Text(t($0)).jt(13.5).foregroundColor(Palette.text2) }
            }
            .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
            if choosable { CheckDot(on: on) }
        }
        .padding(14)
        .card(on ? Palette.amberSoft : Palette.surface1, line: on ? Palette.amberLine : Palette.line)
        .contentShape(Rectangle())
    }
}

private struct ModePicker: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.sizeCategory) private var category

    var body: some View {
        if category.isAccessibilityCategory {
            VStack(spacing: 10) { cards }
        } else {
            HStack(spacing: 10) { cards }
        }
    }

    private var cards: some View {
        ForEach([CastMode.lowLatency, .quality], id: \.self) { m in
            let on = model.settings.mode == m
            Button { model.setting { $0.mode = m } } label: {
                VStack(alignment: .leading, spacing: 7) {
                    HStack {
                        Image(systemName: m.icon).font(.system(size: 20)).foregroundColor(on ? Palette.amberText : Palette.text2)
                        Spacer()
                        if on { CheckDot(on: true) }
                    }
                    .frame(height: 24)
                    Text(m.title).jt(17, .semibold).foregroundColor(Palette.text1)
                    Text(m.note).jt(13).foregroundColor(Palette.text2).fixedSize(horizontal: false, vertical: true)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(14)
                .card(on ? Palette.amberSoft : Palette.surface1, line: on ? Palette.amberLine : Palette.line)
                .contentShape(Rectangle())
            }
            .buttonStyle(PressScale())
            .accessibilityElement(children: .combine)
            .accessibilityAddTraits(on ? [.isButton, .isSelected] : .isButton)
        }
    }
}

private struct SwitchCard: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        let s = model.snap
        let y = s.switchingTo.map(q) ?? "电视"
        let x = s.tv.map(q) ?? "电视"
        let confirm = s.stuck == .needConfirm || s.stuck == .firstVisit
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Circle().fill(Palette.amberText).frame(width: 7, height: 7)
                Text(confirm ? "等对方电视确认" : "正在切换").jt(13, .semibold).foregroundColor(Palette.amberText)
                Spacer()
                ProgressView()
            }
            Text(title(y, confirm: confirm, s.stuck)).jt(16, .semibold).foregroundColor(Palette.text1)
            Text(s.phase == .reconnecting ? "\(x)的连接断了，正在重连；同时在切换到\(y)" : "\(x)上的画面会继续，直到\(y)接上")
                .jt(13.5).foregroundColor(Palette.text2)
            HStack(spacing: 8) {
                PillButton(title: "取消切换") { model.cancelSwitch() }
                if s.stuck == .firstVisit || s.stuck == .firstScan {
                    PillButton(title: "去扫码", icon: "qrcode.viewfinder") { model.sheet = .scan }
                }
            }
        }
        .fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(14)
        .card(line: Palette.amberLine)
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

private struct EndingCard: View {
    @EnvironmentObject private var model: AppModel
    var ending: Ending

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { time in
            let left = ending.retryAt.map { Int(ceil($0.timeIntervalSince(time.date))) } ?? 0
            NoticeCard(tone: ending.tone, icon: ending.icon, title: ending.title, message: ending.body,
                       extra: left > 0 ? ending.retryText(left) : nil, onClose: { model.dismissEnding() }) {
                if let a = ending.action {
                    switch a.action {
                    case .again, .use720: StartButton(before: { if a.action == .use720 { model.setting { $0.maxHeight = 720 } } }) { pill(a.title) }
                    case .scan: PillButton(title: a.title, icon: "qrcode.viewfinder") { model.sheet = .scan }
                    case .manual: PillButton(title: a.title) { model.sheet = .manual }
                    case .help: PillButton(title: a.title) { model.sheet = .help }
                    }
                }
            }
        }
    }

    private func pill(_ title: String) -> some View {
        Text(title).jt(14, .semibold).foregroundColor(Palette.amberText)
            .padding(.horizontal, 16).padding(.vertical, 10).frame(minHeight: Metrics.touch)
            .background(RoundedRectangle(cornerRadius: 22, style: .continuous).fill(Palette.surface2))
    }
}

/// 任何一个「开始」按钮：第一次先看说明；之后 iOS 27 起弹系统选择器，之前直接点到系统的直播按钮。
struct StartButton<Label: View>: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var permission: LocalNetworkPermission
    @EnvironmentObject private var notices: NoticePermission
    var before: () -> Void = {}
    @ViewBuilder var label: Label

    var body: some View {
        if permission.denied {
            // 直播扩展里问不了这个权限，不先开好，点了系统的框也只会白等
            Button { model.ask = .localNetwork } label: { label }.buttonStyle(PressScale())
        } else if model.needsStartGuide {
            Button { before(); guide() } label: { label }.buttonStyle(PressScale())
        } else if model.startMethod == .broadcastButton {
            BroadcastButton(accessibilityLabel: "开始投屏" + (model.selected.map { "到\($0.showName)" } ?? ""),
                            willStart: { before(); model.start() }) { label }
        } else {
            Button { before(); model.start() } label: { label }.buttonStyle(PressScale())
        }
    }

    /// 和安卓一样，第一次开始前顺带问一次能不能发通知；答什么都接着投。
    private func guide() {
        Task {
            await notices.askOnce()
            if !model.busy { model.sheet = .startGuide }
        }
    }
}

/// 固定在底部的主按钮，上面叠着轻提示。
struct Dock: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        VStack(spacing: 8) {
            if let s = model.snack {
                SnackView(snack: s) { withAnimation { model.undoRemove() } }
                    .transition(.move(edge: .bottom).combined(with: .opacity))
                    .task(id: s.id) {
                        try? await Task.sleep(nanoseconds: UInt64(s.seconds * 1_000_000_000))
                        if !Task.isCancelled, model.snack?.id == s.id { model.snack = nil }
                    }
            }
            if !model.managing, !model.dockNote.isEmpty {
                Text(model.dockNote).jt(13, limit: 1.6).foregroundColor(Palette.text3).multilineTextAlignment(.center)
            }
            button
        }
        .animation(.easeOut(duration: 0.2), value: model.snack)
        .padding(.horizontal, 20).padding(.top, 22).padding(.bottom, 14)
        .frame(maxWidth: .infinity)
        .background(
            // 上面一小条渐隐，说明文字和按钮底下全是实底，列表滚过去也不会叠字
            VStack(spacing: 0) {
                LinearGradient(colors: [Palette.bg.opacity(0), Palette.bg], startPoint: .top, endPoint: .bottom).frame(height: 20)
                Palette.bg
            }
            .ignoresSafeArea()
        )
    }

    @ViewBuilder private var button: some View {
        switch model.snap.phase {
        case .streaming, .reconnecting:
            Button { model.stop() } label: { CtaLabel(title: "停止投屏", icon: "stop.fill", kind: .stop) }.buttonStyle(PressScale())
        case .connecting, .waitingConfirm:
            Button { model.stop() } label: { CtaLabel(title: "取消", kind: .ghost) }.buttonStyle(PressScale())
        case .idle, .ended, .denied:
            if model.managing {
                Button { model.ask = .delete(model.picked) } label: {
                    CtaLabel(title: model.picked.isEmpty ? "先勾上要删的电视" : "删除（\(model.picked.count)）",
                             icon: model.picked.isEmpty ? nil : "trash", kind: model.picked.isEmpty ? .disabled : .stop)
                }
                .buttonStyle(PressScale()).disabled(model.picked.isEmpty)
            } else if let tv = model.selected {
                if model.awaitingSystem, model.startMethod == .contentPicker {
                    CtaLabel(title: "等你在系统的框里点开始", kind: .waiting)
                } else {
                    StartButton {
                        CtaLabel(title: model.ending?.failed == true ? "重新连接" : "开始投屏", name: tv.showName, icon: "play.fill")
                    }
                }
            } else {
                CtaLabel(title: "开始投屏", icon: "play.fill", kind: .disabled)
                    .accessibilityElement(children: .combine).accessibilityAddTraits(.isButton).accessibilityHint(model.dockNote)
            }
        }
    }
}

// MARK: 列表外观

struct RowPress: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.background(configuration.isPressed ? Palette.surface2 : .clear)
    }
}

private struct ClearList: ViewModifier {
    init() {
        // iOS 15 的列表底色只能这样去掉，而且要赶在列表建出来之前
        if #available(iOS 16, *) {} else { UITableView.appearance().backgroundColor = .clear }
    }

    func body(content: Content) -> some View {
        if #available(iOS 17, *) {
            content.scrollContentBackground(.hidden).listSectionSpacing(14).contentMargins(.top, 6, for: .scrollContent)
        } else if #available(iOS 16, *) {
            // 旧系统的列表顶上自带一大块空白，又没有接口能调，往顶栏底下收一截
            content.scrollContentBackground(.hidden).padding(.top, -12)
        } else {
            content
        }
    }
}

private extension View {
    /// 自己画底的卡片，占满一行、不要列表的底和分隔线。
    func plainRow(top: CGFloat = 0) -> some View {
        padding(.top, top).frame(maxWidth: .infinity, alignment: .leading)
            .listRowInsets(EdgeInsets()).listRowBackground(Color.clear).listRowSeparator(.hidden)
    }

    func cardRow() -> some View {
        frame(maxWidth: .infinity, alignment: .leading)
            .listRowInsets(EdgeInsets()).listRowBackground(Palette.surface1).listRowSeparatorTint(Palette.line2)
    }

    func headerRow() -> some View {
        textCase(nil).padding(.horizontal, 4).padding(.bottom, 6).listRowInsets(EdgeInsets())
    }
}
