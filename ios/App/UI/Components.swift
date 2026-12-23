import SwiftUI
import UIKit

// MARK: 按钮

struct PressScale: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? 0.98 : 1)
            .opacity(configuration.isPressed ? 0.85 : 1)
            .animation(.linear(duration: 0.1), value: configuration.isPressed)
    }
}

/// 底部主按钮的样子（系统直播按钮盖在同样的样子上面，所以单独成一个 View）。
struct CtaLabel: View {
    enum Kind { case primary, ghost, stop, waiting, disabled }
    var title: String
    /// 电视名单独截断，「开始投屏」几个字始终完整。
    var name: String?
    var icon: String?
    var kind: Kind = .primary

    var body: some View {
        HStack(spacing: 10) {
            if kind == .waiting {
                ProgressView().tint(Palette.text2)
            } else if let icon {
                Image(systemName: icon).jt(kind == .stop ? 13 : 15, .semibold, limit: 1.3)
            }
            // 后面没有电视名时，字特别大就折成两行，不截断
            Text(title).jt(17, .semibold, limit: 1.45).lineLimit(name == nil ? 2 : 1).multilineTextAlignment(.center).layoutPriority(1)
            if let name {
                Text("·").jt(17, .semibold, limit: 1.45).opacity(0.55)
                Text(name).jt(17, .semibold, limit: 1.45).lineLimit(1).truncationMode(.middle)
            }
        }
        .padding(.horizontal, 20)
        .frame(maxWidth: .infinity, minHeight: Metrics.ctaHeight)
        .foregroundColor(foreground)
        .background(Capsule().fill(kind == .primary ? Palette.amber : Palette.surface2))
        .overlay(Capsule().strokeBorder(kind == .stop ? Palette.redSoft : .clear, lineWidth: 1))
        .contentShape(Capsule())
        // 旁白一口气读完，不拆成三段
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(name.map { "\(title)到\($0)" } ?? title)
    }

    private var foreground: Color {
        switch kind {
        case .primary: return Palette.ink
        case .ghost: return Palette.text1
        case .stop: return Palette.red
        case .waiting: return Palette.text2
        case .disabled: return Palette.text3
        }
    }
}

struct PillButton: View {
    var title: String
    var primary = false
    var icon: String?
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 6) {
                if let icon { Image(systemName: icon).jt(14, .medium) }
                Text(title).jt(14, .semibold).multilineTextAlignment(.center)
            }
            .padding(.horizontal, 16).padding(.vertical, 10)
            .frame(minHeight: Metrics.touch)
            .foregroundColor(primary ? Palette.ink : Palette.amberText)
            .background(RoundedRectangle(cornerRadius: 22, style: .continuous).fill(primary ? Palette.amber : Palette.surface2))
        }
        .buttonStyle(PressScale())
    }
}

/// 面板底部的整宽按钮。
struct WideButton: View {
    var title: String
    var primary = true
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(title).jt(16, .semibold, limit: 1.8)
                .padding(.horizontal, 16).padding(.vertical, 12)
                .frame(maxWidth: .infinity, minHeight: 50)
                .foregroundColor(primary ? Palette.ink : Palette.text1)
                .background(RoundedRectangle(cornerRadius: 25, style: .continuous).fill(primary ? Palette.amber : Palette.surface2))
        }
        .buttonStyle(PressScale())
    }
}

// MARK: 卡片

struct NoticeCard<Buttons: View>: View {
    var tone: Ending.Tone = .neutral
    var icon: String
    var title: String
    var message: String
    var extra: String?
    var onClose: (() -> Void)?
    @ViewBuilder var buttons: Buttons

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: icon).jt(15, .medium, limit: 1.4)
                .frame(width: 32, height: 32)
                .foregroundColor(tint)
                .background(Circle().fill(soft))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 6) {
                Text(t(title)).jt(15, .semibold).foregroundColor(Palette.text1)
                    .padding(.trailing, onClose == nil ? 0 : 28)
                    .accessibilityAddTraits(.isHeader)
                Text(t(message)).jt(13.5).foregroundColor(Palette.text2).lineSpacing(3)
                if let extra { Text(extra).jt(13.5, digits: true).foregroundColor(Palette.text2) }
                buttons.padding(.top, 4)
            }
            .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
        .padding(14)
        .card()
        .overlay(alignment: .topTrailing) {
            if let onClose {
                Button(action: onClose) {
                    Image(systemName: "xmark").jt(13, .medium, limit: 1.3).foregroundColor(Palette.text3)
                        .frame(width: Metrics.touch, height: Metrics.touch)
                }
                .buttonStyle(.borderless)
                .accessibilityLabel("收起这条说明")
            }
        }
    }

    private var tint: Color {
        switch tone {
        case .neutral: return Palette.text2
        case .warn: return Palette.amberText
        case .error: return Palette.red
        }
    }

    private var soft: Color {
        switch tone {
        case .neutral: return Palette.surface2
        case .warn: return Palette.amberSoft
        case .error: return Palette.redSoft
        }
    }
}

extension NoticeCard where Buttons == EmptyView {
    init(tone: Ending.Tone = .neutral, icon: String, title: String, message: String, onClose: (() -> Void)? = nil) {
        self.init(tone: tone, icon: icon, title: title, message: message, extra: nil, onClose: onClose) { EmptyView() }
    }
}

struct CheckDot: View {
    var on: Bool
    var square = false

