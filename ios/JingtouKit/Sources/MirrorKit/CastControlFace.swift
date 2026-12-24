import Foundation
#if os(iOS)
import WidgetKit
#endif

/// 控制中心按钮上显示的样子，从共享的会话快照来。
public struct CastControlFace: Equatable, Sendable {
    public static let kind = "com.jinyule.mirror.cast"
    public static let idle = CastControlFace(nil)
    /// 按了开始，镜投正在打开。
    public static let opening = CastControlFace(isOn: true, text: "正在打开镜投")

    /// 正在连、正在投、正在重连都算开着，这时按一下是停。
    public let isOn: Bool
    public let text: String
    /// 「按住以……」后面接的话，也是旁白念的动作。
    public var hint: String { isOn ? "停止投屏" : "开始投屏" }

    /// 中号按钮的第二行只放得下 7 个字宽，系统又只从末尾截：先截好，短号才留得住。
    /// 旁白也只念看得见的字：在按钮里另写读屏文字，系统不认（iOS 26.5 试过）。
    static let nameWidth = 7
    /// 字号调大以后：系统缩字有下限，放得下的字变少；到了辅助功能的字号，多出来的直接画到按钮外面。
    static let bigTextNameWidth = 6

    private init(isOn: Bool, text: String) {
        self.isOn = isOn
        self.text = text
    }

    /// - Parameter bigText: 系统字号比默认的大
    public init(_ snap: SessionSnapshot?, bigText: Bool = false) {
        isOn = snap?.phase.isActive ?? false
        switch snap?.phase {
        case .connecting, .waitingConfirm: text = "正在连接"
        case .reconnecting: text = "正在重连"
        case .streaming:
            // 按钮亮着就是在投，字只写哪台，和系统的无线局域网按钮一样
            text = snap?.tv?.shown.fitted(bigText ? Self.bigTextNameWidth : Self.nameWidth) ?? "正在投屏"
        case .idle, .denied, .ended, nil: text = "开始投屏"
        }
    }
}

/// 按钮不会自己看状态，变了要叫系统来重新问。会话跑在哪个进程就由哪个进程叫；先写好共享文件再叫。
public final class CastControlRefresher: Sendable {
    private let shown = Locked<CastControlFace?>(nil)
    private let reload: @Sendable () -> Void

    public convenience init() { self.init { Self.reloadControl() } }

    init(reload: @escaping @Sendable () -> Void) { self.reload = reload }

    /// 会话每报一次快照就叫一次；样子没变就不打扰系统。第一次总会叫：上次被系统杀掉时，按钮可能还停在「正在投」。
    public func update(_ snapshot: SessionSnapshot?) {
        let face = CastControlFace(snapshot)
        let changed: Bool = shown.with {
            defer { $0 = face }
            return $0 != face
        }
        if changed { reload() }
    }

    /// 不管样子变没变，都叫系统来重新问一次。
    public static func reloadControl() {
        #if os(iOS)
        if #available(iOS 26, *) { ControlCenter.shared.reloadControls(ofKind: CastControlFace.kind) }
        #endif
    }
}
