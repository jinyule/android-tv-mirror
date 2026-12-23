import Foundation

/// 一条协议消息：16 字节头 + 负载。负载是引用计数的 Data，从编码器到 socket 不再拷贝。
public struct Message: Sendable, CustomStringConvertible {
    public let type: UInt8
    public let flags: UInt8
    public let ptsUs: Int64
    public let payload: Data

    public init(type: UInt8, flags: UInt8 = 0, ptsUs: Int64 = 0, payload: Data = Data()) {
        self.type = type
        self.flags = flags
        self.ptsUs = ptsUs
        self.payload = payload
    }

    public init(type: UInt8, kv: KeyValues) {
        self.init(type: type, payload: kv.encode())
    }

    public func hasFlag(_ flag: UInt8) -> Bool { flags & flag != 0 }

    /// 负载按 KV 解析（仅适用于 KV 类消息）。
    public var kv: KeyValues { KeyValues.decode(payload) }

    /// 线路上的总字节数（头 + 负载）。
    public var wireSize: Int { Proto.headerSize + payload.count }

    public var description: String {
        "\(MsgType.name(type)){flags=\(flags), ptsUs=\(ptsUs), len=\(payload.count)}"
    }

    /// 16 字节头，大端。
    static func encodeHeader(type: UInt8, flags: UInt8, length: Int, ptsUs: Int64) -> [UInt8] {
        var h = [UInt8](repeating: 0, count: Proto.headerSize)
        h[0] = type
        h[1] = flags
        for i in 0..<4 { h[4 + i] = UInt8(truncatingIfNeeded: length >> (24 - 8 * i)) }
        for i in 0..<8 { h[8 + i] = UInt8(truncatingIfNeeded: ptsUs >> Int64(56 - 8 * i)) }
        return h
    }

    var header: [UInt8] { Message.encodeHeader(type: type, flags: flags, length: payload.count, ptsUs: ptsUs) }
}

/// 消息流的错误。
public enum WireError: Error, Equatable {
    /// 对端发的东西不合协议。
    case malformed(String)
    /// 连接在消息中间断开。
    case truncated
}

/// 字节来源：返回读到的字节数，0 表示对端正常关闭。
protocol ByteSource: AnyObject {
    func read(into buffer: UnsafeMutableRawBufferPointer) throws -> Int
}

/// 从字节来源读消息。非线程安全，只应在一个读线程里使用。
final class MessageReader {
    /// 大消息的初始读缓冲，之后按实际到达的数据倍增。
    static let initialBuffer = 64 * 1024
    private let source: ByteSource
    /// 本连接累计读到的字节数（含前导和消息头）。
    private(set) var bytesRead: Int64 = 0

    init(_ source: ByteSource) { self.source = source }

    func readPreamble() throws {
        guard try readExactly(Proto.preamble.count) == Proto.preamble else { throw WireError.malformed("前导不匹配") }
    }

    /// 读一条消息；对端在消息边界正常关闭时返回 nil。先校验长度再分配，对端声明很大却不发数据时不会先占满内存。
    func read(maxPayload: Int = .max) throws -> Message? {
        var h = [UInt8](repeating: 0, count: Proto.headerSize)
        var got = 0
        while got < h.count {
            let n = try h.withUnsafeMutableBytes { try source.read(into: UnsafeMutableRawBufferPointer(rebasing: $0[got...])) }
            if n <= 0 {
                if got == 0 { return nil }
                throw WireError.truncated
            }
            got += n
            bytesRead += Int64(n)
        }
        let type = h[0]
        let len = h[4..<8].reduce(0) { $0 << 8 | Int($1) }
        let limit = min(maxPayload, Proto.maxPayload(type: type))
        guard len <= limit else {
            throw WireError.malformed("\(MsgType.name(type)) 负载长度 \(len) 超过上限 \(limit)")
        }
        let pts = h[8..<16].reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
        return Message(type: type, flags: h[1], ptsUs: Int64(bitPattern: pts), payload: try readExactly(len))
    }

    private func readExactly(_ len: Int) throws -> Data {
        var data = Data(count: min(len, MessageReader.initialBuffer))
        var got = 0
        while got < len {
            if got == data.count { data.count = min(len, 2 * got) }
            let n = try data.withUnsafeMutableBytes { try source.read(into: UnsafeMutableRawBufferPointer(rebasing: $0[got...])) }
            if n <= 0 { throw WireError.truncated }
            got += n
            bytesRead += Int64(n)
        }
        return data
    }
}
