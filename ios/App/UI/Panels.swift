import MirrorKit
import SwiftUI

/// 底部面板的骨架：标题、可滚动的内容、底部按钮。
struct Panel<Content: View, Footer: View>: View {
    var title: String
    var lead: String?
    /// 内容不多的面板只占下面这么高；nil 是整页。
    var height: CGFloat?
    @ViewBuilder var content: Content
    @ViewBuilder var footer: Footer
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 0) {
            HStack(alignment: .top) {
                Text(t(title)).jt(20, .semibold, limit: 1.7).foregroundColor(Palette.text1)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
                Spacer(minLength: 8)
                Button { dismiss() } label: {
                    Image(systemName: "xmark").font(.system(size: 13, weight: .bold)).foregroundColor(Palette.text2)
                        .frame(width: 30, height: 30).background(Circle().fill(Palette.surface2))
                        .frame(width: Metrics.touch, height: Metrics.touch)
                }
                .padding(.vertical, -8).padding(.trailing, -8)
                .accessibilityLabel("关闭")
            }
            .padding(.top, 24).padding(.bottom, 10)
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    if let lead { Text(t(lead)).jt(14).foregroundColor(Palette.text2).lineSpacing(3) }
                    content
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.bottom, 20)
            }
            VStack(spacing: 10) { footer }.padding(.bottom, 14)
        }
        .padding(.horizontal, 20)
        .background(Palette.bg.ignoresSafeArea())
        .modifier(Detents(height: height))
    }
}

private struct Detents: ViewModifier {
    var height: CGFloat?
    @Environment(\.sizeCategory) private var category

    func body(content: Content) -> some View {
        if #available(iOS 16, *) {
            // 字放大以后矮面板装不下，直接给整页
            content.presentationDetents(height.map { category > .extraExtraLarge ? [.large] : [.height($0), .large] } ?? [.large])
                .presentationDragIndicator(.visible)
        } else {
            content
        }
    }
}

// MARK: 开始投屏前：系统的框里点哪个

struct StartGuidePanel: View {
    @EnvironmentObject private var model: AppModel

    private var broadcast: Bool { model.startMethod == .broadcastButton }
    private var single: Bool { !broadcast && model.scope == .singleWindow }

    var body: some View {
        Panel(title: broadcast ? "接下来，点「开始直播」" : "接下来，系统会问你投什么",
              lead: broadcast ? "苹果把投屏叫「直播」。放心，画面只送到你家的电视，不会发到网上。"
                              : "这个框是系统弹的，要你同意，镜投才能拿到画面。画面只送到你家的电视，不会发到网上。") {
            SystemBoxArt(broadcast: broadcast, single: single, choosable: model.cast.canSingleWindow)
            VStack(alignment: .leading, spacing: 12) {
                ForEach(Array(steps.enumerated()), id: \.offset) { i, s in
                    HStack(alignment: .firstTextBaseline, spacing: 12) {
                        Text("\(i + 1)").jt(14, .bold, digits: true, limit: 1.6).foregroundColor(Palette.ink)
                            .frame(minWidth: 24, minHeight: 24).background(Circle().fill(Palette.amber))
                        Text(t(s)).jt(16).foregroundColor(Palette.text1).lineSpacing(3)
                    }
                    .accessibilityElement(children: .combine)
                }
            }
            if !single {
                NoticeCard(icon: "bell", title: "弹出的消息，电视上也看得到",
                           message: "投整个屏幕时，手机上看到的都会出现在电视上，包括微信、短信弹出的提醒。怕别人看到，先在控制中心点「专注模式」，打开「勿扰模式」。")
            }
        } footer: {
            if let tv = model.selected {
                if broadcast {
                    BroadcastButton(accessibilityLabel: "开始投屏到\(tv.showName)", willStart: { model.start() }) {
                        CtaLabel(title: "知道了，开始", icon: "play.fill")
                    }
                    .frame(height: Metrics.ctaHeight)
                } else {
                    Button {
                        model.sheet = nil
                        model.start()
                    } label: { CtaLabel(title: "知道了，开始", icon: "play.fill") }
                        .buttonStyle(PressScale())
                }
            } else {
                WideButton(title: "知道了") { model.sheet = nil }
            }
        }
    }

