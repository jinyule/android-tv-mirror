import MirrorKit
import SwiftUI

// MARK: 开始投屏前：系统的框里点哪个

struct StartGuidePanel: View {
    @EnvironmentObject private var model: AppModel
    @EnvironmentObject private var notices: NoticePermission
    @Environment(\.dismiss) private var dismiss

    private var broadcast: Bool { model.startMethod == .broadcastButton }
    private var single: Bool { !broadcast && model.scope == .singleWindow }

    var body: some View {
        NavContainer {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    VStack(alignment: .leading, spacing: 6) {
                        Text(broadcast ? "接下来，点「\(Device.broadcastBox.go)」" : single ? "接下来，系统会问你投什么" : "接下来，点「共享整个屏幕」").font(.title2.bold()).accessibilityAddTraits(.isHeader)
                        Text(broadcast ? (Device.broadcastBox.go == "开始直播" ? "苹果把投屏叫「直播」。" : "") + "放心，画面只送到你家的电视，不会发到网上。"
                                       : "这个框是系统弹的，要你同意，镜投才能拿到画面。画面只送到你家的电视，不会发到网上。")
                            .font(.subheadline).foregroundColor(.secondary)
                    }
                    .fixedSize(horizontal: false, vertical: true)
                    SystemBoxArt(broadcast: broadcast, single: single)
                    ForEach(Array(steps.enumerated()), id: \.offset) { i, s in
                        Label { Text(t(s)).fixedSize(horizontal: false, vertical: true) } icon: {
                            Image(systemName: "\(i + 1).circle.fill").foregroundColor(Brand.accent)
                        }
                    }
                    if !single {
                        Label {
                            Text(t("投整个屏幕时，手机上弹出的消息，电视上也看得到，包括微信和短信。怕别人看到，先在控制中心点「专注模式」，打开「勿扰模式」。"))
                                .fixedSize(horizontal: false, vertical: true)
                        } icon: { Image(systemName: "bell") }
                            .font(.footnote).foregroundColor(.secondary)
                    }
                }
                .frame(maxWidth: 520, alignment: .leading).frame(maxWidth: .infinity)
                .padding(.horizontal, 20).padding(.vertical, 12)
            }
            .bottomBar {
                Dock.Bar {
                    if let tv = model.selected, !model.busy {
                        let label = BigLabel(title: "开始投屏", name: tv.shown, icon: "play.fill")
                        if broadcast {
                            BroadcastButton(accessibilityLabel: "开始投屏到\(tv.showName)", identifier: ID.guideStart, willStart: { model.start() }) {
                                Button {} label: { label }.prominentButton()
                            }
                        } else {
                            Button {
                                model.sheet = nil
                                model.start()
                            } label: { label }
                                .prominentButton().accessibilityIdentifier(ID.guideStart)
                        }
                    }
                }
            }
            .navigationTitle("开始投屏").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } } }
        }
        // 从使用提示进来的也在这里补问；问过的不会再弹
        .task { await notices.askOnce() }
    }

    private var steps: [String] {
        if broadcast {
            return ["屏幕上会弹出一个框，里面选着「镜投」，不用改。", "点「\(Device.broadcastBox.go)」。",
                    "倒数 3 秒后，点一下框外面的空白处把它收起来，电视上就有画面了。"]
        }
        if single {
            return ["屏幕上会弹出一个框，让你挑一个 App 的窗口。", "点你想投的那个，再点同意开始。", "电视上就只有它，别的看不到。"]
        }
        return ["屏幕上会弹出「屏幕共享」的框。打着勾的「镜投」那一行不用点。", "点「共享整个屏幕」，点一下就开始。",
                "再点一下框外面的空白处，把它收起来，电视上就有画面了。"]
    }
}

/// 系统框的示意图：只画要点的那几样。
private struct SystemBoxArt: View {
    var broadcast: Bool
    var single: Bool

