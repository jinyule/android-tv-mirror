import MirrorKit
import SwiftUI
import UIKit

// MARK: 新旧系统的容器

/// 一栏的导航。
struct NavContainer<Content: View>: View {
    @ViewBuilder var content: Content

    var body: some View {
        if #available(iOS 16, *) {
            NavigationStack { content }
        } else {
            NavigationView { content }.navigationViewStyle(.stack)
        }
    }
}

/// 左右两栏一直都在的导航，iPad 宽窗口用。
struct SplitContainer<Side: View, Detail: View>: View {
    @State private var sideShown = true
    @ViewBuilder var side: Side
    @ViewBuilder var detail: Detail

    var body: some View {
        if #available(iOS 16, *) {
            NavigationSplitView(columnVisibility: Binding(get: { sideShown ? .all : .detailOnly }, set: { sideShown = $0 != .detailOnly })) {
                side.navigationSplitViewColumnWidth(min: 320, ideal: 360, max: 420).modifier(NoSidebarToggle())
            } detail: {
                NavigationStack { detail }
            }
            .navigationSplitViewStyle(.balanced)
        } else {
            NavigationView { side; detail }.navigationViewStyle(.columns)
        }
    }
}

private struct NoSidebarToggle: ViewModifier {
    func body(content: Content) -> some View {
        if #available(iOS 17, *) { content.toolbar(removing: .sidebarToggle) } else { content }
    }
}

extension View {
    /// 固定在底部的一条。
    @ViewBuilder func bottomBar<Bar: View>(@ViewBuilder _ bar: () -> Bar) -> some View {
        if #available(iOS 26, *) {
            safeAreaBar(edge: .bottom, spacing: 0, content: bar)
        } else {
            safeAreaInset(edge: .bottom, spacing: 0) { bar().background(.bar) }
        }
    }

    /// 宽窗口里内容居中，一行别太长。
    @ViewBuilder func readableWidth(_ width: CGFloat) -> some View {
        let side = (width - 680) / 2
        if side <= 20 {
            self
        } else if #available(iOS 17, *) {
            safeAreaPadding(.horizontal, side)
        } else {
            frame(maxWidth: 720).frame(maxWidth: .infinity).background(Color(.systemGroupedBackground).ignoresSafeArea())
        }
    }

    /// 分组之间收紧一点，横屏一屏多放几行。
    @ViewBuilder func compactSections(_ on: Bool) -> some View {
        if on, #available(iOS 17, *) { listSectionSpacing(.compact) } else { self }
    }

    /// 最要紧的那个大按钮。
    @ViewBuilder func prominentButton(_ color: Color = Brand.amber) -> some View {
        if #available(iOS 26, *) {
            buttonStyle(.glassProminent).controlSize(.large).tint(color)
        } else {
            buttonStyle(.borderedProminent).controlSize(.large).tint(color)
        }
    }

    /// 次要的大按钮。
    @ViewBuilder func quietButton() -> some View {
        if #available(iOS 26, *) {
            buttonStyle(.glass).controlSize(.large)
        } else {
            buttonStyle(.bordered).controlSize(.large).tint(Color(.systemGray))
        }
    }

    /// 面板先出一半高，能拉满；iOS 15 是整页。
    @ViewBuilder func halfSheet() -> some View {
        if #available(iOS 16.4, *) {
            // 新系统的半高面板是透明的，下面的橙色按钮会透上来
            presentationDetents([.medium, .large]).presentationBackground(Color(.systemGroupedBackground))
        } else if #available(iOS 16, *) {
            presentationDetents([.medium, .large])
        } else {
            self
        }
    }

    /// 标题写电视名：放不下时截名字，短号留着。
    @ViewBuilder func tvTitle(_ tv: TvName?) -> some View {
        if let tv {
            toolbar { ToolbarItem(placement: .principal) { TvNameText(tv: tv).font(.headline).accessibilityAddTraits(.isHeader) } }
        } else {
            self
        }
    }

    /// 自己画顶栏的页面用：iPad 窗口没占满屏幕时，左上角让开系统的三个窗口按钮。系统导航栏自己会让。
    @ViewBuilder func clearOfWindowControls() -> some View {
        if #available(iOS 26, *) { containerCornerOffset(.leading, sizeToFit: true) } else { self }
    }
}