    private var steps: [String] {
        if broadcast {
            return ["屏幕上会弹出一个框，里面选着「镜投」，不用改。", "点「开始直播」。",
                    "倒数 3 秒后，点一下框外面的空白处把它收起来，电视上就有画面了。"]
        }
        if single {
            return ["屏幕上会弹出一个框，让你挑一个 App 的窗口。", "点你想投的那个，再点同意开始。", "电视上就只有它，别的看不到。"]
        }
        return ["屏幕上会弹出一个框，问你要共享什么。", "选整个屏幕，再点同意开始。", "等一会儿，电视上就有画面了。"]
    }
}

/// 系统框的示意图：画得像，但只画要点的那几样。
private struct SystemBoxArt: View {
    var broadcast: Bool
    var single: Bool
    /// 能不能只投一个 App；不能就不画那一项。
    var choosable: Bool

    var body: some View {
        VStack(spacing: 0) {
            if broadcast {
                Text("屏幕直播").font(.system(size: 14, weight: .semibold)).foregroundColor(Palette.text1).padding(.vertical, 12)
                rule
                HStack(spacing: 10) {
                    BrandMark(size: 18).frame(width: 28, height: 28)
                        .background(RoundedRectangle(cornerRadius: 7, style: .continuous).fill(Palette.surface2))
                    Text("镜投").font(.system(size: 14)).foregroundColor(Palette.text1)
                    Spacer()
                    Image(systemName: "checkmark").font(.system(size: 13, weight: .semibold)).foregroundColor(Palette.text2)
                }
                .padding(.horizontal, 16).padding(.vertical, 9)
                rule
                target("开始直播")
            } else {
                HStack(spacing: 14) {
                    option(icon: Device.isPad ? "ipad" : "iphone", text: "整个屏幕", on: !single)
                    if choosable { option(icon: "macwindow", text: "一个 App", on: single) }
                }
                .padding(16)
            }
        }
        .frame(maxWidth: 270)
        .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(Palette.surface1))
        .overlay(RoundedRectangle(cornerRadius: 16, style: .continuous).strokeBorder(Palette.line2, lineWidth: 1))
        .padding(.vertical, 18)
        .frame(maxWidth: .infinity)
        .background(RoundedRectangle(cornerRadius: Metrics.card, style: .continuous).fill(Palette.surface2.opacity(0.7)))
        .accessibilityHidden(true)
    }

    private var rule: some View { Palette.line2.frame(height: 1) }

    private func target(_ text: String) -> some View {
        Text(text).font(.system(size: 15, weight: .semibold)).foregroundColor(Palette.amberText)
            .padding(.horizontal, 22).padding(.vertical, 8)
            .overlay(Capsule().strokeBorder(Palette.amber, lineWidth: 2.5))
            .overlay(alignment: .bottomTrailing) { finger.offset(x: 16, y: 18) }
            .padding(.vertical, 12)
            .frame(maxWidth: .infinity)
    }

    private func option(icon: String, text: String, on: Bool) -> some View {
        VStack(spacing: 8) {
            Image(systemName: icon).font(.system(size: 30, weight: .light))
            Text(text).font(.system(size: 13, weight: on ? .semibold : .regular))
        }
        .foregroundColor(on ? Palette.amberText : Palette.text3)
        .frame(maxWidth: .infinity).frame(height: 92)
        .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous)
            .strokeBorder(on ? Palette.amber : Palette.line2, lineWidth: on ? 2.5 : 1))
        .overlay(alignment: .bottomTrailing) { if on { finger.offset(x: 6, y: 12) } }
    }

    private var finger: some View {
        Image(systemName: "hand.point.up.left.fill").font(.system(size: 24)).foregroundColor(Palette.text1)
    }
}

// MARK: 画面设置