    var body: some View {
        VStack(spacing: 0) {
            if broadcast || !single {
                Text(broadcast ? Device.broadcastBox.title : "屏幕共享").font(.system(size: 14, weight: .semibold)).padding(.vertical, 12)
                Divider()
                HStack(spacing: 10) {
                    BrandMark(size: 18).frame(width: 28, height: 28)
                        .background(RoundedRectangle(cornerRadius: 7, style: .continuous).fill(Color(.tertiarySystemFill)))
                    Text("镜投").font(.system(size: 14))
                    Spacer()
                    Image(systemName: "checkmark").font(.system(size: 13, weight: .semibold)).foregroundColor(.secondary)
                }
                .padding(.horizontal, 16).padding(.vertical, 9)
                Divider()
                Text(broadcast ? Device.broadcastBox.go : "共享整个屏幕").font(.system(size: 15, weight: .semibold)).foregroundColor(Brand.accent)
                    .padding(.horizontal, 22).padding(.vertical, 8)
                    .overlay(Capsule().strokeBorder(Brand.amber, lineWidth: 2.5))
                    .overlay(alignment: .bottomTrailing) { finger.offset(x: 16, y: 18) }
                    .padding(.vertical, 12)
            } else {
                HStack(spacing: 14) {
                    option(icon: Device.icon, text: "整个屏幕", on: false)
                    option(icon: "macwindow", text: "一个 App", on: true)
                }
                .padding(16)
            }
        }
        .frame(maxWidth: 270)
        .background(RoundedRectangle(cornerRadius: 16, style: .continuous).fill(Color(.systemBackground)))
        .padding(.vertical, 18).frame(maxWidth: .infinity)
        .background(RoundedRectangle(cornerRadius: 20, style: .continuous).fill(Color(.tertiarySystemFill)))
        .accessibilityHidden(true)
    }

    private func option(icon: String, text: String, on: Bool) -> some View {
        VStack(spacing: 8) {
            Image(systemName: icon).font(.system(size: 30, weight: .light))
            Text(text).font(.system(size: 13, weight: on ? .semibold : .regular))
        }
        .foregroundColor(on ? Brand.accent : .secondary)
        .frame(maxWidth: .infinity).frame(height: 92)
        .overlay(RoundedRectangle(cornerRadius: 12, style: .continuous)
            .strokeBorder(on ? Brand.amber : Color(.separator), lineWidth: on ? 2.5 : 1))
        .overlay(alignment: .bottomTrailing) { if on { finger.offset(x: 6, y: 12) } }
    }

    private var finger: some View { Image(systemName: "hand.point.up.left.fill").font(.system(size: 24)) }
}

// MARK: 画面设置

struct PictureForm: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        Form {
            Section {
                CheckRow(title: "1080p", note: "更清楚", on: model.settings.maxHeight > 720) { model.setting { $0.maxHeight = 1080 } }
                CheckRow(title: "720p", note: t("更省电，手机不容易发热"), on: model.settings.maxHeight <= 720) { model.setting { $0.maxHeight = 720 } }
            } header: { Text("清晰度") } footer: { Text(model.busy ? "改动立即生效。" : "下次投屏时使用；投屏中改也立即生效。") }
            Section {
                ForEach(FitMode.allCases, id: \.self) { f in
                    CheckRow(title: f.title, note: f.note, on: model.settings.fit == f) { model.setting { $0.fit = f } }
                }
            } header: { Text("画面填充") } footer: {
                Text("只对横着的、又不是 16:9 的画面有用，比如很宽的电影；竖着的画面始终完整显示。电视遥控器的左右键也能切换。")
            }
            Section { toggle("自动裁黑边", \.cropBlackBars) } footer: { Text("只对横着的画面有用：去掉片子自带的上下黑边。") }
            Section { toggle("把声音也送到电视", \.sendAudio) } footer: { Text("关掉以后，电视上只有画面。") }
        }
    }

    private func toggle(_ title: String, _ key: WritableKeyPath<CastSettings, Bool>) -> some View {
        Toggle(title, isOn: Binding(get: { model.settings[keyPath: key] }, set: { v in model.setting { $0[keyPath: key] = v } })).tint(Brand.amber)
    }
}

