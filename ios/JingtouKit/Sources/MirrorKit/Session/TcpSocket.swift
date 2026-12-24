import Darwin
import Foundation

enum SocketError: Error, Equatable {
    /// 连接被拒：对方开着机，但端口上没有程序。
    case refused
    /// 没有路由、解析不了；没给本地网络权限时系统也报这个。
    case unreachable(Int32)
    case connectTimeout
    /// 连上之后太久没收到任何数据。
    case readTimeout
    /// 本端主动打断。
    case cancelled
    case io(Int32)
}

/// 一条 TCP 连接。用 BSD socket 而不是 NWConnection：要能限制发送缓冲（积压留在自己的队列里，音频才插得了队），
/// 又要一次系统调用写出头和负载、不多拷贝。
///
/// `cancel` 只 shutdown、不 close：别的线程可能还卡在读写里，fd 要等所有人都放手（deinit）才能还给系统。
final class TcpSocket: ByteSource, @unchecked Sendable {
    private let lock = NSLock()
    private var fd: Int32 = -1
    private var cancelled = false

    deinit { if fd >= 0 { Darwin.close(fd) } }

    var isCancelled: Bool { lock.withLock { cancelled } }

    /// 立刻打断正在进行的连接、读、写。任意线程。
    func cancel() {
        lock.withLock {
            cancelled = true
            if fd >= 0 { shutdown(fd, SHUT_RDWR) }
        }
    }

    /// - Parameter lan: 给了就只走这几个局域网接口，挑法和搜索包一样；空的、指定不了的都算连不上，不退回默认网络。
    ///   开着代理或 VPN 时走默认网络，对谁都会马上「连上」。
    func connect(host: String, port: Int, timeoutMs: Int64, lan: [LanInterface]? = nil) throws {
        let addrs = try TcpSocket.resolve(host: host, port: port)
        let deadline = Proto.nowMs() + timeoutMs
        var last: Error = SocketError.unreachable(EHOSTUNREACH)
        for a in addrs {
            if isCancelled { throw SocketError.cancelled }
            do {
                return try connect(a, deadline: deadline, lan: lan)
            } catch SocketError.cancelled {
                throw SocketError.cancelled
            } catch {
                last = error
            }
        }
        throw last
    }

    private func connect(_ addr: Data, deadline: Int64, lan: [LanInterface]?) throws {
        let family = addr.withUnsafeBytes { Int32($0.loadUnaligned(as: sockaddr.self).sa_family) }
        let s = socket(family, SOCK_STREAM, 0)
        guard s >= 0 else { throw SocketError.io(errno) }
        var ok = false
        defer { if !ok { Darwin.close(s) } }
        if let lan {
            guard family == AF_INET, let i = LanInterface.via(addr.withUnsafeBytes { UInt32(bigEndian: $0.loadUnaligned(as: sockaddr_in.self).sin_addr.s_addr) }, lan),
                  lan[i].bind(s) else { throw SocketError.unreachable(EHOSTUNREACH) }
        }
        setOption(s, SOL_SOCKET, SO_NOSIGPIPE, 1)
        setOption(s, IPPROTO_TCP, TCP_NODELAY, 1)
        let flags = fcntl(s, F_GETFL)
        _ = fcntl(s, F_SETFL, flags | O_NONBLOCK)
        let r = addr.withUnsafeBytes {
            Darwin.connect(s, $0.baseAddress!.assumingMemoryBound(to: sockaddr.self), socklen_t(addr.count))
        }
        if r != 0 {
            guard errno == EINPROGRESS else { throw TcpSocket.connectError(errno) }
            while true {
                if isCancelled { throw SocketError.cancelled }
                let left = deadline - Proto.nowMs()
                if left <= 0 { throw SocketError.connectTimeout }
                var p = pollfd(fd: s, events: Int16(POLLOUT), revents: 0)
                // 分段等：没连上的 socket 没法从别的线程可靠地叫醒
                let n = poll(&p, 1, Int32(min(left, 50)))
                if n > 0 { break }
                if n < 0 && errno != EINTR { throw SocketError.io(errno) }
            }
            var e: Int32 = 0
            var len = socklen_t(MemoryLayout<Int32>.size)
            getsockopt(s, SOL_SOCKET, SO_ERROR, &e, &len)
            if e != 0 { throw TcpSocket.connectError(e) }
        }
        _ = fcntl(s, F_SETFL, flags)
        try lock.withLock {
            if cancelled { throw SocketError.cancelled }
            fd = s
            ok = true
        }
    }

    private static func connectError(_ e: Int32) -> SocketError {
        switch e {
        case ECONNREFUSED: return .refused
        case ETIMEDOUT: return .connectTimeout
        default: return .unreachable(e)
        }
    }

