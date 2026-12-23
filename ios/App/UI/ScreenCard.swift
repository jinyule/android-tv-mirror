import MirrorKit
import SwiftUI

/// 页面顶部的银幕卡：现在是什么状态、投到哪台。
struct ScreenCard: View {
    struct Info {
        enum Tone { case plain, live, fail }
        var eyebrow: String
        var tone: Tone = .plain
        /// 右上角的字；给了起始时刻就每秒刷新。
        var meta: ((Date) -> String?)?
        var title: String
        var subtitle: String?
        var chips: [ChipRow.Chip] = []
        /// 三段步骤走到第几段（0、1、2）。
        var step: Int?
        var thirdStep = "画面"
        /// 底部进度：nil 不画，.some(nil) 表示说不准到哪了。
        var progress: ((Date) -> Double?)?
        var remote = false
        var sweeping = false
    }

    var info: Info
    var compact = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var breathe = false

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { time in
            content(now: time.date)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(backdrop)
        .clipShape(RoundedRectangle(cornerRadius: Metrics.card, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: Metrics.card, style: .continuous)
            .strokeBorder(info.tone == .live && info.step == nil ? Palette.amberLine : Palette.screenBorder, lineWidth: 1))
        .accessibilityElement(children: .combine)
    }

    private func content(now: Date) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            ViewThatFitsCompat {
                HStack(spacing: 8) { eyebrow; Spacer(minLength: 8); meta(now) }
            } fallback: {
                VStack(alignment: .leading, spacing: 4) { eyebrow; meta(now) }
            }
            Spacer(minLength: compact ? 10 : 18)
            HStack(alignment: .center, spacing: 14) {
                VStack(alignment: .leading, spacing: 6) {
                    Text(t(info.title)).jt(24, .semibold, limit: 1.8).foregroundColor(Palette.text1)
                        .lineLimit(3).truncationMode(.middle)
                    if let s = info.subtitle {
                        Text(t(s)).jt(14, digits: true).foregroundColor(Palette.text2).lineSpacing(2)
                    }
                }
                .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
                if info.remote { RemoteArt() }
            }
            Spacer(minLength: compact ? 10 : 18)
            if let step = info.step { steps(step) } else if !info.chips.isEmpty { ChipRow(chips: info.chips) }
        }
        .padding(.horizontal, 18).padding(.vertical, 16)
        .frame(minHeight: compact ? 132 : 186)
        .overlay(alignment: .bottom) {
            if let progress = info.progress { ProgressLine(value: progress(now)) }
        }
    }

    private var tint: Color {
        switch info.tone {
        case .plain: return Palette.text2
        case .live: return Palette.amberText
        case .fail: return Palette.red
        }
    }

    private var eyebrow: some View {
        HStack(spacing: 7) {
            Circle().fill(tint).frame(width: 7, height: 7)
            Text(info.eyebrow).jt(13, .semibold).foregroundColor(tint).fixedSize(horizontal: false, vertical: true)
        }
    }

    @ViewBuilder private func meta(_ now: Date) -> some View {
        if let m = info.meta?(now) { Text(m).jt(13, digits: true).foregroundColor(Palette.text2) }
    }

    private func steps(_ current: Int) -> some View {
        let names = ["网络", "接收端", info.thirdStep]
        return HStack(spacing: 8) {
            ForEach(0..<3, id: \.self) { i in
                if i > 0 { Rectangle().fill(Palette.screenLine).frame(maxWidth: 26).frame(height: 1) }
                HStack(spacing: 5) {
                    Image(systemName: i < current ? "checkmark.circle.fill" : i == current ? "circle.dotted" : "circle")
                        .jt(12, limit: 1.4)
                    Text(names[i]).jt(12, i == current ? .semibold : .regular, limit: 1.5)
                }
                .foregroundColor(i <= current ? Palette.amberText : Palette.text3)
                .accessibilityLabel(i < current ? "\(names[i])好了" : i == current ? "正在等\(names[i])" : "")
            }
        }
    }

    private var backdrop: some View {
        ZStack {
            Palette.screenBg
            GeometryReader { g in
                let fail = info.tone == .fail
                let casting = info.tone == .live && info.step == nil
                EllipticalGradient(stops: [
                    .init(color: (fail ? Palette.red : Palette.glow).opacity(casting ? 0.34 : 0.2), location: 0),
                    .init(color: (fail ? Palette.red : Palette.glow).opacity(fail ? 0.05 : 0.07), location: 0.5),
                    .init(color: .clear, location: 0.85),
                ], center: .center, startRadiusFraction: 0, endRadiusFraction: 0.5)
                .frame(width: g.size.width * 1.7, height: g.size.height * 1.4)
                .position(x: g.size.width / 2, y: g.size.height * 1.12)
                .opacity(casting && breathe ? 0.65 : 1)
                if info.sweeping, !reduceMotion { Sweep() }
            }
        }
        .onAppear {
            guard !reduceMotion else { return }
            withAnimation(.easeInOut(duration: 2.4).repeatForever(autoreverses: true)) { breathe = true }
        }
    }
}

/// 搜索时从左扫到右的光。
private struct Sweep: View {
    @State private var on = false
    var body: some View {
        GeometryReader { g in
            LinearGradient(colors: [.clear, Palette.glow.opacity(0.12), .clear], startPoint: .leading, endPoint: .trailing)
                .frame(width: g.size.width * 0.4)
                .offset(x: on ? g.size.width : -g.size.width * 0.4)
                .onAppear { withAnimation(.easeInOut(duration: 1.6).repeatForever(autoreverses: false)) { on = true } }
        }
    }
}

private struct ProgressLine: View {
    var value: Double?
    @State private var slide = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        GeometryReader { g in
            Palette.progTrack
            if let value {
                Palette.glow.frame(width: g.size.width * min(1, max(0, value))).animation(.linear(duration: 1), value: value)
            } else if !reduceMotion {
                Palette.glow.frame(width: g.size.width * 0.3).offset(x: slide ? g.size.width : -g.size.width * 0.3)
                    .onAppear { withAnimation(.easeInOut(duration: 1.4).repeatForever(autoreverses: false)) { slide = true } }
            }
        }
        .frame(height: 3).clipped().accessibilityHidden(true)
    }
}

/// 遥控器示意，亮着的是「确认」键。
struct RemoteArt: View {
    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 14, style: .continuous).fill(Palette.surface2)
            RoundedRectangle(cornerRadius: 14, style: .continuous).strokeBorder(Palette.line2, lineWidth: 1.5)
            VStack(spacing: 9) {
                Circle().fill(Palette.text3.opacity(0.5)).frame(width: 6, height: 6)
                ZStack {
                    Circle().strokeBorder(Palette.text3.opacity(0.6), lineWidth: 1.5).frame(width: 36, height: 36)
                    Circle().fill(Palette.glow).frame(width: 18, height: 18)
                }
                HStack(spacing: 8) {
                    Circle().fill(Palette.text3.opacity(0.5)).frame(width: 7, height: 7)
                    Circle().fill(Palette.text3.opacity(0.5)).frame(width: 7, height: 7)
                }
                Capsule().fill(Palette.text3.opacity(0.35)).frame(width: 18, height: 4)
            }
        }
        .frame(width: 52, height: 104)
        .accessibilityHidden(true)
    }
}