struct PicturePanel: View {
    var body: some View { SheetScreen(title: "画面设置") { PictureForm() } }
}

/// 弹窗里说一句错在哪。
struct Problem: Identifiable {
    let id = UUID()
    var title: String
    var message: String

    var alert: Alert { Alert(title: Text(title), message: Text(message), dismissButton: .default(Text("好"))) }
}

// MARK: 输入电视地址

private extension AddressParser.Failure {
    var explanation: String {
        switch self {
        case .empty: return "请输入电视的地址"
        case .space: return "地址中间不能有空格"
        case .ipv6: return "这种地址暂时用不了，照着电视上写的那串数字填"
        case .port: return "冒号后面的数字不对，照着电视上写的填"
        case .hostEmpty: return "冒号前面要填电视的地址"
        case .chars: return "地址里有不认识的字符，照着电视上写的那串数字填"
        case .parts(let n): return "地址要有 4 段数字，现在是 \(n) 段"
        case .partEmpty(let i): return "第 \(i) 段是空的"
        case .partRange(let i): return "第 \(i) 段超过 255"
        }
    }
}

struct ManualPanel: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @AppStorage("ui.lastAddress") private var last = ""
    @State private var text = ""
    @State private var problem: Problem?
    @State private var working = false
    @FocusState private var focused: Bool

    var body: some View {
        NavContainer {
            Form {
                Section {
                    TextField("例如 10.0.0.11", text: $text)
                        .font(.title3.monospacedDigit())
                        // iPad 没有数字小键盘，给它会变成全字母键盘
                        .keyboardType(Device.isPad ? .numbersAndPunctuation : .decimalPad)
                        .autocorrectionDisabled().textInputAutocapitalization(.never)
                        .focused($focused).submitLabel(.go).onSubmit(go)
                        .accessibilityLabel("电视地址").accessibilityIdentifier(ID.address)
                } footer: {
                    Text(t("在电视上打开「镜投接收端」，左下角「在手机上输入电视地址」后面写的就是。数字和点照着填。"
                        + (model.busy ? "正在投屏时，会先问你要不要切换。" : "")))
                }
            }
            .navigationTitle("输入电视地址").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    if working { ProgressView().accessibilityLabel("正在找这台电视") } else {
                        Button("添加", action: go).disabled(text.isEmpty).accessibilityIdentifier(ID.add)
                    }
                }
            }
            .alert(item: $problem) { $0.alert }
        }
        .halfSheet()
        .onAppear {
            if text.isEmpty { text = last }
            focused = true
        }
        .task {
            // 旧系统上面板还在升起时要不到键盘，升完再要一次
            try? await Task.sleep(nanoseconds: 600_000_000)
            if !Task.isCancelled, problem == nil { focused = true }
        }
    }

    private func go() {
        guard !working, !text.isEmpty else { return }
        // 数字键盘在有的地区只有逗号
        let typed = text.replacingOccurrences(of: ",", with: ".").replacingOccurrences(of: "，", with: ".")
        switch AddressParser.parse(typed.trimmingCharacters(in: .whitespacesAndNewlines)) {
        case .failure(let why): fail("地址不对", why.explanation)
        case .success(let address):
            let (host, port) = (address.host, address.port)
            working = true
            Task {
                defer { working = false }
                do {
                    let tv = try await model.cast.add(host: host, port: port)
                    last = port == Proto.defaultPort ? host : "\(host):\(port)"
                    model.sheet = nil
                    if model.busy {
                        model.askSwitch(to: tv)
                    } else {
                        model.cast.selectedTvId = tv.id
                        model.showAdded(tv)
                    }
                } catch {
                    fail("没找到这台电视", "看看地址有没有填错，电视上的「镜投接收端」开着没有。")
                }
            }
        }
    }

    private func fail(_ title: String, _ why: String) {
        problem = Problem(title: title, message: why)
        Haptic.warning()
    }
}