    /// IPv4 字面量直接用；主机名查一次，IPv4 的排前面。
    private static func resolve(host: String, port: Int) throws -> [Data] {
        var hints = addrinfo()
        hints.ai_socktype = SOCK_STREAM
        hints.ai_flags = AddressParser.isIpv4Literal(host) ? AI_NUMERICHOST | AI_NUMERICSERV : AI_NUMERICSERV
        var res: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(host, String(port), &hints, &res) == 0 else { throw SocketError.unreachable(EHOSTUNREACH) }
        defer { freeaddrinfo(res) }
        var v4: [Data] = [], v6: [Data] = []
        var p = res
        while let a = p {
            let d = Data(bytes: a.pointee.ai_addr, count: Int(a.pointee.ai_addrlen))
            if a.pointee.ai_family == AF_INET { v4.append(d) } else if a.pointee.ai_family == AF_INET6 { v6.append(d) }
            p = a.pointee.ai_next
        }
        return v4 + v6
    }

    private var handle: Int32 {
        get throws {
            try lock.withLock {
                if cancelled || fd < 0 { throw SocketError.cancelled }
                return fd
            }
        }
    }

    /// 这么久没收到任何数据，读就抛 readTimeout。
    func setReadTimeout(ms: Int) {
        guard let s = try? handle else { return }
        var tv = timeval(tv_sec: ms / 1000, tv_usec: Int32(ms % 1000) * 1000)
        setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
    }

    /// 设发送缓冲，返回系统实际给的大小（失败为 nil）。
    func setSendBuffer(_ bytes: Int) -> Int? {
        guard let s = try? handle, setOption(s, SOL_SOCKET, SO_SNDBUF, Int32(bytes)) == 0 else { return nil }
        var v: Int32 = 0
        var len = socklen_t(MemoryLayout<Int32>.size)
        return getsockopt(s, SOL_SOCKET, SO_SNDBUF, &v, &len) == 0 ? Int(v) : nil
    }

    /// 本端用的 IPv4 地址：网络切换后判断这条连接是不是已经没用了。
    var localAddress: String? {
        guard let s = try? handle else { return nil }
        var a = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        let r = withUnsafeMutablePointer(to: &a) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(s, $0, &len) }
        }
        return r == 0 && a.sin_family == UInt8(AF_INET) ? IPv4.text(UInt32(bigEndian: a.sin_addr.s_addr)) : nil
    }

    func read(into buffer: UnsafeMutableRawBufferPointer) throws -> Int {
        while true {
            let n = Darwin.read(try handle, buffer.baseAddress, buffer.count)
            if n >= 0 {
                if n == 0 && isCancelled { throw SocketError.cancelled }
                return n
            }
            switch errno {
            case EINTR: continue
            case EAGAIN: throw SocketError.readTimeout
            default: throw isCancelled ? SocketError.cancelled : SocketError.io(errno)
            }
        }
    }

    /// 写出一条消息：头和负载一次系统调用，写不完的接着写。只在写线程（或握手时）调用。
    func write(_ m: Message) throws { try write(m.header, m.payload) }

    func write(_ head: [UInt8], _ body: Data = Data()) throws {
        try head.withUnsafeBytes { h in
            try body.withUnsafeBytes { b in
                var done = 0
                let total = h.count + b.count
                while done < total {
                    var iov = [iovec]()
                    if done < h.count {
                        iov.append(iovec(iov_base: UnsafeMutableRawPointer(mutating: h.baseAddress! + done), iov_len: h.count - done))
                    }
                    let off = max(0, done - h.count)
                    if off < b.count {
                        iov.append(iovec(iov_base: UnsafeMutableRawPointer(mutating: b.baseAddress! + off), iov_len: b.count - off))
                    }
                    let n = writev(try handle, iov, Int32(iov.count))
                    if n < 0 {
                        if errno == EINTR { continue }
                        throw isCancelled ? SocketError.cancelled : SocketError.io(errno)
                    }
                    done += n
                }
            }
        }
    }
}

@discardableResult
func setOption(_ fd: Int32, _ level: Int32, _ name: Int32, _ value: Int32) -> Int32 {
    var v = value
    return setsockopt(fd, level, name, &v, socklen_t(MemoryLayout<Int32>.size))
}

/// 给 MessageReader 垫一层小缓冲：电视发来的都是小消息，不必每条两三次系统调用。
final class BufferedSource: ByteSource {
    private let source: ByteSource
    private var buf = [UInt8](repeating: 0, count: 4096)
    private var pos = 0
    private var end = 0

    init(_ source: ByteSource) { self.source = source }

    func read(into out: UnsafeMutableRawBufferPointer) throws -> Int {
        if out.isEmpty { return 0 }
        if pos == end {
            if out.count >= buf.count { return try source.read(into: out) }
            pos = 0
            end = 0
            end = try buf.withUnsafeMutableBytes { try source.read(into: $0) }
            if end == 0 { return 0 }
        }
        let n = min(out.count, end - pos)
        buf.withUnsafeBytes { out.copyMemory(from: UnsafeRawBufferPointer(rebasing: $0[pos..<pos + n])) }
        pos += n
        return n
    }
}
