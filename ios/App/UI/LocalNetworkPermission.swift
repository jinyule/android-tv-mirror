import Darwin
import Foundation
import Network

/// 「本地网络」权限没有直接查询的接口：试着连一下自己网段里的地址，系统会说是不是被用户拒绝了。
@MainActor
final class LocalNetworkPermission: ObservableObject {
    /// 用户明确不允许。还没问、或者看不出来时都是 false，不拦用户。
    @Published private(set) var denied = false
    private var probe: NWConnection?
    private var timeout: Task<Void, Never>?
    private let fixed: Bool?

    init(fixed: Bool? = nil) {
        self.fixed = fixed
        denied = fixed ?? false
    }

    func check() {
        guard fixed == nil, probe == nil, let host = Self.neighbour() else { return }
        let c = NWConnection(host: NWEndpoint.Host(host), port: 9, using: .udp)
        probe = c
        c.stateUpdateHandler = { [weak self, weak c] state in
            let refused = c?.currentPath?.unsatisfiedReason == .localNetworkDenied
            Task { @MainActor in
                guard let self, let c, self.probe === c else { return }
                switch state {
                case .ready: self.finish(denied: false)
                case .waiting, .failed: if refused { self.finish(denied: true) }
                default: break
                }
            }
        }
        c.start(queue: .global(qos: .utility))
        // 系统正在问用户的时候两边都不会来，等一会儿就算了，下次回到前台再查
        timeout = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 6_000_000_000)
            if !Task.isCancelled { self?.finish(denied: nil) }
        }
    }

    private func finish(denied: Bool?) {
        timeout?.cancel()
        probe?.cancel()
        probe = nil
        if let denied, denied != self.denied { self.denied = denied }
    }

    /// Wi‑Fi 网段里随便一个别的地址。
    private static func neighbour() -> String? {
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0 else { return nil }
        defer { freeifaddrs(head) }
        var p = head
        while let i = p {
            defer { p = i.pointee.ifa_next }
            guard String(cString: i.pointee.ifa_name) == "en0", let sa = i.pointee.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET),
                  let ma = i.pointee.ifa_netmask else { continue }
            let addr = sa.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { UInt32(bigEndian: $0.pointee.sin_addr.s_addr) }
            let mask = ma.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { UInt32(bigEndian: $0.pointee.sin_addr.s_addr) }
            guard mask != 0, mask < 0xFFFF_FFFC else { return nil }
            let first = (addr & mask) + 1
            let pick = first == addr ? first + 1 : first
            return [24, 16, 8, 0].map { String((pick >> UInt32($0)) & 0xFF) }.joined(separator: ".")
        }
        return nil
    }
}
