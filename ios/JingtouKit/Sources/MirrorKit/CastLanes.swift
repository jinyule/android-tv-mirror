extension SessionPhase {
    /// 正在连、正在投、正在重连。
    public var isActive: Bool {
        switch self {
        case .connecting, .waitingConfirm, .streaming, .reconnecting: return true
        case .idle, .denied, .ended: return false
        }
    }
}

extension SessionSnapshot {
    /// 这次投屏从 `old` 那台换到了另一台（切换接上了，或者还没画面就改投）：返回现在这台。没换、取消了、开始和结束都是 nil。
    public func moved(from old: SessionSnapshot) -> TvRecord? {
        guard old.phase.isActive, phase.isActive, let was = old.tv, let now = tv, was.id != now.id else { return nil }
        return now
    }
}

/// 投屏可能跑在 App 里，也可能跑在直播扩展里（用户随时能从控制中心开），两边各报各的快照，界面只看正在投的那一路。
public struct CastLanes: Sendable {
    public enum Lane: Sendable { case inApp, broadcast }

    /// 现在是哪一路在投。
    public private(set) var owner: Lane?

    public init() {}

    /// 返回这份快照要不要给界面看。一路在投时，另一路说什么都不管；它结束以后，另一路要是还在投就接着看那一路。
    public mutating func report(_ snapshot: SessionSnapshot, from lane: Lane) -> Bool {
        if let o = owner, o != lane { return false }
        owner = snapshot.phase.isActive ? lane : nil
        return true
    }
}