// MARK: 一台电视

struct TvInfoPanel: View {
    @EnvironmentObject private var model: AppModel
    var tv: TvRecord

    var body: some View {
        SheetScreen(title: tv.showName, tv: tv.shown) {
            Form {
                Section {
                    Button { model.sheet = .rename(tv.id) } label: { ValueRow(title: "名称", value: tv.showName, opens: true) }
                    if tv.renamed { ValueRow(title: "电视原来的名字", value: tv.originalName) }
                    ValueRow(title: "地址", value: tv.host)
                    if let s = model.state(of: tv)?.0 { ValueRow(title: "状态", value: s) }
                    if let d = tv.lastUsed {
                        ValueRow(title: "上次投屏", value: d.formatted(.dateTime.month().day().hour().minute().locale(Locale(identifier: "zh_CN"))))
                    }
                } footer: { Text(t("点「名称」可以改，只有这部手机看得到。")) }
                if model.recorded(tv), !model.inUse(tv) {
                    Section {
                        Button("删除这台电视", role: .destructive) {
                            model.sheet = nil
                            model.remove([tv.id])
                        }
                    }
                }
            }
        }
        .halfSheet()
    }
}

struct RenamePanel: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss
    var tv: TvRecord
    @State private var name = ""
    @State private var problem: Problem?

    var body: some View {
        NavContainer {
            Form {
                Section {
                    TextField("最多 12 个字", text: $name)
                        .submitLabel(.done).onSubmit { save(name) }
                        .onChange(of: name) { if $0.count > TvNaming.limit + 6 { name = String($0.prefix(TvNaming.limit + 6)) } }
                } footer: { Text(t("只有这部手机看得到，电视上还是原来的名字「\(tv.originalName)」。")) }
                Section {
                    ForEach(TvNaming.presets, id: \.self) { p in CheckRow(title: p, on: tv.customName == p) { save(p) } }
                } header: { Text("常用名字") }
                if tv.renamed {
                    Section {
                        Button("恢复原名") {
                            model.sheet = nil
                            model.rename(tv, to: nil)
                        }
                    }
                }
            }
            .navigationTitle("改名").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) { Button("完成") { save(name) } }
            }
            .alert(item: $problem) { $0.alert }
        }
        .onAppear { name = tv.customName ?? "" }
    }

    private func save(_ raw: String) {
        let clean = TvNaming.clean(raw)
        if clean.isEmpty {
            problem = Problem(title: "还没写名字", message: "先写个名字，或者点下面的常用名字。")
        } else if model.tvs.contains(where: { $0.id != tv.id && $0.showName == clean }) {
            problem = Problem(title: "名字重复了", message: "另一台电视已经叫这个名字了，换一个好分清。")
        } else {
            model.sheet = nil
            model.rename(tv, to: clean)
        }
    }
}

// MARK: 找不到电视

