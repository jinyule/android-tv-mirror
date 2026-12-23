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
        // 旧系统会在右边多放一个隔空播放按钮，和镜投无关，点了反而把声音带走。这个属性标了过时，用键值设才不报警告
        v.setValue(false, forKey: "showsRouteButton")
        #endif
        v.tintColor = UIColor(Palette.amber)
        return v
    }

    func updateUIView(_ v: UIView, context: Context) {}
}