/// 现在点不了的大按钮：灰底灰字。系统自带的变灰在日间淡得几乎看不见。
struct WaitingButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.padding(.horizontal, 20).padding(.vertical, 11)
            .background(Color(.tertiarySystemFill), in: shape)
            .background(.thickMaterial, in: shape)
    }

    /// 和各版本系统的大按钮一样的圆角。
    private var shape: RoundedRectangle {
        if #available(iOS 26, *) { return RoundedRectangle(cornerRadius: 26, style: .continuous) }
        return RoundedRectangle(cornerRadius: 12, style: .continuous)
    }
}

/// 底部面板：系统标题栏，右上角「完成」。
struct SheetScreen<Content: View>: View {
    var title: String
    /// 标题是电视名时给它：系统只会从末尾截，会把短号截掉。
    var tv: TvName?
    @ViewBuilder var content: Content
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavContainer {
            content
                .navigationTitle(title).navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } }
                }
                .tvTitle(tv)
        }
    }
}

// MARK: 跟着字号变的摆法

/// 一头一尾：平时靠在两边，字特别大时上下摆。
struct EndsRow<Head: View, Tail: View>: View {
    var spacing: CGFloat
    @ViewBuilder var head: Head
    @ViewBuilder var tail: Tail
    @Environment(\.sizeCategory) private var category

    var body: some View {
        if category.isAccessibilityCategory {
            VStack(alignment: .leading, spacing: 6) {
                head
                HStack(spacing: spacing) { tail }
            }
        } else {
            HStack(spacing: spacing) {
                head
                Spacer(minLength: 0)
                tail
            }
        }
    }
}

// MARK: 按钮里的字

/// 一行电视名：放不下时只截名字，短号留住；旁白念完整的。
struct TvNameText: View {
    var tv: TvName

    var body: some View {
        HStack(spacing: 0) {
            Text(tv.name).lineLimit(1).truncationMode(.tail)
            if !tv.code.isEmpty { Text(tv.code).lineLimit(1).fixedSize() }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(tv.full)
    }
}

/// 整宽大按钮的字：电视名单独截断，「开始投屏」几个字始终完整。
struct BigLabel: View {
    var title: String
    var name: TvName?
    var icon: String?
    var color: Color = Brand.ink
    @Environment(\.sizeCategory) private var category

    var body: some View {
        HStack(spacing: 8) {
            if let icon { Image(systemName: icon) }
            Text(title).lineLimit(name == nil ? 2 : 1).multilineTextAlignment(.center).layoutPriority(1)
            if let name, !category.isAccessibilityCategory { TvNameText(tv: name).opacity(0.75) }
        }
        .font(.headline).foregroundColor(color)
        .frame(maxWidth: .infinity, minHeight: 28)
        // 旁白一口气读完，不拆成几段
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(name.map { "\(title)到\($0.full)" } ?? title)
    }
}

// MARK: 列表里的行

/// 图标加标题，和「设置」里的行一样。
struct RowLabel: View {
    var icon: String
    var title: String
    var note: String?
    @Environment(\.sizeCategory) private var category

    var body: some View {
        // 字特别大时不画图标：系统会让第二行字绕到图标下面，排不齐
        if category.isAccessibilityCategory {
            words
        } else {
            Label { words } icon: { Image(systemName: icon).foregroundColor(Brand.accent) }
        }
    }

    private var words: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title).foregroundColor(.primary)
            if let note { Text(note).font(.footnote).foregroundColor(.secondary) }
        }
        .fixedSize(horizontal: false, vertical: true)
    }
}

/// 左边标题，右边灰字；放不下就上下摆。
struct ValueRow: View {
    var icon: String?
    var title: String
    var value: String
    /// 点了会进下一页，右边加箭头。
    var opens = false
    @Environment(\.sizeCategory) private var category

    var body: some View {
        Group {
            if category.isAccessibilityCategory {
                HStack {
                    VStack(alignment: .leading, spacing: 2) { head; tail }
                    if opens { Spacer(minLength: 8); Chevron() }
                }
            } else {
                HStack {
                    head
                    Spacer(minLength: 12)
                    tail.multilineTextAlignment(.trailing)
                    if opens { Chevron() }
                }
            }
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder private var head: some View {
        if let icon { RowLabel(icon: icon, title: title) } else { Text(title).foregroundColor(.primary) }
    }

    private var tail: some View { Text(value).foregroundColor(.secondary) }
}

struct Chevron: View {
    var body: some View {
        Image(systemName: "chevron.right").font(.footnote.weight(.semibold)).foregroundColor(Color(.tertiaryLabel)).accessibilityHidden(true)
    }
}

/// 点了会打开面板的行。
struct OpenRow: View {
    var icon: String
    var title: String
    var note: String?

    var body: some View {
        HStack {
            RowLabel(icon: icon, title: title, note: note)
            Spacer(minLength: 8)
            Chevron()
        }
        .contentShape(Rectangle())
    }
}

/// 单选的一行，选中的打勾。
struct CheckRow: View {
    var title: String
    var note: String?
    var on: Bool
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).foregroundColor(.primary)
                    if let note { Text(note).font(.footnote).foregroundColor(.secondary) }
                }
                Spacer(minLength: 8)
                if on { Image(systemName: "checkmark").font(.body.weight(.semibold)).foregroundColor(Brand.accent).accessibilityHidden(true) }
            }
            .contentShape(Rectangle())
        }
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

