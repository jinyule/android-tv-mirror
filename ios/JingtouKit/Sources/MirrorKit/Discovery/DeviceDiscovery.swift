import Darwin
import Foundation

/// 搜到的一台电视。
public struct FoundTv: Equatable, Sendable {
    /// 电视自报的名字（已去老前缀），取不到时为 nil。
    public let name: String?
    public let host: String
    /// 电视自报的 TCP 端口。
    public let port: Int
    public let tvId: String?

    init(name: String?, host: String, port: Int, tvId: String?) {
        self.name = TvBook.displayName(name)
        self.host = host
        self.port = port
        self.tvId = tvId
    }

    var displayName: String { name ?? TvBook.addressText(host, port) }
}

/// 能不能连本地网络。系统没有直接的查询接口，靠真的往局域网发一个包来判断。
public enum LocalNetworkAccess: Sendable {
    case allowed
    /// 有局域网但包发不出去：用户没允许「本地网络」，或者系统的询问框还没点。
    case blocked
    /// 没连 Wi-Fi 或有线。
    case noNetwork

    /// 第一次调用会让系统弹出询问框（要在 App 打开着时）。不阻塞。
    public static func check() -> LocalNetworkAccess {
        let nets = LanInterface.current()
        if nets.isEmpty { return .noNetwork }
        return nets.contains { DeviceDiscovery.probe($0) } ? .allowed : .blocked
    }
}

/// 本机的一个局域网接口。
struct LanInterface: Equatable {
    var name: String
    var index: UInt32
    var ip: UInt32
    var prefix: Int

    func contains(_ other: UInt32) -> Bool {
        let mask: UInt32 = prefix == 0 ? 0 : ~0 << UInt32(32 - prefix)
        return ip & mask == other & mask
    }

    /// 去这个地址走第几个接口：在谁的网段里就走谁；都不在就走第一个接口的网关。
    static func via(_ ip: UInt32, _ list: [LanInterface]) -> Int? {
        list.firstIndex { $0.contains(ip) } ?? (list.isEmpty ? nil : 0)
    }

    /// 绑上以后只从这个接口收发，开着代理、VPN 时也不会从隧道里出去。false 是绑不上，这个 socket 就别用了。
    func bind(_ fd: Int32) -> Bool { index != 0 && setOption(fd, IPPROTO_IP, IP_BOUND_IF, Int32(bitPattern: index)) == 0 }

    /// Wi-Fi / 有线（en*）和个人热点（bridge*）；不要蜂窝、VPN、回环。
    static func current() -> [LanInterface] {
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0 else { return [] }
        defer { freeifaddrs(list) }
        var out: [LanInterface] = []
        var p = list
        while let i = p?.pointee {
            p = i.ifa_next
            let name = String(cString: i.ifa_name)
            guard let a = i.ifa_addr, a.pointee.sa_family == UInt8(AF_INET), let m = i.ifa_netmask,
                  Int32(i.ifa_flags) & (IFF_UP | IFF_RUNNING) == IFF_UP | IFF_RUNNING,
                  name.hasPrefix("en") || name.hasPrefix("bridge") else { continue }
            func ip(_ s: UnsafeMutablePointer<sockaddr>) -> UInt32 {
                s.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { UInt32(bigEndian: $0.pointee.sin_addr.s_addr) }
            }
            let addr = ip(a)
            if addr >> 16 == 0xA9FE { continue } // 169.254：没拿到地址
            out.append(LanInterface(name: name, index: if_nametoindex(name), ip: addr, prefix: ip(m).nonzeroBitCount))
        }
        return out
    }
}

/// 找电视。iOS 上发 UDP 广播要苹果特批的权限，所以向本网段每个地址单播一遍（电视认单播），再加历史地址。
public enum DeviceDiscovery {
    /// 一个网段最多问这么多个地址；更大的网段只问离自己近的。
    static let maxHosts = 1024
    /// 发送节奏：每批几个、隔多久。一口气全发会挤掉地址解析的队列。
    static let batch = 8
    static let batchGapUs: Int64 = 8_000
    static let secondRoundMs: Int64 = 1_000

    struct Outcome {
        var found: [FoundTv] = []
        /// 一个包都没发出去：没连网，或没给本地网络权限。
        var nothingSent = true
        /// 有包没发出去，像是被系统拦下，见 `isRefusal`。
        var refused = false
    }