    var body: some View {
        ZStack {
            shape.strokeBorder(Palette.text3.opacity(on ? 0 : 0.6), lineWidth: 1.5)
            if on {
                shape.fill(Palette.amber)
                Image(systemName: "checkmark").font(.system(size: 11, weight: .bold)).foregroundColor(Palette.ink)
            }
        }
        .frame(width: 24, height: 24)
        .accessibilityHidden(true)
    }

    private var shape: RoundedRectangle { RoundedRectangle(cornerRadius: square ? 7 : 12, style: .continuous) }
}

/// 列表行：左图标框、标题、副文、右边随意。
struct RowBody<Trailing: View>: View {
    var icon: String
    var title: String
    var subtitle: Text?
    var active = false
    var dashed = false
    var titleLines = 2
    @ViewBuilder var trailing: Trailing
    @Environment(\.sizeCategory) private var category

    var body: some View {
        HStack(spacing: 14) {
            // 字特别大时把图标的地方让给名字
            if category < .accessibilityMedium {
                Image(systemName: icon).font(.system(size: 17, weight: .regular))
                    .foregroundColor(active ? Palette.amberText : Palette.text2)
                    .frame(width: 38, height: 38)
                    .background(RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .fill(dashed ? .clear : active ? Palette.amberSoft : Palette.surface2))
                    .overlay {
                        if dashed {
                            RoundedRectangle(cornerRadius: 10, style: .continuous)
                                .strokeBorder(Palette.line2, style: StrokeStyle(lineWidth: 1.5, dash: [4, 3]))
                        }
                    }
                    .accessibilityHidden(true)
            }
            VStack(alignment: .leading, spacing: 3) {
                Text(title).jt(16, .semibold).foregroundColor(Palette.text1).lineLimit(titleLines).truncationMode(.middle)
                if let subtitle { subtitle.jt(13, digits: true).foregroundColor(Palette.text2) }
            }
            .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 4)
            trailing
        }
        .padding(.leading, 14).padding(.trailing, 14).padding(.vertical, 11)
        .frame(minHeight: 62)
        .contentShape(Rectangle())
    }
}

struct Chevron: View {
    var open = false
    var body: some View {
        Image(systemName: open ? "chevron.down" : "chevron.right").font(.system(size: 14, weight: .semibold))
            .foregroundColor(Palette.text3).accessibilityHidden(true)
    }
}

struct Tag: View {
    var text: String
    var body: some View {
        Text(text).jt(12, limit: 1.6).foregroundColor(Palette.amberText)
            .padding(.horizontal, 7).padding(.vertical, 3)
            .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(Palette.amberLine, lineWidth: 1))
    }
}

struct SectionTitle: View {
    var title: String
    var note: String?

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            Text(title).jt(14, .semibold).foregroundColor(Palette.text2).accessibilityAddTraits(.isHeader)
            Spacer(minLength: 0)
            if let note { Text(note).jt(12).foregroundColor(Palette.text3).multilineTextAlignment(.trailing) }
        }
    }
}

struct Footnote: View {
    var icon: String
    var text: String
    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 10) {
            Image(systemName: icon).jt(13).foregroundColor(Palette.text3).accessibilityHidden(true)
            Text(t(text)).jt(13).foregroundColor(Palette.text3).lineSpacing(3)
            Spacer(minLength: 0)
        }
        .fixedSize(horizontal: false, vertical: true)
        .padding(.horizontal, 4)
    }
}

struct SnackView: View {
    var snack: Snack
    var undo: () -> Void

    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: snack.icon).jt(17, limit: 1.5).foregroundColor(Palette.snackIcon).accessibilityHidden(true)
            Text(snack.text).jt(14).foregroundColor(Palette.snackText).fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
            if snack.undo {
                Button(action: undo) {
                    Text("撤销").jt(15, .semibold).foregroundColor(Palette.snackIcon).frame(minWidth: 44, minHeight: 44)
                }
            }
        }
        .padding(.horizontal, 16).padding(.vertical, snack.undo ? 3 : 12)
        .frame(maxWidth: 520, minHeight: 50)
        .background(RoundedRectangle(cornerRadius: 14, style: .continuous).fill(Palette.snackBg))
        .shadow(color: .black.opacity(0.18), radius: 8, y: 3)
    }
}

/// 自动折行的一排小标签（iOS 15 没有 Layout）。
struct ChipRow: View {
    struct Chip: Hashable { var text: String; var warn = false }
    var chips: [Chip]

    var body: some View {
        ViewThatFitsCompat {
            HStack(spacing: 6) { items }
        } fallback: {
            VStack(alignment: .leading, spacing: 5) { items }
        }
    }

    private var items: some View {
        ForEach(chips, id: \.self) { c in
            Text(c.text).jt(12, digits: true).lineLimit(1).fixedSize()
                .foregroundColor(c.warn ? Palette.amberText : Palette.screenChip)
                .padding(.horizontal, 7).padding(.vertical, 3)
                .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(c.warn ? Palette.amberLine : Palette.screenLine, lineWidth: 1))
        }
    }
}

/// iOS 16 起按放不放得下选；iOS 15 按文字大小选。
struct ViewThatFitsCompat<A: View, B: View>: View {
    @ViewBuilder var first: A
    @ViewBuilder var fallback: B
    @Environment(\.sizeCategory) private var category

    var body: some View {
        if #available(iOS 16, *) {
            ViewThatFits(in: .horizontal) { first; fallback }
        } else if category.isAccessibilityCategory {
            fallback
        } else {
            first
        }
    }
}
