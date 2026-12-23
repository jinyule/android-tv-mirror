import SwiftUI

/// 第一次打开：是什么、电视要准备什么、系统接下来会问什么。
struct WelcomeView: View {
    @EnvironmentObject private var model: AppModel
    @State private var page: Int
    @Environment(\.openURL) private var openURL

    init(page: Int = 0) { _page = State(initialValue: page) }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                if page > 0 {
                    Button { withAnimation { page -= 1 } } label: {
                        Image(systemName: "chevron.left").font(.system(size: 18, weight: .semibold)).foregroundColor(Palette.text2)
                            .frame(width: 48, height: 48)
                    }
                    .accessibilityLabel("上一页")
                }
                Spacer()
                HStack(spacing: 7) {
                    ForEach(0..<3, id: \.self) { i in
                        Capsule().fill(i == page ? Palette.amber : Palette.surface3).frame(width: i == page ? 22 : 7, height: 7)
                    }
                }
                .accessibilityElement().accessibilityLabel("第 \(page + 1) 页，共 3 页")
                Spacer()
                if page > 0 { Color.clear.frame(width: 48, height: 48) }
            }
            .frame(height: 48).padding(.horizontal, 8).padding(.top, 6)
            .clearOfWindowControls()
            GeometryReader { g in
                ScrollView {
                    Group {
                        switch page {
                        case 0: intro
                        case 1: prepare
                        default: permission
                        }
                    }
                    .padding(.horizontal, 26).padding(.vertical, 20)
                    .frame(maxWidth: 520)
                    .frame(maxWidth: .infinity, minHeight: g.size.height)
                }
            }
            Button {
                if page < 2 { withAnimation { page += 1 } } else { model.finishWelcome() }
            } label: {
                CtaLabel(title: page == 0 ? "开始" : page == 1 ? "电视上装好了" : "去找电视")
            }
            .buttonStyle(PressScale())
            .frame(maxWidth: 480)
            .padding(.horizontal, 20).padding(.bottom, 22).padding(.top, 8)
        }
        .background(Palette.bg.ignoresSafeArea())
    }

    private var intro: some View {
        VStack(alignment: .leading, spacing: 22) {
            HeroArt()
            title(t("把手机的画面\n投到电视上"))
            Text(t("看剧、玩游戏、给家人看照片，手机上有什么，电视上就有什么。")).jt(16).foregroundColor(Palette.text2).lineSpacing(4)
            Promises()
        }
    }

    private var prepare: some View {
        VStack(alignment: .leading, spacing: 20) {
            title("先准备好电视")
            item("1", "电视上装好「镜投接收端」", "安卓电视、安卓电视盒子都行。装好以后在电视上打开它，会看到一个二维码。")
            PillButton(title: "还没装，看怎么装", icon: "safari") { openURL(AppInfo.tvInstall) }.padding(.leading, 40)
            item("2", t("手机和电视连同一个 Wi‑Fi"), "电视插着网线也行，只要是同一个路由器。")
        }
    }

    private var permission: some View {
        VStack(alignment: .leading, spacing: 20) {
            title("接下来，系统会问你三件事")
            permit("wifi", "查找本地网络上的设备", "点「允许」。不允许，镜投就找不到电视。")
            permit("camera", "使用相机", "扫电视上的码时才问，点「允许」。镜投不拍照，也不保存画面。")
            permit("bell", "发送通知", "投屏断了会告诉你，还能从通知里停止投屏。不允许也照样能投。")
            Text("点错了也没关系，之后在系统的「设置」里找到「镜投」就能改。").jt(14).foregroundColor(Palette.text3).lineSpacing(3)
        }
    }

    private func title(_ s: String) -> some View {
        Text(s).jt(28, .bold, limit: 1.6).foregroundColor(Palette.text1).lineSpacing(3)
            .fixedSize(horizontal: false, vertical: true).accessibilityAddTraits(.isHeader)
    }

    private func item(_ n: String, _ a: String, _ b: String) -> some View {
        HStack(alignment: .top, spacing: 14) {
            Text(n).jt(14, .bold, limit: 1.5).foregroundColor(Palette.ink).frame(width: 26, height: 26).background(Circle().fill(Palette.amber))
            VStack(alignment: .leading, spacing: 5) {
                Text(a).jt(17, .semibold).foregroundColor(Palette.text1)
                Text(b).jt(15).foregroundColor(Palette.text2).lineSpacing(3)
            }
            .fixedSize(horizontal: false, vertical: true)
        }
        .accessibilityElement(children: .combine)
    }

    private func permit(_ icon: String, _ a: String, _ b: String) -> some View {
        HStack(alignment: .top, spacing: 14) {
            Image(systemName: icon).font(.system(size: 19)).foregroundColor(Palette.amberText).frame(width: 42, height: 42)
                .background(RoundedRectangle(cornerRadius: 11, style: .continuous).fill(Palette.amberSoft))
            VStack(alignment: .leading, spacing: 5) {
                Text(a).jt(17, .semibold).foregroundColor(Palette.text1)
                Text(b).jt(15).foregroundColor(Palette.text2).lineSpacing(3)
            }
            .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
        .padding(14).card()
        .accessibilityElement(children: .combine)
    }
}

/// 手机把光投到电视上。
private struct HeroArt: View {
    var body: some View {
        Canvas { ctx, size in
            let w = size.width, h = size.height
            let tv = CGRect(x: w * 0.38, y: h * 0.1, width: w * 0.58, height: h * 0.66)
            let phone = CGRect(x: w * 0.06, y: h * 0.34, width: h * 0.32, height: h * 0.6)
            var beam = Path()
            beam.move(to: CGPoint(x: phone.midX, y: phone.midY - 6))
            beam.addLine(to: CGPoint(x: tv.maxX - 14, y: tv.minY + 14))
            beam.addLine(to: CGPoint(x: tv.maxX - 14, y: tv.maxY - 14))
            beam.addLine(to: CGPoint(x: phone.midX, y: phone.midY + 10))
            beam.closeSubpath()
            ctx.fill(Path(roundedRect: tv, cornerRadius: 12), with: .color(Palette.surface2))
            ctx.fill(beam, with: .linearGradient(Gradient(colors: [Palette.amber.opacity(0.95), Palette.amber.opacity(0.25)]),
                                                startPoint: CGPoint(x: phone.midX, y: 0), endPoint: CGPoint(x: tv.maxX, y: 0)))
            ctx.stroke(Path(roundedRect: tv, cornerRadius: 12), with: .color(Palette.text1), lineWidth: 4)
            var stand = Path()
            stand.move(to: CGPoint(x: tv.midX - 34, y: tv.maxY + 16))
            stand.addLine(to: CGPoint(x: tv.midX + 34, y: tv.maxY + 16))
            ctx.stroke(stand, with: .color(Palette.text1), style: StrokeStyle(lineWidth: 4, lineCap: .round))
            ctx.fill(Path(roundedRect: phone, cornerRadius: 10), with: .color(Palette.bg))
            ctx.fill(Path(roundedRect: phone.insetBy(dx: 5, dy: 5), cornerRadius: 6), with: .color(Palette.amberSoft))
            ctx.stroke(Path(roundedRect: phone, cornerRadius: 10), with: .color(Palette.text1), lineWidth: 4)
        }
        .frame(maxWidth: 340).frame(height: 170)
        .frame(maxWidth: .infinity)
        .accessibilityHidden(true)
    }
}
