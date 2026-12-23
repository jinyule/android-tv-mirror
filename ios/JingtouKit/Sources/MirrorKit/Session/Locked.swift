import Foundation

/// 加锁的一份状态：单个字段直接读写，要一起改几个字段用 `with`。
@dynamicMemberLookup
final class Locked<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: T

    init(_ value: T) { self.value = value }

    func with<R>(_ body: (inout T) throws -> R) rethrows -> R {
        try lock.withLock { try body(&value) }
    }

    subscript<V>(dynamicMember k: WritableKeyPath<T, V>) -> V {
        get { lock.withLock { value[keyPath: k] } }
        set { lock.withLock { value[keyPath: k] = newValue } }
    }
}