/// 说明：出了什么事、怎么办。下面可以带按钮。
struct Notice<Buttons: View>: View {
    var tone: Ending.Tone = .neutral
    var icon: String
    var title: String
    var message: String
    var extra: String?
    var onClose: (() -> Void)?
    @ViewBuilder var buttons: Buttons
    @Environment(\.sizeCategory) private var category

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            // 字特别大时让给文字
            if !category.isAccessibilityCategory {
                Image(systemName: icon).font(.title3).foregroundColor(tint).frame(minWidth: 28).accessibilityHidden(true)
            }
            VStack(alignment: .leading, spacing: 4) {
                Text(t(title)).font(.headline).accessibilityAddTraits(.isHeader)
                Text(t(message)).font(.subheadline).foregroundColor(.secondary)
                if let extra { Text(extra).font(.subheadline).foregroundColor(.secondary).monospacedDigit() }
                HStack(spacing: 10) { buttons }.buttonStyle(.bordered).font(.subheadline.weight(.semibold)).padding(.top, 6)
            }
            .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
            if let onClose {
                Button(action: onClose) {
                    Image(systemName: "xmark.circle.fill").font(.title3).symbolRenderingMode(.hierarchical).foregroundColor(.secondary)
                }
                .buttonStyle(.borderless).accessibilityLabel("收起这条说明")
            }
        }
        .padding(.vertical, 4)
    }

    private var tint: Color {
        switch tone {
        case .neutral: return .secondary
        case .warn: return .orange
        case .error: return .red
        }
    }
}

extension Notice where Buttons == EmptyView {
    init(tone: Ending.Tone = .neutral, icon: String, title: String, message: String, onClose: (() -> Void)? = nil) {
        self.init(tone: tone, icon: icon, title: title, message: message, extra: nil, onClose: onClose) { EmptyView() }
    }
}

/// 没有内容时居中的一块，样子同系统的空状态（系统那个要 iOS 17，也放不进列表的一行里）。
struct EmptyState<Buttons: View>: View {
    var icon: String
    var title: String
    var message: String
    @ViewBuilder var buttons: Buttons

    var body: some View {
        VStack(spacing: 8) {
            Image(systemName: icon).font(.system(size: 48)).foregroundColor(.secondary).padding(.bottom, 8).accessibilityHidden(true)
            Text(t(title)).font(.title2.bold()).accessibilityAddTraits(.isHeader)
            Text(t(message)).font(.subheadline).foregroundColor(.secondary)
            VStack(spacing: 12) { buttons }.padding(.top, 16)
        }
        .multilineTextAlignment(.center)
        .fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: 380).frame(maxWidth: .infinity)
        .padding(.vertical, 20)
    }
}

/// 做完一件事的回话，几秒后自己收起；删除时带「撤销」。
struct SnackView: View {
    var snack: Snack
    var undo: () -> Void

    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: snack.icon).foregroundColor(.secondary).accessibilityHidden(true)
            Text(snack.text).fixedSize(horizontal: false, vertical: true)
            if snack.undo {
                Button("撤销", action: undo).font(.subheadline.weight(.semibold)).foregroundColor(Brand.accent).frame(minWidth: 44, minHeight: 44)
                    .accessibilityIdentifier(ID.undo)
            }
        }
        .font(.subheadline)
        .padding(.horizontal, 18).padding(.vertical, snack.undo ? 2 : 12)
        .modifier(Floating())
    }
}

private struct Floating: ViewModifier {
    func body(content: Content) -> some View {
        if #available(iOS 26, *) {
            content.glassEffect(.regular, in: RoundedRectangle(cornerRadius: 24, style: .continuous))
        } else {
            content.background(.regularMaterial, in: RoundedRectangle(cornerRadius: 24, style: .continuous))
                .shadow(color: .black.opacity(0.12), radius: 8, y: 2)
        }
    }
}
