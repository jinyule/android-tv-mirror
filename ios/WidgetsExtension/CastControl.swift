import MirrorKit
import SwiftUI
import WidgetKit

@main
struct JingtouWidgets: WidgetBundle {
    var body: some Widget {
        CastControl()
        CastCard()
    }
}

/// 控制中心、锁屏、操作按钮上的「镜投」：没在投时打开镜投开始，正在投时按一下就停。
struct CastControl: ControlWidget {
    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(kind: CastControlFace.kind, provider: Provider()) { face in
            ControlWidgetToggle(isOn: face.isOn, action: ToggleCastIntent()) {
                Text("镜投")
            } valueLabel: { on in
                // 刚按下去还没有新状态时，系统先用按完的样子问一次
                let face = on == face.isOn ? face : (on ? .opening : .idle)
                Label(face.text, systemImage: on ? "tv.fill" : "tv").controlWidgetActionHint(face.hint)
            }
            .tint(Tint.amber)
        }
        .displayName("镜投")
        .description("按一下打开镜投，投到选好的电视；投着的时候按一下就停。")
    }

    struct Provider: ControlValueProvider {
        var previewValue: CastControlFace { .idle }

        func currentValue() async throws -> CastControlFace {
            let bigText = await MainActor.run { UITraitCollection.current.preferredContentSizeCategory > .large }
            return CastControlFace(CastLink.casting, bigText: bigText)
        }
    }
}