struct FindTvPanel: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        SheetScreen(title: "找不到电视？") {
            Form {
                Section {
                    Button { model.sheet = .scan } label: { RowLabel(icon: "qrcode.viewfinder", title: "扫电视上的码") }
                } header: { Text("最快的办法") } footer: { Text("电视上打开「镜投接收端」，扫屏幕上的二维码，不用填地址。") }
                Section {
                    step(1, "电视上打开「镜投接收端」，看左下角「电视连的网络」后面写的是什么。")
                    step(2, "再看手机连的是哪个 Wi‑Fi：打开「设置」，点「无线局域网」。")
                } header: { Text("扫不了，就对一下网络名字") }
                Section {
                    tip("名字不一样", "把手机换到和电视一样的 Wi‑Fi。")
                    tip("电视写着「网线」", "手机连同一个路由器的 Wi‑Fi。还搜不到，就让电视也连这个 Wi‑Fi。")
                    tip("名字里有「访客」", "换成家里平时用的那个。")
                    tip("电视上没写名字", "在电视的网络设置里看它连的是哪个。")
                }
                Section {
                    Button { SystemSettings.open() } label: { RowLabel(icon: "gearshape", title: "去打开「本地网络」") }
                } header: { Text("网络是对的，还是搜不到") } footer: { Text(t("可能是手机没让镜投找家里的设备。点上面，把「本地网络」那一项打开。")) }
                Section {
                    Button { model.sheet = .manual } label: { RowLabel(icon: "keyboard", title: "输入电视地址") }
                }
            }
        }
    }

    private func step(_ n: Int, _ s: String) -> some View {
        Label { Text(t(s)) } icon: { Image(systemName: "\(n).circle.fill").foregroundColor(Brand.accent) }
    }

    private func tip(_ a: String, _ b: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(a)
            Text(t(b)).font(.footnote).foregroundColor(.secondary)
        }
        .accessibilityElement(children: .combine)
    }
}

// MARK: 使用提示

struct HelpList: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        List {
            Section {
                Button { model.sheet = .startGuide } label: { OpenRow(icon: "play.rectangle", title: "怎么开始投屏", note: "系统会弹出一个框，看看该点哪个") }
                Button { model.sheet = .findTv } label: { OpenRow(icon: "magnifyingglass", title: "搜不到电视？", note: "先扫电视上的码；扫不了，看怎么对两边的网络") }
            }
            Section {
                tip("lock", "看的时候别锁屏", "手机一锁屏，电视上就没有画面了\(model.survivesSwitching ? "；切到别的 App 不会断" : "")。看视频时一般不会自动锁屏；放照片、看文档，久了不碰就会锁，可以打开「设置」，点「显示与亮度」，把「自动锁定」调长一些。")
                tip("bell", "手机上的通知也会出现在电视上", "投整个屏幕时才会这样；不想被看到的内容，投屏前先关掉，或者打开「勿扰模式」。")
                tip("eye.slash", "有的视频投出去是黑的", "部分视频 App 不让录屏，投出去是黑屏或没有声音，不是镜投坏了。")
                tip("clock", "电视刚开机要等约 1 分钟", "电视主页出现后接收端才会启动；这期间点开始，手机会自动等它。")
            }
            if #available(iOS 26, *) {
                Section {
                    tip("switch.2", "它是干什么的", "投屏的快捷开关，不用回主屏幕找镜投。按一下就打开镜投，再照着提示点开始，投到选好的电视；投着的时候按一下就停。")
                    tip("plus", "怎么加", "打开控制中心，点左上角的「＋」，再点最下面的「添加控制」，搜「镜投」，点它就加好了。只用加一次。")
                } header: { Text("控制中心里的「镜投」按钮").textCase(nil) }
            }
            Section {
                tip("hand.tap", "长按图标，投到上次的电视", "长按主屏幕上的「镜投」图标，点写着电视名的那一项，再照着点开始。")
                tip("record.circle", "从控制中心直接开始", "打开控制中心，长按录屏按钮（圆圈里一个圆点），选「镜投」，点「\(Device.broadcastBox.go)」，就投到上次的电视。\(addRecordButton)")
                tip("bell.badge", "不回镜投也能停", model.castsWithCard
                    ? "投屏的时候打开通知中心，镜投那张卡片上能停止投屏，也能换模式。第一次会问允不允许「实时活动」，点「允许」。"
                    : "投屏的时候打开通知，长按镜投那一条，能停止投屏，也能换模式。要先允许镜投发通知，在「设置」里能打开。")
            }
        }
        .listStyle(.insetGrouped)
    }

    /// iOS 18 起在控制中心里直接加按钮，之前要到「设置」里加。
    private var addRecordButton: String {
        if #available(iOS 18, *) { return "没有这个按钮，先在控制中心里添加「屏幕录制」。" }
        return "没有这个按钮，先打开「设置」，点「控制中心」，添加「屏幕录制」。"
    }

    private func tip(_ icon: String, _ title: String, _ body: String) -> some View {
        RowLabel(icon: icon, title: t(title), note: t(body)).accessibilityElement(children: .combine)
    }
}

