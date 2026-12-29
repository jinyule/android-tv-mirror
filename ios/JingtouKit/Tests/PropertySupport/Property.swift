import Foundation

/// SplitMix64。只在生成时取随机数，重放和缩短时只用已生成的事件。
public struct Draw: RandomNumberGenerator {
    private var state: UInt64
    public init(_ seed: UInt64) { state = seed }

    public mutating func next() -> UInt64 {
        state &+= 0x9e3779b97f4a7c15
        var z = state
        z = (z ^ (z >> 30)) &* 0xbf58476d1ce4e5b9
        z = (z ^ (z >> 27)) &* 0x94d049bb133111eb
        return z ^ (z >> 31)
    }

    public mutating func int(_ range: ClosedRange<Int>) -> Int { Int.random(in: range, using: &self) }
    public mutating func pick<T>(_ values: [T]) -> T { values[int(0...(values.count - 1))] }
}

/// 先删大块，再逐个删。每次成功后从头再试，直到再删任意一步都无法复现同一问题。
public func shrink<T>(_ events: [T], reproduces: ([T]) -> Bool) -> [T] {
    var best = events, size = max(1, events.count / 2)
    while size > 0 {
        var i = 0
        while i + size <= best.count {
            var candidate = best
            candidate.removeSubrange(i..<(i + size))
            if reproduces(candidate) { best = candidate; i = 0 } else { i += size }
        }
        size /= 2
    }
    return best
}

private struct Failure: Error, CustomStringConvertible { let description: String }

/// check 每次从干净状态开始，成功返回 nil，失败返回稳定的原因（不带事件序号）。
public func forAll<T>(_ length: ClosedRange<Int> = 1...32, draw: (inout Draw) -> T,
                      check: ([T]) throws -> String?) throws {
    let env = ProcessInfo.processInfo.environment
    let raw = env["PROP_SEED"] ?? "20261229"
    guard let seed = raw.hasPrefix("0x") ? UInt64(raw.dropFirst(2), radix: 16) : UInt64(raw),
          let trials = Int(env["PROP_TRIALS"] ?? "100"), trials > 0 else {
        throw Failure(description: "PROP_SEED 须为无符号整数，PROP_TRIALS 须为正整数")
    }
    var rng = Draw(seed)
    func run(_ events: [T]) -> String? {
        do { return try check(events) } catch { return String(describing: error) }
    }
    for trial in 1...trials {
        let events = (0..<rng.int(length)).map { _ in draw(&rng) }
        if let reason = run(events) {
            let minimal = shrink(events) { run($0) == reason }
            throw Failure(description: "\(reason)；PROP_SEED=\(seed) PROP_TRIALS=\(trial)；\(events.count) 步缩到 \(minimal.count) 步 \(minimal)")
        }
    }
}
