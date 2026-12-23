import SwiftUI

/// 镜投标志，照 sender 的 ic_mark / ic_mark_light 矢量重画（24 × 24）。
struct BrandMark: View {
    var size: CGFloat = 26
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        let stroke = Palette.text1
        let beam = scheme == .dark ? Color(argb: 0xFFF3B54A) : Color(argb: 0xFFB97A14)
        Canvas { ctx, canvas in
            ctx.scaleBy(x: canvas.width / 24, y: canvas.height / 24)
            var screen = Path()
            screen.move(to: CGPoint(x: 10.5, y: 4.5))
            screen.addLine(to: CGPoint(x: 20, y: 4.5))
            screen.addArc(center: CGPoint(x: 20, y: 6.5), radius: 2, startAngle: .degrees(-90), endAngle: .degrees(0), clockwise: false)
            screen.addLine(to: CGPoint(x: 22, y: 16.5))
            screen.addArc(center: CGPoint(x: 20, y: 16.5), radius: 2, startAngle: .degrees(0), endAngle: .degrees(90), clockwise: false)
            screen.addLine(to: CGPoint(x: 10.5, y: 18.5))
            ctx.stroke(screen, with: .color(stroke), style: StrokeStyle(lineWidth: 1.8, lineCap: .round))

            var light = Path()
            light.move(to: CGPoint(x: 8.5, y: 11.2))
            light.addLine(to: CGPoint(x: 19.5, y: 7.2))
            light.addLine(to: CGPoint(x: 19.5, y: 15.8))
            light.addLine(to: CGPoint(x: 8.5, y: 13.4))
            light.closeSubpath()
            ctx.fill(light, with: .color(beam))

            let phone = Path(roundedRect: CGRect(x: 2, y: 7.5, width: 5.5, height: 11), cornerRadius: 1.6)
            ctx.stroke(phone, with: .color(stroke), lineWidth: 1.8)

            var stand = Path()
            stand.move(to: CGPoint(x: 12, y: 21))
            stand.addLine(to: CGPoint(x: 20, y: 21))
            ctx.stroke(stand, with: .color(stroke), style: StrokeStyle(lineWidth: 1.6, lineCap: .round))
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true)
    }
}
