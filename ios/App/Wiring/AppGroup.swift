import Foundation

/// 共享组和扩展的名字都从 Info.plist 读，换团队签名时只改 Local.xcconfig。
enum AppGroup {
    static let identifier = Bundle.main.object(forInfoDictionaryKey: "JingtouAppGroup") as? String ?? ""
    static let broadcastBundleId = Bundle.main.object(forInfoDictionaryKey: "JingtouBroadcastBundleId") as? String ?? ""

    static var containerURL: URL? {
        FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: identifier)
    }
}