struct PicturePanel: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        Panel(title: "画面设置", lead: model.busy ? "改动立即生效。" : "下次投屏时使用；投屏中改也立即生效。") {
            group("清晰度") {
                choice("1080p", "更清楚", on: model.settings.maxHeight > 720) { model.setting { $0.maxHeight = 1080 } }
                choice("720p", t("更省电，手机不容易发热"), on: model.settings.maxHeight <= 720) { model.setting { $0.maxHeight = 720 } }
            }
            group("画面填充") {
                ForEach(FitMode.allCases, id: \.self) { f in
                    choice(f.title, f.note, on: model.settings.fit == f) { model.setting { $0.fit = f } }
                }
            }
            Text("只对横着的、又不是 16:9 的画面有用，比如很宽的电影；竖着的画面始终完整显示。电视遥控器的左右键也能切换。")
                .jt(13).foregroundColor(Palette.text3).lineSpacing(3)
            toggle("自动裁黑边", "只对横着的画面有用：去掉片子自带的上下黑边", \.cropBlackBars)
            toggle("把声音也送到电视", "关掉以后，电视上只有画面", \.sendAudio)
        } footer: {
            WideButton(title: "完成") { model.sheet = nil }
        }
    }

    private func group<C: View>(_ title: String, @ViewBuilder _ rows: () -> C) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title).jt(14, .semibold).foregroundColor(Palette.text2).accessibilityAddTraits(.isHeader)
            VStack(spacing: 8) { rows() }
        }
    }

    private func choice(_ title: String, _ note: String, on: Bool, _ tap: @escaping () -> Void) -> some View {
        Button(action: tap) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).jt(16, .semibold).foregroundColor(Palette.text1)
                    Text(note).jt(13).foregroundColor(Palette.text2)
                }
                Spacer()
                CheckDot(on: on)
            }
            .padding(.horizontal, 14).padding(.vertical, 10)
            .card(on ? Palette.amberSoft : Palette.surface1, line: on ? Palette.amberLine : Palette.line)
            .contentShape(Rectangle())
        }
        .buttonStyle(PressScale())
        .accessibilityAddTraits(on ? .isSelected : [])
    }

    private func toggle(_ title: String, _ note: String, _ key: WritableKeyPath<CastSettings, Bool>) -> some View {
        Toggle(isOn: Binding(get: { model.settings[keyPath: key] }, set: { v in model.setting { $0[keyPath: key] = v } })) {
            VStack(alignment: .leading, spacing: 2) {
                Text(title).jt(16, .semibold).foregroundColor(Palette.text1)
                Text(note).jt(13).foregroundColor(Palette.text2)
            }
        }
        .tint(Palette.amber)
        .padding(.horizontal, 14).padding(.vertical, 10)
        .card()
    }
}

// MARK: 输入电视地址

struct ManualPanel: View {
    @EnvironmentObject private var model: AppModel
    @AppStorage("ui.lastAddress") private var last = ""
    @State private var text = ""
    @State private var error: String?
    @State private var working = false
    @FocusState private var focused: Bool

    var body: some View {
        ScrollViewReader { scroll in
        Panel(title: "输入电视地址",
              lead: "在电视上打开「镜投接收端」，左下角「在手机上输入电视地址」后面写的就是。" + (model.busy ? "正在投屏时，会先问你要不要切换。" : ""),
              height: 360) {
            TextField("例如 10.0.0.11", text: $text)
                .jt(21, digits: true, limit: 1.6)
                // iPad 没有数字小键盘，给它会变成全字母键盘
                .keyboardType(Device.isPad ? .numbersAndPunctuation : .decimalPad)
                .autocorrectionDisabled().textInputAutocapitalization(.never)
                .focused($focused)
                .submitLabel(.go).onSubmit(go)
                .foregroundColor(Palette.text1).tint(Palette.amberText)
                .padding(.horizontal, 16).frame(minHeight: 56)
                .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(Palette.surface1))
                .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(error != nil ? Palette.red : focused ? Palette.amberLine : Palette.text3, lineWidth: 1.5))
                .accessibilityLabel("电视地址")
            Text(error ?? "数字和点照着电视上写的填。").jt(13.5).foregroundColor(error == nil ? Palette.text3 : Palette.red)
                .id("note")
        } footer: {
            Button(action: go) { CtaLabel(title: working ? "正在找这台电视…" : "添加这台电视", kind: working ? .waiting : .primary) }
                .buttonStyle(PressScale()).disabled(working)
        }
        .onAppear {
            if text.isEmpty { text = last }
            focused = true
        }
        .onChange(of: text) { _ in error = nil }
        // 字特别大时，说明会落到按钮后面，滚上来给用户看到
        .onChange(of: error) { _ in withAnimation { scroll.scrollTo("note", anchor: .bottom) } }
        .task(id: focused) {
            try? await Task.sleep(nanoseconds: 700_000_000)
            if !Task.isCancelled { withAnimation { scroll.scrollTo("note", anchor: .bottom) } }
        }
        .task {
            // 旧系统上面板还在升起时要不到键盘，升完再要一次
            try? await Task.sleep(nanoseconds: 600_000_000)
            if !Task.isCancelled, text.isEmpty { focused = true }
        }
        }
    }

    private func go() {
        // 数字键盘在有的地区只有逗号
        let typed = text.replacingOccurrences(of: ",", with: ".").replacingOccurrences(of: "，", with: ".")
        switch AddressParser.parse(typed) {
        case .bad(let why): fail(why)
        case .ok(let host, let port):
            working = true
            Task {
                defer { working = false }
                do {
                    let tv = try await model.cast.add(host: host, port: port)
                    last = port == AddressParser.defaultPort ? host : "\(host):\(port)"
                    model.sheet = nil
                    if model.busy {
                        if tv.id != model.snap.tv?.id { model.ask = .switchTv(to: tv) }
                    } else {
                        model.cast.selectedTvId = tv.id
                        model.showAdded(tv)
                    }
                } catch {
                    fail("这个地址上没找到电视。看看有没有填错，电视上的「镜投接收端」开着没有。")
                }
            }
        }
    }

    private func fail(_ why: String) {
        error = why
        Haptic.warning()
        UIAccessibility.post(notification: .announcement, argument: why)
    }
}

