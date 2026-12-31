import ReplayKit
import SwiftUI
import UIKit

/// iOS 27 之前必须由用户点 RPSystemBroadcastPickerView。透明覆盖主按钮，保留系统触摸与无障碍事件。
struct BroadcastButton<Label: View>: View {
    /// 换团队签名时包名会变，所以从 Info.plist 读。
    static var extensionId: String {
        Bundle.main.object(forInfoDictionaryKey: "JingtouBroadcastBundleId") as? String ?? (Bundle.main.bundleIdentifier ?? "") + ".broadcast"
    }

    var accessibilityLabel, identifier: String
    var willStart: () -> Void // 手指点下去、系统框弹出来之前：把投到哪台电视先存好。
    @ViewBuilder var label: Label
    var body: some View {
        label.allowsHitTesting(false).accessibilityHidden(true)
            .overlay(Picker(label: accessibilityLabel, identifier: identifier, willStart: willStart))
    }

    private struct Picker: UIViewRepresentable {
        var label, identifier: String
        var willStart: () -> Void
        func makeUIView(context: Context) -> PickerHost { PickerHost() }
        func updateUIView(_ view: PickerHost, context: Context) {
            view.willStart = willStart
            view.identifier = identifier
            view.spoken = label
        }
    }
}

/// 系统按钮默认只有中间一小块能点，这里把它撑满整个主按钮，图标藏掉。
final class PickerHost: UIView {
    var willStart: () -> Void = {}
    var identifier = ""
    var spoken = "" { didSet { dress() } }
    private let picker = RPSystemBroadcastPickerView(frame: .zero)

    override init(frame: CGRect) {
        super.init(frame: frame)
        picker.preferredExtension = BroadcastButton<EmptyView>.extensionId
        picker.showsMicrophoneButton = false
        picker.backgroundColor = .clear
        addSubview(picker)
        dress()
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:) 没有用到") }

    override func layoutSubviews() {
        super.layoutSubviews()
        picker.frame = bounds
        dress()
    }

    private var button: UIButton? {
        func find(_ v: UIView) -> UIButton? {
            if let b = v as? UIButton { return b }
            for s in v.subviews { if let b = find(s) { return b } }
            return nil
        }
        return find(picker)
    }

    private func dress() {
        guard let b = button else { return }
        b.frame = picker.bounds
        b.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        for state in [UIControl.State.normal, .highlighted, .selected, .disabled] { b.setImage(UIImage(), for: state) }
        b.imageView?.alpha = 0
        b.tintColor = .clear
        b.accessibilityLabel = spoken
        b.accessibilityIdentifier = identifier
        b.accessibilityTraits = .button
        b.removeTarget(self, action: #selector(touched), for: .touchDown)
        b.removeTarget(self, action: #selector(touched), for: .primaryActionTriggered)
        b.addTarget(self, action: #selector(touched), for: .touchUpInside)
    }

    @objc private func touched() { willStart() }
}
