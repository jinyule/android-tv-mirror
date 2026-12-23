import ReplayKit
import SwiftUI
import UIKit

/// 系统的直播按钮，包成和主按钮一样的样子。
///
/// iOS 27 之前，投整个屏幕只能由用户的手指点系统自己的 RPSystemBroadcastPickerView 来开始，App 不能替用户点。
/// 所以把它透明地盖在画好的按钮上：看到的是我们的样子，点到的是系统的按钮，弹出来直接就是镜投的直播扩展。
struct BroadcastButton<Label: View>: View {
    /// 换团队签名时包名会变，所以从 Info.plist 读。
    static var extensionId: String {
        Bundle.main.object(forInfoDictionaryKey: "JingtouBroadcastBundleId") as? String ?? (Bundle.main.bundleIdentifier ?? "") + ".broadcast"
    }

    var accessibilityLabel: String
    var identifier: String
    /// 手指点下去、系统框弹出来之前：把投到哪台电视先存好。
    var willStart: () -> Void
    @ViewBuilder var label: Label

    var body: some View {
        label
            .allowsHitTesting(false)
            .accessibilityHidden(true)
            .overlay(Picker(label: accessibilityLabel, identifier: identifier, willStart: willStart))
    }

    private struct Picker: UIViewRepresentable {
        var label: String
        var identifier: String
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