// MARK: 给电视起名

struct RenamePanel: View {
    @EnvironmentObject private var model: AppModel
    var tv: TvRecord
    @State private var name = ""
    @State private var error: String?

    var body: some View {
        Panel(title: "给这台电视起名字", lead: "只有这部手机看得到，电视上还是原来的名字。\n原名 \(tv.originalName)", height: tv.renamed ? 600 : 540) {
            Text("点一个就行").jt(14, .semibold).foregroundColor(Palette.text2)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 92), spacing: 8)], spacing: 8) {
                ForEach(TvNaming.presets, id: \.self) { p in
                    Button { save(p) } label: {
                        Text(p).jt(15, .medium).lineLimit(1).minimumScaleFactor(0.7)
                            .foregroundColor(tv.customName == p ? Palette.amberText : Palette.text1)
                            .frame(maxWidth: .infinity, minHeight: 46)
                            .card(tv.customName == p ? Palette.amberSoft : Palette.surface1, line: tv.customName == p ? Palette.amberLine : Palette.line)
                    }
                    .buttonStyle(PressScale())
                }
            }
            Text("自己写").jt(14, .semibold).foregroundColor(Palette.text2)
            TextField("最多 12 个字", text: $name)
                .jt(17).foregroundColor(Palette.text1).tint(Palette.amberText)
                .submitLabel(.done).onSubmit { save(name) }
                .padding(.horizontal, 16).frame(minHeight: 52)
                .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(Palette.surface1))
                .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(error == nil ? Palette.line2 : Palette.red, lineWidth: 1.5))
                .onChange(of: name) { v in
                    error = nil
                    if v.count > TvNaming.limit + 6 { name = String(v.prefix(TvNaming.limit + 6)) }
                }
            if let error { Text(error).jt(13.5).foregroundColor(Palette.red) }
        } footer: {
            WideButton(title: "好了") { save(name) }
            if tv.renamed {
                WideButton(title: "恢复原名", primary: false) {
                    model.sheet = nil
                    model.rename(tv, to: nil)
                }
            }
        }
        .onAppear { name = tv.customName ?? "" }
    }

    private func save(_ raw: String) {
        let clean = TvNaming.clean(raw)
        if clean.isEmpty {
            error = "先写个名字，或者点上面的常用名字"
        } else if model.tvs.contains(where: { $0.id != tv.id && $0.showName == clean }) {
            error = "另一台电视已经叫这个名字了，换一个好分清"
        } else {
            model.sheet = nil
            model.rename(tv, to: clean)
        }
    }
}

// MARK: 找不到电视

