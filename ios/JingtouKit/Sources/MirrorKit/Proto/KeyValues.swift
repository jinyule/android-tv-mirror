import Foundation

/// KV 负载：UTF-8 文本，每行 key=value，\n 分隔，保持写入顺序。未知 key 由使用方忽略。
public struct KeyValues: Equatable, Sendable, CustomStringConvertible {
    public private(set) var pairs: [(key: String, value: String)] = []

    public init() {}

    public static func == (a: KeyValues, b: KeyValues) -> Bool {
        a.pairs.count == b.pairs.count && zip(a.pairs, b.pairs).allSatisfy { $0.key == $1.key && $0.value == $1.value }
    }

    private mutating func set(_ key: String, _ value: String) {
        if let i = pairs.firstIndex(where: { $0.key == key }) {
            pairs[i].value = value
        } else {
            pairs.append((key, value))
        }
    }

    /// key 只能是代码里写死的名字，不含 '=' 和换行；value 里的换行换成空格。
    public mutating func put(_ key: String, _ value: String) {
        precondition(!key.isEmpty && !key.utf8.contains(0x3D) && !key.utf8.contains(0x0A), "非法 key")
        if value.utf8.contains(where: { $0 == 0x0A || $0 == 0x0D }) {
            let bytes = value.utf8.map { $0 == 0x0A || $0 == 0x0D ? 0x20 : $0 }
            set(key, String(decoding: bytes, as: UTF8.self))
        } else {
            set(key, value)
        }
    }

    public mutating func put(_ key: String, _ value: Int64) { put(key, String(value)) }
    public mutating func put(_ key: String, _ value: Int) { put(key, String(value)) }
    public mutating func put(_ key: String, _ value: Double) { put(key, String(value)) }

    public func has(_ key: String) -> Bool { pairs.contains { $0.key == key } }

    public func get(_ key: String) -> String? { pairs.first { $0.key == key }?.value }

    public func get(_ key: String, _ def: String) -> String { get(key) ?? def }

    public func getLong(_ key: String, _ def: Int64) -> Int64 {
        guard let v = get(key) else { return def }
        return Int64(v.javaTrimmed) ?? def
    }

    /// 超出 32 位的当作没带，和 Java 端一致。
    public func getInt(_ key: String, _ def: Int) -> Int {
        let v = getLong(key, Int64(def))
        return v > Int64(Int32.max) || v < Int64(Int32.min) ? def : Int(v)
    }

    public func getDouble(_ key: String, _ def: Double) -> Double {
        guard let v = get(key) else { return def }
        return Double(v.javaTrimmed) ?? def
    }

    public func encode() -> Data {
        var d = Data()
        for (k, v) in pairs {
            d.append(contentsOf: k.utf8)
            d.append(0x3D)
            d.append(contentsOf: v.utf8)
            d.append(0x0A)
        }
        return d
    }

    /// 按字节切行：Swift 的 String 把 \r\n 当成一个字符，不能按字符切。
    public static func decode(_ data: Data) -> KeyValues {
        var kv = KeyValues()
        for raw in data.split(separator: 0x0A, omittingEmptySubsequences: true) {
            var line = raw
            // 只移除一个行尾 CR，和 Java 一样保留值内的 CR。
            if line.last == 0x0D { line = line.dropLast() }
            guard let eq = line.firstIndex(of: 0x3D), eq > line.startIndex else { continue }
            kv.set(String(decoding: line[line.startIndex..<eq], as: UTF8.self),
                   String(decoding: line[line.index(after: eq)...], as: UTF8.self))
        }
        return kv
    }

    public var description: String {
        "{" + pairs.map { "\($0.key)=\($0.value)" }.joined(separator: ", ") + "}"
    }
}
