import ActivityKit
import MirrorKit
import SwiftUI
import WidgetKit

enum Tint {
    /// 图标背后的底色深浅都有，用品牌琥珀里亮的那个。
    static let amber = Color(red: 0xF3 / 255, green: 0xB5 / 255, blue: 0x4A / 255)
}

/// 投着时的实时卡片：锁屏和通知中心里一张，有灵动岛的在灵动岛里。
struct CastCard: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: CastActivity.self) { context in
            CardView(state: context.state, stale: context.isStale)
        } dynamicIsland: { context in
            let s = context.state
            // 展开后四个角很圆，靠角的都要往里让
            return DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    Image(systemName: "tv.fill").font(.title2).foregroundStyle(Tint.amber).accessibilityHidden(true)
                        .padding([.leading, .top], 10)
                }
                DynamicIslandExpandedRegion(.trailing) {
                    if !context.isStale { Clock(since: s.startedAt).padding([.trailing, .top], 10) }
                }
                DynamicIslandExpandedRegion(.center) { Words(state: s, stale: context.isStale, island: true) }
                DynamicIslandExpandedRegion(.bottom) {
                    if !context.isStale { Actions(state: s).padding([.horizontal, .bottom], 8).padding(.top, 4) }
                }
            } compactLeading: {
                Image(systemName: "tv.fill").foregroundStyle(Tint.amber).accessibilityLabel(context.isStale ? "投屏中断了" : s.title.text)
            } compactTrailing: {
                if context.isStale || s.phase == .reconnecting {
                    Image(systemName: "exclamationmark.triangle.fill").accessibilityHidden(true)
                } else {
                    Clock(since: s.startedAt).frame(maxWidth: 52)
                }
            } minimal: {
                Image(systemName: "tv.fill").foregroundStyle(Tint.amber).accessibilityLabel(context.isStale ? "投屏中断了" : s.title.text)
            }
            .keylineTint(Tint.amber)
        }
    }
}

private struct CardView: View {
    @Environment(\.dynamicTypeSize) private var size
    let state: CastCardState
    let stale: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 12) {
                // 特别大的字把地方让给字
                if !size.isAccessibilitySize {
                    Image(systemName: stale ? "tv" : "tv.fill").font(.title2).foregroundStyle(Tint.amber).accessibilityHidden(true)
                }
                Words(state: state, stale: stale)
                Spacer(minLength: 0)
                if !stale, !size.isAccessibilitySize { Clock(since: state.startedAt) }
            }
            if !stale { Actions(state: state) }
        }
        .padding(16)
    }
}

private struct Words: View {
    @Environment(\.dynamicTypeSize) private var size
    let state: CastCardState
    let stale: Bool
    /// 灵动岛的高度有上限，超了会切掉下面的按钮：字号比默认大时只留得下两行字。
    var island = false

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            LineText(line: stale ? .init(before: "投屏中断了") : state.title).font(.headline)
            if stale {
                Text("点一下打开镜投，再投一次").font(.subheadline).foregroundStyle(.secondary)
            } else if state.phase == .confirming || (island ? size <= .large : !size.isAccessibilitySize) {
                LineText(line: state.detail, canStack: !island).font(.subheadline).foregroundStyle(.secondary)
            }
        }
        .accessibilityElement(children: .combine)
    }
}

/// 一行字，放不下就先缩小一点，再截电视名；短号和别的字都留着。字号比默认大时电视名另起一行。
private struct LineText: View {
    @Environment(\.dynamicTypeSize) private var size
    let line: CastCardState.Line
    var canStack = true

    var body: some View {
        Group {
            if let tv = line.tv {
                ViewThatFits(in: .horizontal) {
                    Text(line.text).lineLimit(1)
                    if !canStack, size > .large {
                        // 不能拆行又只剩一两个字的地方：先截好，再整行缩小
                        Text(line.before + tv.fitted(7) + line.after).lineLimit(1).minimumScaleFactor(0.7)
                    } else if size > .large {
                        VStack(alignment: .leading, spacing: 0) {
                            fixed(line.before)
                            row(tv, before: "")
                        }
                    } else {
                        row(tv, before: line.before)
                    }
                }
            } else {
                Text(line.text).lineLimit(1).minimumScaleFactor(0.7)
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(line.text)
    }

    private func row(_ tv: TvName, before: String) -> some View {
        HStack(spacing: 0) {
            fixed(before)
            Text(tv.name).lineLimit(1).truncationMode(.tail)
            fixed(tv.code + line.after)
        }
    }

    @ViewBuilder private func fixed(_ s: String) -> some View {
        if !s.isEmpty { Text(s).lineLimit(1).minimumScaleFactor(0.7).layoutPriority(1) }
    }
}

/// 投了多久。系统自己走表，不用一直更新卡片。
private struct Clock: View {
    let since: Date?

    var body: some View {
        if let since {
            Text(since, style: .timer).monospacedDigit().multilineTextAlignment(.trailing).font(.subheadline).lineLimit(1).minimumScaleFactor(0.5)
                .frame(maxWidth: 64, alignment: .trailing)
                .accessibilityLabel("已经投了").accessibilityValue(Text(since, style: .timer))
        }
    }
}

private struct Actions: View {
    let state: CastCardState

    var body: some View {
        HStack(spacing: 10) {
            if let to = state.switchTo {
                Button(intent: SetCastModeIntent(to)) { label(to == .quality ? "切到观影" : "切到跟手") }.tint(.primary)
            }
            Button(intent: StopCastIntent()) { label(state.switchTo == nil ? "取消" : "停止投屏") }.tint(.red)
        }
        .buttonStyle(.bordered)
    }

    private func label(_ s: String) -> some View {
        Text(s).font(.subheadline.weight(.semibold)).lineLimit(1).minimumScaleFactor(0.6).frame(maxWidth: .infinity)
    }
}