struct FindTvSteps: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            VStack(alignment: .leading, spacing: 6) {
                Text("最快：扫电视上的码").jt(16, .semibold).foregroundColor(Palette.text1)
                Text("电视上打开「镜投接收端」，扫屏幕上的二维码，不用填地址。").jt(14).foregroundColor(Palette.text2).lineSpacing(3)
                PillButton(title: "扫电视上的码", primary: true, icon: "qrcode.viewfinder") { model.sheet = .scan }.padding(.top, 4)
            }
            Palette.line.frame(height: 1)
            VStack(alignment: .leading, spacing: 8) {
                Text("扫不了，就对一下网络名字").jt(16, .semibold).foregroundColor(Palette.text1)
                step(1, "电视上打开「镜投接收端」，看左下角「电视连的网络」后面写的是什么")
                step(2, "再看手机连的是哪个 Wi‑Fi：打开「设置」，点「无线局域网」")
                bullet("**名字不一样**：把手机换到和电视一样的 Wi‑Fi。")
                bullet("**电视写着「网线」**：手机连同一个路由器的 Wi‑Fi。还搜不到，就让电视也连这个 Wi‑Fi。")
                bullet("**名字里有「访客」**：换成家里平时用的那个。")
                bullet("**电视上没写名字**：在电视的网络设置里看它连的是哪个。")
            }
            Palette.line.frame(height: 1)
            VStack(alignment: .leading, spacing: 6) {
                Text("网络是对的，还是搜不到").jt(16, .semibold).foregroundColor(Palette.text1)
                Text(t("可能是手机没让镜投找家里的设备。点「去打开」，把「本地网络」那一项打开。")).jt(14).foregroundColor(Palette.text2).lineSpacing(3)
                PillButton(title: "去打开", icon: "gearshape") { SystemSettings.open() }.padding(.top, 4)
            }
        }
        .fixedSize(horizontal: false, vertical: true)
    }

    private func step(_ n: Int, _ s: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            Text("\(n)").jt(13, .bold, limit: 1.6).foregroundColor(Palette.amberText)
            Text(t(s)).jt(14).foregroundColor(Palette.text1).lineSpacing(3)
        }
        .accessibilityElement(children: .combine)
    }

    private func bullet(_ md: String) -> some View {
        Text((try? AttributedString(markdown: t(md))) ?? AttributedString(md))
            .jt(14).foregroundColor(Palette.text2).lineSpacing(3).padding(.leading, 16)
    }
}

struct FindTvPanel: View {
    @EnvironmentObject private var model: AppModel
    var body: some View {
        Panel(title: "找不到电视？") {
            FindTvSteps()
        } footer: {
            WideButton(title: "输入电视地址", primary: false) { model.sheet = .manual }
        }
    }
}

// MARK: 使用提示

struct HelpPanel: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        Panel(title: "使用提示") {
            VStack(spacing: 10) {
                link("play.rectangle", "怎么开始投屏", "点开始以后，系统会弹出一个框，看看该点哪个") { model.sheet = .startGuide }
                tip("lock", "看的时候别锁屏", "手机一锁屏，电视上就没有画面了\(model.survivesSwitching ? "；切到别的 App 不会断" : "")。")
                tip("bell", "手机上的通知也会出现在电视上", "投整个屏幕时才会这样；不想被看到的内容，投屏前先关掉，或者打开「勿扰模式」。")
                tip("eye.slash", "有的视频投出去是黑的", "部分视频 App 不让录屏，投出去是黑屏或没有声音，不是镜投坏了。")
                tip("clock", "电视刚开机要等约 1 分钟", "电视主页出现后接收端才会启动；这期间点开始，手机会自动等它。")
                tip("hand.tap", "长按图标，投到上次的电视", "长按主屏幕上的「镜投」图标，点写着电视名的那一项，再照着点开始。")
                // 只有走系统直播时，App 才会提前把选中的电视交代给直播扩展
                if model.startMethod == .broadcastButton {
                    tip("record.circle", "从控制中心直接开始", "打开控制中心，长按录屏按钮（圆圈里一个圆点），选「镜投」，点「开始直播」，就投到上次的电视。\(addRecordButton)")
                }
                tip("bell.badge", "不回镜投也能停", "投屏的时候打开通知，长按镜投那一条，能停止投屏，也能换模式。要先允许镜投发通知，在「设置」里能打开。")
                link("magnifyingglass", "搜不到电视？", "先扫电视上的码；扫不了，点这里看怎么对两边的网络") { model.sheet = .findTv }
            }
        } footer: {
            WideButton(title: "知道了") { model.sheet = nil }
        }
    }

    /// iOS 18 起在控制中心里直接加按钮，之前要到「设置」里加。
    private var addRecordButton: String {
        if #available(iOS 18, *) { return "没有这个按钮，先在控制中心里添加「屏幕录制」。" }
        return "没有这个按钮，先打开「设置」，点「控制中心」，添加「屏幕录制」。"
    }

    private func tip(_ icon: String, _ title: String, _ body: String) -> some View {
        RowBody(icon: icon, title: t(title), subtitle: Text(t(body)), titleLines: 4) { EmptyView() }
            .card().accessibilityElement(children: .combine)
    }

    private func link(_ icon: String, _ title: String, _ body: String, _ go: @escaping () -> Void) -> some View {
        Button(action: go) { RowBody(icon: icon, title: t(title), subtitle: Text(t(body)), titleLines: 4) { Chevron() }.card() }
            .buttonStyle(PressScale())
    }
}

