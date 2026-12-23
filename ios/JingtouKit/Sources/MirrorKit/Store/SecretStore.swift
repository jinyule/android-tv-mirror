import Foundation
import Security

/// 存电视发的信任密钥（按 tvId）。存不进时返回 false，调用方退到共享组文件。
public protocol SecretStore: AnyObject, Sendable {
    func get(_ account: String) -> String?
    func set(_ account: String, _ value: String) -> Bool
    func remove(_ account: String)
}

/// 钥匙串。访问组直接用共享组的名字：iOS 上 App Group 本身就能当钥匙串访问组，
/// 不必另外申请 keychain-access-groups，App 和直播扩展都读得到。首次解锁后可读，锁屏时扩展也能用；不进备份、不同步。
public final class KeychainSecrets: SecretStore {
    private let group: String?
    private let service = "com.jinyule.mirror.trust"

    public init(accessGroup: String?) { group = accessGroup }

    private func query(_ account: String) -> [CFString: Any] {
        var q: [CFString: Any] = [kSecClass: kSecClassGenericPassword, kSecAttrService: service,
                                  kSecAttrAccount: account, kSecUseDataProtectionKeychain: true]
        if let g = group { q[kSecAttrAccessGroup] = g }
        return q
    }

    public func get(_ account: String) -> String? {
        var q = query(account)
        q[kSecReturnData] = true
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let d = out as? Data else { return nil }
        return String(data: d, encoding: .utf8)
    }

    public func set(_ account: String, _ value: String) -> Bool {
        let data: [CFString: Any] = [kSecValueData: Data(value.utf8),
                                     kSecAttrAccessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        var r = SecItemUpdate(query(account) as CFDictionary, data as CFDictionary)
        if r == errSecItemNotFound { r = SecItemAdd(query(account).merging(data) { $1 } as CFDictionary, nil) }
        if r != errSecSuccess { Log.warn("钥匙串写不进（\(r)），改存共享组文件") }
        return r == errSecSuccess
    }

    public func remove(_ account: String) { SecItemDelete(query(account) as CFDictionary) }
}

/// 不用钥匙串：密钥都存在共享组文件里（单测、命令行工具）。
public final class NoSecrets: SecretStore {
    public init() {}
    public func get(_ account: String) -> String? { nil }
    public func set(_ account: String, _ value: String) -> Bool { false }
    public func remove(_ account: String) {}
}
