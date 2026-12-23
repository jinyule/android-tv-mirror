import SwiftUI

/// 首页最上面一格写什么。
struct StatusInfo {
    enum Tone { case plain, live, fail }
    struct Chip: Hashable { var text: String; var warn = false }

    var eyebrow: String
    var tone: Tone = .plain
    /// 右上角的字，每秒刷新。
    var meta: ((Date) -> String?)?
    var title: String
    var subtitle: String?
    var chips: [Chip] = []
    /// 三步走到第几步（0、1、2）。
    var step: Int?
    var thirdStep = "画面"
    /// 进度：nil 不画，返回 nil 表示说不准到哪了。
    var progress: ((Date) -> Double?)?
    var remote = false
    var sweeping = false
    /// 正在投：从什么时候开始，用来大字计时。
    var since: Date?
}

/// 现在是什么状态、投到哪台。
struct StatusRow: View {
    var info: StatusInfo
    /// 时长放在电视名右边，省一行高度。
    var timerBeside = false

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { content(now: $0.date) }
            .accessibilityElement(children: .combine)
    }

    private func content(now: Date) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            EndsRow(spacing: 8) {
                HStack(alignment: .firstTextBaseline, spacing: 6) {
                    Image(systemName: "circle.fill").font(.system(size: 8)).foregroundColor(dot).accessibilityHidden(true)
                    Text(info.eyebrow).foregroundColor(info.tone == .fail ? .primary : .secondary)
                }
            } tail: {
                if let m = info.meta?(now) { Text(m).foregroundColor(.secondary).monospacedDigit() }
            }
            .font(.subheadline)
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 3) {
                    Text(t(info.title)).font(.title2.bold())
                    if let s = info.subtitle { Text(t(s)).font(.subheadline).foregroundColor(.secondary).monospacedDigit() }
                }
                .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
                if info.remote {
                    Image(systemName: "appletvremote.gen2").font(.largeTitle).foregroundColor(Brand.accent).accessibilityHidden(true)
                } else if info.sweeping || waiting(now) {
                    ProgressView()
                } else if timerBeside, let since = info.since {
                    timer(since, now)
                }
            }
            if !timerBeside, let since = info.since { timer(since, now) }
            if let step = info.step {
                Text("第 \(step + 1) 步，共 3 步：\(["连上网络", "等接收端启动", info.thirdStep == "画面" ? "等画面" : info.thirdStep][step])")
                    .font(.footnote).foregroundColor(.secondary)
            } else if !info.chips.isEmpty {
                chips.font(.footnote).fixedSize(horizontal: false, vertical: true)
            }
            if let v = info.progress?(now) { ProgressView(value: min(1, max(0, v))).tint(Brand.amber) }
        }
        .padding(.vertical, 6)
    }

    private func timer(_ since: Date, _ now: Date) -> some View {
        Text(clock(since: since, now: now)).font(.largeTitle.weight(.semibold)).monospacedDigit()
            .accessibilityLabel("已投 " + clock(since: since, now: now))
    }

    /// 还说不准到哪一步：转圈，不画空的进度条。
    private func waiting(_ now: Date) -> Bool { info.progress.map { $0(now) == nil } ?? false }

    private var chips: Text {
        info.chips.enumerated().reduce(Text(verbatim: "")) { all, c in
            all + Text(verbatim: c.offset == 0 ? "" : " · ").foregroundColor(.secondary)
                + Text(verbatim: c.element.text).foregroundColor(c.element.warn ? .primary : .secondary).fontWeight(c.element.warn ? .semibold : .regular)
        }
    }

    private var dot: Color {
        switch info.tone {
        case .plain: return Color(.systemGray)
        case .live: return .green
        case .fail: return .red
        }
    }
}
