import SwiftUI

/// 第一次打开：是什么、电视要准备什么、系统接下来会问什么。
struct WelcomeView: View {
    @EnvironmentObject private var model: AppModel
    @State private var page: Int

    init(page: Int = 0) { _page = State(initialValue: page) }

    var body: some View {
        ScrollView {
            VStack(spacing: 36) {
                switch page {
                case 0:
                    VStack(spacing: 16) {
                        BrandMark(size: 72)
                        title("欢迎使用镜投")
                    }
                    rows {
                        item("tv", t("手机上有什么，电视上就有什么"), "看剧、玩游戏、给家人看照片，画面和声音一起投过去。")
                        item("gift", "免费，没有广告", "没有会员，也没有试用后自动扣钱。")
                        item("hand.raised", "不用注册", "不要手机号。画面只送到你家的电视，不会发到网上。")
                    }
                case 1:
                    title("先准备好电视")
                    rows {
                        VStack(alignment: .leading, spacing: 8) {
                            item("tv", "电视上装好「镜投接收端」", "安卓电视、安卓电视盒子都行。")
                            Link("还没装，看怎么装", destination: AppInfo.tvInstall).font(.subheadline.weight(.semibold)).padding(.leading, 60)
                        }
                        item("qrcode", "在电视上打开它", "会看到一个二维码。")
                        item("wifi", t("手机和电视连同一个 Wi‑Fi"), "电视插着网线也行，只要是同一个路由器。")
                    }
                default:
                    title("系统会问你三件事")
                    rows {
                        item("wifi", "查找本地网络上的设备", "点「允许」。不允许，镜投就找不到电视。")
                        item("camera", "使用相机", "扫电视上的码时才问，点「允许」。镜投不拍照，也不保存画面。")
                        item("bell.badge", "发送通知", "投屏断了会告诉你，还能从通知里停止投屏。不允许也照样能投。")
                        Text("点错了也没关系，之后在系统的「设置」里找到「镜投」就能改。").font(.footnote).foregroundColor(.secondary)
                    }
                }
            }
            .frame(maxWidth: 440).frame(maxWidth: .infinity)
            .padding(.horizontal, 28).padding(.top, page == 0 ? 72 : 64).padding(.bottom, 24)
        }
        .overlay(alignment: .topLeading) {
            if page > 0 {
                HStack {
                    Button { withAnimation { page -= 1 } } label: {
                        Image(systemName: "chevron.left").font(.body.weight(.semibold)).frame(width: 44, height: 44)
                    }
                    .accessibilityLabel("上一页")
                    Spacer()
                }
                .padding(.horizontal, 8).clearOfWindowControls()
            }
        }
        .bottomBar {
            Dock.Bar {
                Button {
                    if page < 2 { withAnimation { page += 1 } } else { model.finishWelcome() }
                } label: { BigLabel(title: "继续") }
                    .prominentButton().accessibilityIdentifier(ID.next)
            }
        }
        .background(Color(.systemBackground).ignoresSafeArea())
    }

    private func title(_ s: String) -> some View {
        Text(s).font(.largeTitle.bold()).multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true).accessibilityAddTraits(.isHeader)
    }

    private func rows<C: View>(@ViewBuilder _ content: () -> C) -> some View {
        VStack(alignment: .leading, spacing: 26) { content() }.frame(maxWidth: .infinity, alignment: .leading)
    }

    private func item(_ icon: String, _ a: String, _ b: String) -> some View {
        HStack(alignment: .center, spacing: 16) {
            Image(systemName: icon).font(.title).foregroundColor(Brand.accent).frame(width: 44).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(a).font(.headline)
                Text(b).font(.subheadline).foregroundColor(.secondary)
            }
            .fixedSize(horizontal: false, vertical: true)
        }
        .accessibilityElement(children: .combine)
    }
}