// MARK: 设置、关于

struct SettingsPanel: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        Panel(title: "设置") {
            VStack(spacing: 10) {
                row("slider.horizontal.3", "画面设置", "清晰度、画面填充、裁黑边、声音") { model.sheet = .picture }
                row("questionmark.circle", "使用提示", "锁屏、通知、黑屏这些要知道的事") { model.sheet = .help }
                NoticeRow()
                row("hand.raised", "权限", "本地网络用来找电视，相机用来扫码。点这里到系统设置里开关") { SystemSettings.open() }
                row("sparkles", "再看一遍第一次使用的介绍", nil) {
                    model.sheet = nil
                    model.showWelcome = true
                }
                row("info.circle", "关于镜投", "版本 \(AppInfo.version)") { model.sheet = .about }
            }
        } footer: { EmptyView() }
    }

    private func row(_ icon: String, _ title: String, _ sub: String?, _ go: @escaping () -> Void) -> some View {
        Button(action: go) { RowBody(icon: icon, title: title, subtitle: sub.map { Text($0) }) { Chevron() }.card() }
            .buttonStyle(PressScale())
    }
}

enum AppInfo {
    static var version: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "" }
    static let site = URL(string: "https://jinyule.github.io/android-tv-mirror/")!
    static let tvInstall = URL(string: "https://jinyule.github.io/android-tv-mirror/#tv-install")!
    static let source = URL(string: "https://github.com/jinyule/android-tv-mirror")!
}

struct AboutPanel: View {
    @Environment(\.openURL) private var openURL

    var body: some View {
        Panel(title: "关于镜投") {
            HStack(spacing: 14) {
                BrandMark(size: 36).frame(width: 60, height: 60)
                    .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(Palette.surface2))
                VStack(alignment: .leading, spacing: 4) {
                    Text("镜投").jt(20, .semibold).foregroundColor(Palette.text1)
                    Text("版本 \(AppInfo.version)").jt(14, digits: true).foregroundColor(Palette.text2)
                }
            }
            .accessibilityElement(children: .combine)
            Text(t("把手机上的画面和声音，投到家里的电视上。")).jt(15).foregroundColor(Palette.text1)
            Promises()
            VStack(spacing: 10) {
                row("tv", "电视上怎么装", "电视要装「镜投接收端」，每一步都有图") { openURL(AppInfo.tvInstall) }
                row("safari", "镜投的网页", "图文说明、常见问题") { openURL(AppInfo.site) }
                row("chevron.left.forwardslash.chevron.right", "源代码", "全部公开，谁都可以看") { openURL(AppInfo.source) }
            }
        } footer: { EmptyView() }
    }

    private func row(_ icon: String, _ title: String, _ sub: String, _ go: @escaping () -> Void) -> some View {
        Button(action: go) { RowBody(icon: icon, title: title, subtitle: Text(sub)) { Chevron() }.card() }.buttonStyle(PressScale())
    }
}

struct Promises: View {
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            line("免费", "没有会员，也没有试用后自动扣钱")
            line("无广告", "投之前、投的时候都没有")
            line("不用注册", "不要手机号，打开就能用")
        }
    }

    private func line(_ a: String, _ b: String) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            Image(systemName: "checkmark").jt(13, .bold).foregroundColor(Palette.amberText).accessibilityHidden(true)
            (Text(a).fontWeight(.semibold).foregroundColor(Palette.text1) + Text("　" + b).foregroundColor(Palette.text2)).jt(15)
        }
        .fixedSize(horizontal: false, vertical: true)
        .accessibilityElement(children: .combine)
    }
}