    /// 要问的地址，自己所在的 /24 在前，再由近到远；不含自己、网络地址和广播地址。
    static func targets(ip: UInt32, prefix: Int, max: Int = maxHosts) -> [UInt32] {
        if prefix >= 31 || prefix < 0 { return [] }
        let mask: UInt32 = prefix == 0 ? 0 : ~0 << UInt32(32 - prefix)
        let net = ip & mask, broadcast = net | ~mask
        let ok = { (a: UInt32) in a > net && a < broadcast && a != ip }
        var out: [UInt32] = []
        let block = Int64(ip >> 8)
        // 网段比 /24 小时只有这一块
        let blocks = prefix >= 24 ? 1 : 1 << (24 - prefix)
        var d: Int64 = 0
        var seen = 0
        while seen < blocks && out.count < max {
            for b in d == 0 ? [block] : [block - d, block + d] where b >= Int64(net >> 8) && b <= Int64(broadcast >> 8) {
                seen += 1
                for low in 0..<UInt32(256) where out.count < max {
                    let a = UInt32(b) << 8 | low
                    if ok(a) { out.append(a) }
                }
            }
            d += 1
        }
        return out
    }

    private final class Port {
        let fd: Int32
        init?(interface: LanInterface?) {
            fd = socket(AF_INET, SOCK_DGRAM, 0)
            if fd < 0 { return nil }
            _ = fcntl(fd, F_SETFL, O_NONBLOCK)
            setOption(fd, SOL_SOCKET, SO_NOSIGPIPE, 1)
            if let i = interface, !i.bind(fd) { return nil }
        }
        deinit { close(fd) }