struct HelpPanel: View {
    var body: some View { SheetScreen(title: "使用提示") { HelpList() } }
}

// MARK: 设置、关于

struct SettingsPanel: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        SheetScreen(title: "设置") {
            Form {
                Section {
                    NavigationLink { PictureForm().navigationTitle("画面设置").navigationBarTitleDisplayMode(.inline) } label: {
                        RowLabel(icon: "slider.horizontal.3", title: "画面设置")
                    }
                } footer: { Text("清晰度、画面填充、裁黑边、声音。") }
                NoticeSection()
                Section {
                    Button { SystemSettings.open() } label: { RowLabel(icon: "hand.raised", title: "本地网络和相机权限") }
                } footer: { Text("本地网络用来找电视，相机用来扫码。点这里到系统设置里开关。") }
                Section {
                    NavigationLink { HelpList().navigationTitle("使用提示").navigationBarTitleDisplayMode(.inline) } label: {
                        RowLabel(icon: "questionmark.circle", title: "使用提示")
                    }
                    Button {
                        model.sheet = nil
                        model.showWelcome = true
                    } label: { RowLabel(icon: "sparkles", title: "再看一遍介绍") }
                    NavigationLink { AboutList().navigationTitle("关于镜投").navigationBarTitleDisplayMode(.inline) } label: {
                        RowLabel(icon: "info.circle", title: "关于镜投")
                    }
                }
            }
        }
    }
}

enum AppInfo {
    static var version: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "" }
    static let site = URL(string: "https://jinyule.github.io/android-tv-mirror/")!
    static let tvInstall = URL(string: "https://jinyule.github.io/android-tv-mirror/#tv-install")!
    static let source = URL(string: "https://github.com/jinyule/android-tv-mirror")!
}

struct AboutList: View {
    var body: some View {
        List {
            Section {
                VStack(spacing: 6) {
                    BrandMark(size: 64)
                    Text("镜投").font(.title2.bold())
                    Text("版本 \(AppInfo.version)").font(.subheadline).foregroundColor(.secondary)
                    Text(t("把手机上的画面和声音，投到家里的电视上。")).font(.subheadline).foregroundColor(.secondary).multilineTextAlignment(.center)
                }
                .frame(maxWidth: .infinity).accessibilityElement(children: .combine)
                .listRowBackground(Color.clear)
            }
            Section {
                RowLabel(icon: "gift", title: "免费", note: "没有会员，也没有试用后自动扣钱")
                RowLabel(icon: "megaphone", title: "无广告", note: "投之前、投的时候都没有")
                RowLabel(icon: "person.crop.circle", title: "不用注册", note: "不要手机号，打开就能用")
            }
            Section {
                Link(destination: AppInfo.tvInstall) { RowLabel(icon: "tv", title: "电视上怎么装", note: "电视要装「镜投接收端」，每一步都有图") }
                Link(destination: AppInfo.site) { RowLabel(icon: "safari", title: "镜投的网页", note: "图文说明、常见问题") }
                Link(destination: AppInfo.source) { RowLabel(icon: "chevron.left.forwardslash.chevron.right", title: "源代码", note: "全部公开，谁都可以看") }
            }
        }
        .listStyle(.insetGrouped)
    }
}

struct AboutPanel: View {
    var body: some View { SheetScreen(title: "关于镜投") { AboutList() } }
}
