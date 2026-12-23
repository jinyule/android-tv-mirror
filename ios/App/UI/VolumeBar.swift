import MediaPlayer
import SwiftUI

/// 系统自己的音量条（模拟器里没有音量，显示一条占位的线）。
struct VolumeBar: UIViewRepresentable {
    func makeUIView(context: Context) -> UIView {
        #if targetEnvironment(simulator)
        let v = UISlider()
        v.value = 0.4
        v.isUserInteractionEnabled = false
        #else
        let v = MPVolumeView()
        #endif
        v.tintColor = UIColor(Palette.amber)
        return v
    }

    func updateUIView(_ v: UIView, context: Context) {}
}