        func send(_ data: Data, to ip: UInt32, port: Int) -> Bool {
            var a = sockaddr_in()
            a.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            a.sin_family = sa_family_t(AF_INET)
            a.sin_port = in_port_t(port).bigEndian
            a.sin_addr.s_addr = ip.bigEndian
            return data.withUnsafeBytes { b in
                withUnsafePointer(to: &a) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        sendto(fd, b.baseAddress, b.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) == b.count
                    }
                }
            }
        }

        func receive() -> (Data, UInt32)? {
            var buf = [UInt8](repeating: 0, count: 1500)
            var a = sockaddr_in()
            var len = socklen_t(MemoryLayout<sockaddr_in>.size)
            let n = withUnsafeMutablePointer(to: &a) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { recvfrom(fd, &buf, buf.count, 0, $0, &len) }
            }
            return n > 0 ? (Data(buf[0..<n]), UInt32(bigEndian: a.sin_addr.s_addr)) : nil
        }
    }

    /// 把本网段搜一遍，阻塞到结束。命令行工具用；界面用 `TvDirectory`。
    public static func scan(timeoutMs: Int64 = 2_500) -> [FoundTv] {
        search(known: [], interfaces: LanInterface.current(), sweep: true, timeoutMs: timeoutMs).found
    }

    /// 发不出去多半是没给本地网络权限或者网断了；报「主机不在」的不是，那是地址上没人。
    /// 地址上没人时系统偶尔也先报一次「没有路」，光看这个不够，还要用 `probe` 核对。
    static func isRefusal(_ error: Int32) -> Bool { error != EHOSTDOWN }

    /// 往网段里发两个搜索包，看系统放不放行。
    static func probe(_ i: LanInterface) -> Bool {
        guard let p = Port(interface: i) else { return false }
        return targets(ip: i.ip, prefix: i.prefix, max: 2).contains { p.send(Discovery.buildRequest(), to: $0, port: Proto.discoveryPort) }
    }

    /// 只问这几个地址，各发一个包，不重发；都答了就不等了。阻塞调用。
    static func ask(_ hosts: [String], interfaces: [LanInterface], timeoutMs: Int64, port: Int = Proto.discoveryPort,
                    cancelled: () -> Bool = { false }) -> Outcome {
        var left = Set(hosts)
        return search(known: hosts, interfaces: interfaces, sweep: false, timeoutMs: timeoutMs, port: port, again: false, cancelled: cancelled, enough: {
            left.remove($0.host)
            return left.isEmpty
        })
    }

    /// 阻塞调用，放后台线程。每收到一台新的就回调一次。
    ///
    /// - Parameters:
    ///   - known: 历史、扫码、手填的地址，优先问；主机名会先解析
    ///   - again: 过一会儿再问一遍，防丢包；只轻轻问一声时为 false
    ///   - sweep: 要不要把整个网段问一遍；只问某一台时为 false
    ///   - cancelled: 返回 true 就提前结束
    static func search(known: [String], interfaces: [LanInterface], sweep: Bool, timeoutMs: Int64, port: Int = Proto.discoveryPort,
                       again: Bool = true, cancelled: () -> Bool = { false }, enough: (FoundTv) -> Bool = { _ in false },
                       onFound: (FoundTv) -> Void = { _ in }) -> Outcome {
        var out = Outcome()
        var ports: [Port] = []
        // {用哪个 socket, 地址}
        var first: [(Int, UInt32)] = []
        var names: [UInt32: String] = [:]
        // 和 ports 一一对应；绑不上的接口不用
        var nets: [LanInterface] = []
        for i in interfaces {
            guard let p = Port(interface: i) else { continue }
            nets.append(i)
            ports.append(p)
        }
        // 没指定接口的：单测，和没连局域网时手填地址
        if interfaces.isEmpty, let p = Port(interface: nil) { ports.append(p) }
        if ports.isEmpty { return out }
        for h in known {
            guard let ip = IPv4.value(h) ?? resolve(h) else { continue }
            if IPv4.value(h) == nil { names[ip] = h }
            let via = LanInterface.via(ip, nets) ?? 0
            if !first.contains(where: { $0.1 == ip }) { first.append((via, ip)) }
        }
        var second = first
        if sweep {
            var asked = Set(first.map(\.1))
            for (n, i) in nets.enumerated() {
                for t in targets(ip: i.ip, prefix: i.prefix) where asked.insert(t).inserted {
                    first.append((n, t))
                    // 第二轮（防丢包）只补自己所在的这一段
                    if t >> 8 == i.ip >> 8 { second.append((n, t)) }
                }
            }
        }
        let request = Discovery.buildRequest()
        let start = Proto.nowMs()
        let deadline = start + timeoutMs
        var queue = first[...]
        var secondQueued = false
        var nextSendUs = Proto.nowUs()
        var keys = Set<String>()
        while !cancelled() {
            let now = Proto.nowMs()
            if now >= deadline { break }
            if again && !secondQueued && queue.isEmpty && now - start >= min(secondRoundMs, timeoutMs / 2) {
                secondQueued = true
                queue = second[...]
            }
            if !queue.isEmpty && Proto.nowUs() >= nextSendUs {
                for (via, ip) in queue.prefix(batch) {
                    if ports[via].send(request, to: ip, port: port) { out.nothingSent = false } else if isRefusal(errno) { out.refused = true }
                }
                queue = queue.dropFirst(batch)
                nextSendUs = Proto.nowUs() + batchGapUs
            }
            var fds = ports.map { pollfd(fd: $0.fd, events: Int16(POLLIN), revents: 0) }
            let waitMs = queue.isEmpty ? 50 : max(1, (nextSendUs - Proto.nowUs()) / 1000)
            if poll(&fds, nfds_t(fds.count), Int32(min(waitMs, max(1, deadline - now)))) <= 0 { continue }
            for (n, f) in fds.enumerated() where f.revents != 0 {
                while let (data, from) = ports[n].receive() {
                    guard let kv = Discovery.parseResponse(data) else { continue }
                    let p = kv.getInt("port", Proto.defaultPort)
                    guard DiscoveryQr.isValidPort(p) else { continue }
                    let host = names[from] ?? IPv4.text(from)
                    let f = FoundTv(name: kv.get("name"), host: host, port: p, tvId: ProtocolFields.tvId(kv))
                    // 单独问时要看是从哪个地址答的：同一台电视从两个地址答（网线和 Wi-Fi 都连着），两份都留
                    let key = sweep ? f.tvId ?? TvBook.key(host, p) : TvBook.key(host, p)
                    guard keys.insert(key).inserted else { continue }
                    out.found.append(f)
                    onFound(f)
                    if enough(f) { return out }
                }
            }
        }
        return out
    }

    private static func resolve(_ host: String) -> UInt32? {
        var hints = addrinfo()
        hints.ai_family = AF_INET
        hints.ai_socktype = SOCK_DGRAM
        var res: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(host, nil, &hints, &res) == 0, let a = res else { return nil }
        defer { freeaddrinfo(res) }
        return a.pointee.ai_addr.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { UInt32(bigEndian: $0.pointee.sin_addr.s_addr) }
    }
}
